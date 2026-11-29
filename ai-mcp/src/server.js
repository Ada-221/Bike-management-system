import { createServer } from "node:http";
import { Kafka, logLevel } from "kafkajs";
import { createJsonStore, createService, parseMap } from "./service.js";
import { fileURLToPath } from "node:url";
import path from "node:path";
import { acquireWriter } from "./store.js";
import { createProjection } from "./projection.js";
import { createKafkaRuntime, kafkaConfig } from "./consumer.js";
import { manifest, toolSchemas } from "./contract.js";
import { AUDIT_TOPIC, createAudit } from "./audit.js";
import { createPlanner } from "./planner.js";
import { createRuns } from "./runs.js";
import { modelConfig } from "./model.js";
import { ServiceError } from "./errors.js";

function json(response, status, body, headers = {}) {
  response.writeHead(status, { "content-type": "application/json; charset=utf-8", "cache-control": "no-store", ...headers });
  response.end(JSON.stringify(body));
}

async function readBody(request) {
  const chunks = [];
  let size = 0;
  for await (const chunk of request) {
    size += chunk.length;
    if (size > 1_000_000) throw new ServiceError("INVALID_ARGUMENT", "Request body exceeds 1 MB");
    chunks.push(chunk);
  }
  return JSON.parse(size ? Buffer.concat(chunks).toString("utf8") : "{}");
}

function errorResult(id, code, message) {
  return { jsonrpc: "2.0", id: id ?? null, error: { code, message } };
}

