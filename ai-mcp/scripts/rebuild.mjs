import { setTimeout as delay } from "node:timers/promises";
import { fileURLToPath } from "node:url";
import path from "node:path";
import { Kafka, logLevel } from "kafkajs";
import { DEMAND_TOPIC, TOPICS } from "../src/events.js";
import { acquireWriter, createJsonStore } from "../src/store.js";
import { createProjection } from "../src/projection.js";
import { createKafkaRuntime, fetchBounds, kafkaConfig } from "../src/consumer.js";

export function assertRebuildHistory(bounds, topics = TOPICS) {
  if (topics.some((topic) => !bounds.some((b) => b.topic === topic)) || bounds.some((b) => b.low !== "0")) throw new Error("Required history unavailable: rebuild requires every configured topic and retained events from offset 0 on every partition. Restore history before rebuilding.");
}

export async function rebuild({ directory, backendContract, config, demandEnabled = false, timeoutMs = 120000 }) {
  const release = await acquireWriter(directory);
  let runtime;
  try {
    const kafka = new Kafka({ clientId: "cebp-mcp-rebuild", brokers: config.brokers, logLevel: logLevel.WARN, requestTimeout: 5000 });
    const admin = kafka.admin();
    const store = createJsonStore(directory);
    const existing = await store.loadProjection();
    if (!demandEnabled && Object.keys(existing?.checkpoints ?? {}).some((key) => key.startsWith(`${DEMAND_TOPIC}:`))) throw new Error("Configure MCP_DEMAND_SOURCE to rebuild this state directory");
    const topics = demandEnabled ? [...TOPICS, DEMAND_TOPIC] : TOPICS;
    try {
      await admin.connect();
      const bounds = await fetchBounds(admin, topics);
      assertRebuildHistory(bounds, topics);
    } finally { await admin.disconnect(); }
    await store.resetProjection();
    const projection = await createProjection({ store, backendContract, demandEnabled });
    runtime = createKafkaRuntime({ projection, ...config, kafka });
    void runtime.start();
    const deadline = Date.now() + timeoutMs;
    while (!projection.readiness().ready) {
      if (projection.fatal) throw projection.fatal;
      if (Date.now() > deadline) throw new Error(`Rebuild did not complete: ${projection.readiness().diagnostic}. Check missing registrations, retained history and broker connectivity.`);
      await delay(100);
    }
    return (await projection.snapshot()).vehicles;
  } finally { await runtime?.stop(); await release(); }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    const source = process.env.MCP_DEMAND_SOURCE;
    if (source && !["SYNTHETIC", "REAL"].includes(source)) throw new Error("MCP_DEMAND_SOURCE must be SYNTHETIC or REAL");
    const vehicles = await rebuild({ directory: process.env.MCP_STATE_DIR ?? "./data", backendContract: process.env.MCP_BACKEND_EVENT_CONTRACT,
      demandEnabled: Boolean(source), config: kafkaConfig() });
    console.log(`Rebuilt ${vehicles.length} vehicles${source ? " and both demand sources" : ""} from retained Kafka history. Runs, proposals and audit preserved.`);
  } catch (error) { console.error(`REBUILD FAILED: ${error.message}`); process.exitCode = 1; }
}