export function createHttpServer(service, { runs, audit } = {}) {
  return createServer((request, response) => {
    handle(request, response).catch((error) => {
      const status = { INVALID_ARGUMENT: 400, IDEMPOTENCY_CONFLICT: 409, PROPOSAL_ALREADY_DECIDED: 409, PROPOSAL_EXPIRED: 409, PLANNER_DISABLED: 503 }[error.code] ??
        (error instanceof SyntaxError || error instanceof URIError ? 400 : 500);
      if (status === 500) console.error(error);
      json(response, status, { code: status === 500 ? "INTERNAL_ERROR" : error.code ?? "INVALID_ARGUMENT", message: status === 500 ? "The service could not complete the request" : error.message });
    });
  });
  async function handle(request, response) {
  const url = new URL(request.url, `http://${request.headers.host ?? "localhost"}`);
  if (request.method === "GET" && ["/health", "/healthz"].includes(url.pathname)) return json(response, 200, { status: "UP", service: "cebp-mcp-server" });
  if (request.method === "GET" && url.pathname === "/ready") {
    const state = service.readiness();
    return json(response, state.ready ? 200 : 503, { status: state.ready ? "READY" : "NOT_READY", dependency: "kafka-projection", diagnostic: state.diagnostic });
  }
  if (request.method === "GET" && url.pathname === "/api/v1/proposals") return json(response, 200, await service.listProposals());
  const proposalPath = url.pathname.match(/^\/api\/v1\/proposals\/([^/]+)$/);
  if (request.method === "GET" && proposalPath) {
    const detail = await audit.detail(decodeURIComponent(proposalPath[1]));
    return detail ? json(response, 200, detail.proposal, { "Proposal-Audit-Status": detail.auditStatus }) : json(response, 404, { code: "NOT_FOUND", message: "Proposal not found" });
  }
  if (request.method === "POST" && url.pathname === "/api/v1/planner/runs") {
    const run = await runs.submit(request.headers["idempotency-key"], await readBody(request));
    return json(response, 202, run, { Location: `/api/v1/planner/runs/${run.runId}` });
  }
  const runPath = url.pathname.match(/^\/api\/v1\/planner\/runs\/([^/]+)$/);
  if (request.method === "GET" && runPath) {
    const run = await runs.get(decodeURIComponent(runPath[1]));
    return run ? json(response, 200, run) : json(response, 404, { code: "NOT_FOUND", message: "Planner run not found" });
  }
  const decision = url.pathname.match(/^\/api\/v1\/proposals\/([^/]+)\/(approve|reject)$/);
  if (request.method === "POST" && decision) {
    const updated = await audit.decide(decodeURIComponent(decision[1]), decision[2] === "approve" ? "APPROVED" : "REJECTED", await readBody(request));
    if (!updated) return json(response, 404, { code: "NOT_FOUND", message: "Proposal not found" });
    return json(response, updated.auditStatus === "CONFIRMED" ? 200 : 202, updated.proposal, { "Proposal-Audit-Status": updated.auditStatus });
  }
  if (request.method !== "POST" || url.pathname !== "/mcp") return json(response, 404, { code: "NOT_FOUND", message: "Route not found" });
  const protocolHeader = request.headers["mcp-protocol-version"];
  if (protocolHeader && protocolHeader !== manifest.protocolVersion) return json(response, 400, errorResult(null, -32600, "Unsupported MCP protocol version"));
  let body;
  try { body = await readBody(request); }
  catch (error) { return json(response, 400, errorResult(null, -32700, error.message || "Invalid JSON body")); }
  if (body?.jsonrpc !== "2.0" || !body.method) return json(response, 400, errorResult(body?.id, -32600, "Invalid JSON-RPC request"));
  if (body._meta?.["io.modelcontextprotocol/protocolVersion"] !== manifest.protocolVersion) return json(response, 400, errorResult(body.id, -32600, "Protocol version must match the v1 profile"));
  if (body.method === "tools/list") {
    const tools = manifest.tools.map((tool) => ({ name: tool.name, description: tool.description, inputSchema: toolSchemas.get(tool.name).input, annotations: tool.annotations }));
    return json(response, 200, { jsonrpc: "2.0", id: body.id, result: { tools } });
  }
  if (body.method === "tools/call") {
    const name = body.params?.name;
    if (!toolSchemas.has(name)) return json(response, 200, errorResult(body.id, -32602, `Unknown MCP tool '${name}'`));
    const value = await service.callTool(name, body.params?.arguments ?? {});
    const result = { resultType: "complete", structuredContent: value, content: [{ type: "text", text: JSON.stringify(value) }], isError: Boolean(value.error), _meta: { "io.modelcontextprotocol/serverInfo": { name: "cebp-mcp-server", version: "1.0.0" } } };
    return json(response, 200, { jsonrpc: "2.0", id: body.id, result });
  }
  return json(response, 200, errorResult(body.id, -32601, `Method '${body.method}' is not supported`));
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const port = Number(process.env.PORT ?? 8083);
  const areaMap = parseMap(process.env.MCP_AREA_ZONE_MAP_JSON, "MCP_AREA_ZONE_MAP_JSON");
  const demandSource = process.env.MCP_DEMAND_SOURCE || undefined;
  if (demandSource && !["SYNTHETIC", "REAL"].includes(demandSource)) throw new Error("MCP_DEMAND_SOURCE must be SYNTHETIC or REAL");
  const model = modelConfig(process.env, demandSource);
  const nightlyMode = demandSource ? process.env.MCP_NIGHTLY_MODE || "MOCK" : undefined;
  if (nightlyMode && !["MOCK", "LLM"].includes(nightlyMode)) throw new Error("MCP_NIGHTLY_MODE must be MOCK or LLM");
  if (process.env.MCP_NIGHTLY_MODE === "LLM" && (!model || process.env.MCP_NIGHTLY_LLM_ENABLED !== "true")) {
    throw new Error("Nightly LLM requires a configured model and MCP_NIGHTLY_LLM_ENABLED=true");
  }
  const stateDir = process.env.MCP_STATE_DIR ?? "./data";
  const release = await acquireWriter(stateDir);
  try {
    const store = createJsonStore(stateDir);
    const config = kafkaConfig();
    const projection = await createProjection({ store, backendContract: process.env.MCP_BACKEND_EVENT_CONTRACT, demandEnabled: Boolean(demandSource) });
    const service = createService({ snapshotProvider: projection, areaMap, store, demandSource });
    const plan = demandSource ? createPlanner({ service, areaMap, model, stagingArea: process.env.MCP_STAGING_AREA,
      capacities: parseMap(process.env.MCP_AREA_CAPACITY_JSON, "MCP_AREA_CAPACITY_JSON") }) : undefined;
    const startupDeadline = Date.now() + 30_000;
    const runs = createRuns({ store, plan, nightlyMode, scheduledReady: () => projection.readiness().ready || Date.now() >= startupDeadline });
    const kafka = new Kafka({ clientId: "cebp-proposal-audit", brokers: config.brokers, logLevel: logLevel.WARN, connectionTimeout: 2000, requestTimeout: 5000, retry: { retries: 0 } });
    const producer = demandSource ? kafka.producer({ allowAutoTopicCreation: false }) : null;
    let connected = false;
    const publish = producer ? async (event) => {
      if (!connected) {
        await producer.connect();
        connected = true;
      }
      await producer.send({ topic: AUDIT_TOPIC, acks: -1, messages: [{ key: event.proposalId, value: JSON.stringify(event) }] });
    } : undefined;
    const audit = createAudit({ store, publish });
    await runs.init();
    await audit.init();
    const runtime = createKafkaRuntime({ projection, ...config });
    const server = createHttpServer(service, { runs, audit });
    server.listen(port, "0.0.0.0", () => process.stdout.write(`cebp-mcp-server listening on 0.0.0.0:${port}\n`));
    void runtime.start();
    runs.start();
    audit.start();
    let stopping = false;
    const stop = async () => {
      if (stopping) return;
      stopping = true;
      console.log("Stopping MCP writer");
      await Promise.all([runtime.stop(), runs.stop(), audit.stop(), new Promise((resolve) => server.close(resolve))]);
      await producer?.disconnect();
      await release();
      console.log("MCP writer stopped; state lock released");
    };
    process.on("SIGINT", stop);
    process.on("SIGTERM", stop);
  } catch (error) { await release(); throw error; }
}
