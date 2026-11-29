import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { setTimeout as delay } from "node:timers/promises";
import test from "node:test";
import { createAudit } from "../src/audit.js";
import { validate, validateProposal } from "../src/contract.js";
import { HOUR_MS } from "../src/demand.js";
import { canonical, DEMAND_TOPIC, DRAFT_CONTRACT, fingerprint } from "../src/events.js";
import { modelConfig } from "../src/model.js";
import { createPlanner } from "../src/planner.js";
import { createProjection } from "../src/projection.js";
import { createRuns } from "../src/runs.js";
import { createHttpServer } from "../src/server.js";
import { createService } from "../src/service.js";
import { event, fixture, NOW, record } from "./helpers.js";

const areaMap = { area_center: "zone_001", area_south: "zone_002", area_stage: "zone_stage" };
const capacities = { area_center: 10, area_south: 2, area_stage: 1 };
const clock = () => new Date(NOW);
const from = "2026-11-16T09:00:00.000Z";
const demandInput = {
  schemaVersion: "1.0", areaIds: ["area_center", "area_south", "area_outside"], from,
  to: "2026-11-16T09:35:00.000Z", bucketMinutes: 15, pageSize: 1, maxReadModelAgeSeconds: 300,
};
function observation(id, pickupZoneId = "zone_001", requestedAt = from, source = "SYNTHETIC", outcome = "COMPLETED") {
  return {
    eventId: `evt_${id}`, eventType: "DemandRecorded", schemaVersion: "1.0", publishedAt: NOW,
    correlationId: `corr_${id}`, producer: source === "SYNTHETIC" ? "telemetry-ingestion-service" : "fleet-management-service",
    payload: { observationId: `obs_${id}`, source, pickupZoneId, requestedAt, outcome },
  };
}
const demandRecord = (event, offset) => ({ topic: DEMAND_TOPIC, partition: 0, offset: String(offset), key: event.payload.pickupZoneId, value: JSON.stringify(event) });
function createToolService(store, projection, source) {
  return createService({ store, snapshotProvider: projection, areaMap, clock, demandSource: source });
}
async function confirm(projection) {
  const { checkpoints } = await projection.inspect();
  return projection.confirm(projection.topics.map((topic) => ({ topic, partition: 0, low: "0", high: checkpoints[`${topic}:0`] ?? "0" })));
}

test("demand is unavailable until catch-up, buckets late terminal observations, isolates sources and replays both", async (t) => {
  const { store } = await fixture(t);
  const open = () => createProjection({ store, clock, backendContract: DRAFT_CONTRACT, demandEnabled: true });
  const projection = await open();
  const synthetic = createToolService(store, projection, "SYNTHETIC");
  const real = createToolService(store, projection, "REAL");
  const query = (args = {}) => synthetic.callTool("get_demand_by_area", { ...demandInput, ...args });
  assert.equal((await query()).error.code, "READ_MODEL_UNAVAILABLE");
  const first = observation("first");
  const schema = JSON.parse(await readFile(new URL("../../contracts/ai-mcp/v1/schemas/demand-recorded.schema.json", import.meta.url)));
  assert.deepEqual(validate(first, schema), []);
  const messages = [
    first, first, { ...first, eventId: "evt_backfill", publishedAt: "2026-11-16T10:01:00Z" },
    observation("boundary", "zone_001", "2026-11-16T09:15:00Z", "SYNTHETIC", "UNSERVED"),
    observation("last", "zone_001", "2026-11-16T09:34:59.999999999Z"),
    observation("excluded", "zone_001", demandInput.to),
    observation("outside", "area_outside"),
    observation("real_only", "zone_001", "2026-11-16T09:30:00Z", "REAL"),
  ].map(demandRecord);
  for (const message of messages) await projection.process(message);
  await confirm(projection);
  const page = await query();
  assert.deepEqual(page.areas[0].buckets.map(({ requestedTrips, completedTrips, unservedTrips }) => [requestedTrips, completedTrips, unservedTrips]), [[1, 1, 0], [1, 0, 1], [1, 1, 0]]);
  assert.equal(page.areas[0].buckets.at(-1).end, demandInput.to);
  const second = await query({ cursor: page.pagination.nextCursor });
  assert.equal(second.areas[0].areaId, "area_outside");
  assert.equal(second.areas[0].totalRequestedTrips, 1);
  const third = await query({ cursor: second.pagination.nextCursor });
  assert.equal(third.areas[0].areaId, "area_south");
  assert.deepEqual(third.areas[0].buckets.map((bucket) => bucket.requestedTrips), [0, 0, 0]);
  const realPage = await real.callTool("get_demand_by_area", demandInput);
  assert.deepEqual(realPage.areas[0].buckets.map((bucket) => bucket.requestedTrips), [0, 0, 1]);
  assert.equal((await query({ areaIds: ["area_missing"] })).error.code, "UNKNOWN_AREA");
  assert.equal((await query({ to: "2026-11-23T09:00:00.001Z" })).error.code, "INVALID_ARGUMENT");
  assert.equal((await query({ to: "2026-11-23T09:00:00.000000001Z" })).error.code, "INVALID_ARGUMENT");
  assert.equal((await query({ to: "2026-11-23T09:00:00Z" })).areas[0].buckets.length, 672);
  const nano = await query({ from: "2026-11-16T09:00:00.000000001Z", to: "2026-11-16T09:15:00.000000002Z" });
  assert.equal(nano.areas[0].buckets[0].requestedTrips, 1);
  assert.equal(nano.areas[0].buckets[0].end, "2026-11-16T09:15:00.000000001Z");
  assert.equal(nano.areas[0].buckets[1].requestedTrips, 0);
  assert.equal(nano.areas[0].buckets[1].end, "2026-11-16T09:15:00.000000002Z");

  const previous = await query();
  await projection.process(demandRecord(observation("late"), 8));
  await confirm(projection);
  assert.equal((await query({ cursor: previous.pagination.nextCursor })).error.code, "CURSOR_EXPIRED");
  const saved = await query();
  await store.update((state) => { state.runs = { run_replay_fixture: { status: "COMPLETED" } }; state.outbox = { evt_fixture: {} }; });
  await store.resetProjection();
  const replay = await open();
  for (const message of messages) await replay.process(message);
  await replay.process(demandRecord(observation("late"), 8));
  await confirm(replay);
  assert.deepEqual((await createToolService(store, replay, "SYNTHETIC").callTool("get_demand_by_area", demandInput)).areas, saved.areas);
  assert.deepEqual((await replay.snapshot()).demand, (await projection.snapshot()).demand);
  assert.equal((await store.read()).runs.run_replay_fixture.status, "COMPLETED");
  assert.ok((await store.read()).outbox.evt_fixture);
});

test("malformed demand and event/observation conflicts fail projection readiness without advancing the offset", async (t) => {
  const { store } = await fixture(t);
  const original = observation("original");
  for (const [invalid, message] of [
    [{ ...original, producer: "fleet-management-service" }, /source and producer/],
    [{ ...original, schemaVersion: "9" }, /schemaVersion/],
    [{ ...original, payload: { ...original.payload, outcome: "REQUESTED" } }, /outcome/],
    [{ ...original, payload: { ...original.payload, requestedAt: "2026-02-30T09:00:00Z" } }, /requestedAt/],
    [{ ...original, correlationId: "changed" }, /Conflicting reuse of eventId/],
    [{ ...original, eventId: "evt_changed", payload: { ...original.payload, outcome: "UNSERVED" } }, /Conflicting reuse of demand observation/],
  ]) {
    await store.resetProjection();
    const projection = await createProjection({ store, clock, demandEnabled: true });
    await projection.process(demandRecord(original, 0));
    await confirm(projection);
    await assert.rejects(projection.process(demandRecord(invalid, 1)), message);
    assert.equal(projection.readiness().ready, false);
    assert.equal((await projection.inspect()).checkpoints["fleet.demand:0"], "1");
  }
});

const vehicle = (id, batteryPercent, zoneId = "zone_001", status = "AVAILABLE") => ({
  id: `veh_${id}`, zoneId, status, batteryPercent, latitude: 45, longitude: 21, lastBatteryAt: NOW, lastLocationAt: NOW,
});
const combinedFleet = [
  vehicle("low_a", 12), vehicle("low_b", 12), vehicle("low_m", 5, "zone_001", "MAINTENANCE_REQUIRED"),
  vehicle("high_a", 90), vehicle("high_b", 90), vehicle("high_c", 40), vehicle("supply", 30), vehicle("supply_b", 39),
];
const combinedDemand = [
  observation("center").payload, observation("south_a", "zone_002").payload, observation("south_b", "zone_002").payload,
  observation("south_c", "zone_002").payload, observation("stage", "area_outside").payload,
];
const run = { runId: "run_fixture_0001", correlationId: "corr_fixture_0001", mode: "MOCK", startedAt: NOW };
function fixturePlanner({ vehicles = combinedFleet, demand = combinedDemand, asOf = NOW, model, snapshotCalled = () => {} } = {}) {
  const snapshotProvider = { snapshot() { snapshotCalled(); return { vehicles, demand, asOf }; } };
  const service = createToolService(undefined, snapshotProvider, "SYNTHETIC");
  return createPlanner({ service, areaMap, capacities, stagingArea: "area_stage", model });
}

async function repeatPlan(plan, entry, errorCode) {
  let expected, proposal;
  for (let index = 0; index < 10; index++) {
    let evidence;
    const result = plan(entry, (value) => { evidence = value; });
    if (errorCode) await assert.rejects(result, { code: errorCode });
    else proposal = await result;
    const bytes = canonical({ evidence, proposal: proposal ?? null, errorCode: errorCode ?? null });
    if (index === 0) expected = bytes;
    assert.equal(bytes, expected);
  }
  return proposal;
}

test("canonical evidence and proposals are byte-identical across ten runs, including internal pagination", async () => {
  let snapshots = 0;
  const vehicles = [...combinedFleet, ...Array.from({ length: 101 }, (_, id) => vehicle(`maint_${id}`, 5, "zone_001", "MAINTENANCE_REQUIRED"))];
  const plan = fixturePlanner({ vehicles, snapshotCalled: () => snapshots++ });
  let expected;
  for (let index = 0; index < 10; index++) {
    let record;
    const proposal = await plan(run, (value) => { record = value; });
    assert.deepEqual(validateProposal(proposal), []);
    assert.equal(proposal.snapshot.sources.length, 3);
    const pages = JSON.parse(record.canonicalEvidence);
    assert.equal(record.evidenceSha256, fingerprint(pages));
    assert.equal(pages.filter((page) => page.toolName === "list_low_battery_vehicles").length, 2);
    for (const source of proposal.snapshot.sources) assert.equal(source.resultSha256, fingerprint(pages.filter((page) => page.toolName === source.toolName).map((page) => page.output)));
    const bytes = canonical({ record, proposal });
    if (index === 0) expected = bytes;
    assert.equal(bytes, expected);
    const charging = proposal.actions.filter((action) => action.type === "CHARGE");
    assert.deepEqual(charging.map((action) => action.vehicleId), ["veh_low_a", "veh_low_b"]);
    const moved = proposal.actions.filter((action) => action.type === "REDISTRIBUTE");
    assert.deepEqual(moved.flatMap((action) => action.vehicleIds), ["veh_high_a", "veh_high_b", "veh_high_c"]);
    const stage = moved.find((action) => action.targetAreaId === "area_stage");
    assert.deepEqual(stage.sourceEvidence[1].areaIds, ["area_center", "area_stage", "area_outside"]);
  }
  assert.equal(snapshots, 10);
});

test("mock planner respects battery, capacity, reserve, action limits, zero demand and stale evidence", async () => {
  const reproducible = (options, errorCode) => repeatPlan(fixturePlanner(options), run, errorCode);
  const chargingOnly = await reproducible({ demand: [] });
  assert.deepEqual(chargingOnly.actions.map((action) => action.type), ["CHARGE", "CHARGE"]);
  const redistributionOnly = await reproducible({ vehicles: combinedFleet.filter((item) => item.batteryPercent >= 30) });
  assert.ok(redistributionOnly.actions.every((action) => action.type === "REDISTRIBUTE"));
  assert.equal(await reproducible({ vehicles: [vehicle("keep", 80)], demand: combinedDemand }), null);
  assert.equal(await reproducible({ vehicles: [vehicle("keep", 31), vehicle("also", 39)], demand: combinedDemand }), null);
  const many = Array.from({ length: 12 }, (_, index) => vehicle(`large_${index}`, 90, "zone_002"));
  const manyLow = Array.from({ length: 12 }, (_, index) => vehicle(`small_${index}`, 15));
  const highDemand = Array.from({ length: 12 }, (_, index) => observation(`center_${index}`).payload);
  const limited = await reproducible({ vehicles: [...many, ...manyLow], demand: highDemand });
  assert.equal(limited.actions.filter((action) => action.type === "CHARGE").length, 5);
  assert.equal(limited.actions.filter((action) => action.type === "REDISTRIBUTE").length, 5);
  await reproducible({ asOf: new Date(Date.parse(NOW) - HOUR_MS).toISOString() }, "STALE_READ_MODEL");
  await reproducible({ demand: null }, "READ_MODEL_UNAVAILABLE");
});

test("planner batches demand queries across maps larger than the tool request limit and honors zero capacity", async () => {
  const areas = { ...areaMap }, limits = { ...capacities, area_south: 0, area_stage: 0 };
  for (let index = 0; index < 49; index++) {
    areas[`area_extra_${index}`] = `zone_extra_${index}`;
    limits[`area_extra_${index}`] = 0;
  }
  const snapshotProvider = { snapshot: () => ({ vehicles: combinedFleet, demand: combinedDemand, asOf: NOW }) };
  const service = createService({ snapshotProvider, areaMap: areas, clock, demandSource: "SYNTHETIC" });
  const plan = createPlanner({ service, areaMap: areas, capacities: limits, stagingArea: "area_stage" });
  let evidence;
  const proposal = await plan(run, (record) => { evidence = JSON.parse(record.canonicalEvidence); });
  const queried = evidence.filter((page) => page.toolName === "get_demand_by_area").flatMap((page) => page.input.areaIds);
  assert.equal(queried.length, Object.keys(areas).length + 1);
  assert.equal(queried.filter((area) => area === "area_outside").length, 1);
  assert.ok(proposal.actions.every((action) => action.type === "CHARGE"));
});

test("model adapter sends only sanitized synthetic evidence and handles selection, abstention, invalid output and timeouts", async () => {
  const env = { MCP_LLM_ENABLED: "true", MCP_LLM_SYNTHETIC_EVIDENCE_APPROVED: "true", MCP_LLM_API_KEY: "fixture-key", MCP_LLM_BASE_URL: "https://model.invalid/v1", MCP_LLM_MODEL: "fixture-model" };
  assert.throws(() => modelConfig(env, "REAL"), /requires SYNTHETIC/);
  assert.throws(() => modelConfig({ ...env, MCP_LLM_MODEL: "" }, "SYNTHETIC"), /endpoint, API key and model ID/);
  const llmRun = { ...run, mode: "LLM" };
  const adapter = (select) => modelConfig(env, "SYNTHETIC", async (_url, request) => {
    const input = JSON.parse(JSON.parse(request.body).messages[1].content);
    assert.ok(input.candidates.length);
    assert.doesNotMatch(JSON.stringify(input), /latitude|longitude|veh_|obs_|fixture-key/);
    return Response.json({ choices: [{ message: { content: JSON.stringify(select(input.candidates)) } }] });
  });
  assert.equal(await repeatPlan(fixturePlanner({ model: adapter(() => ({ actions: [] })) }), llmRun), null);
  const plan = fixturePlanner({ model: adapter(([candidate]) => ({ actions: [{ actionId: candidate.actionId, priority: "HIGH", rationale: "Priority charging." }] })) });
  const chosen = await repeatPlan(plan, llmRun);
  assert.equal(chosen.actions.length, 1);
  assert.deepEqual(validateProposal(chosen), []);
  const invalid = fixturePlanner({ model: adapter(() => ({ actions: [{ actionId: "action_madeup", priority: "HIGH", rationale: "Invented." }] })) });
  await repeatPlan(invalid, llmRun, "MODEL_OUTPUT_INVALID");
  const error = modelConfig(env, "SYNTHETIC", async () => new Response(null, { status: 503 }));
  await repeatPlan(fixturePlanner({ model: error }), llmRun, "MODEL_PROVIDER_ERROR");
  const timeout = modelConfig({ ...env, MCP_LLM_TIMEOUT_MS: "5" }, "SYNTHETIC", async (_url, { signal }) => delay(100, undefined, { signal }));
  await repeatPlan(fixturePlanner({ model: timeout }), llmRun, "MODEL_TIMEOUT");
});

async function eventually(get) {
  for (let count = 0; count < 250; count++) {
    const value = await get();
    if (value) return value;
    await delay(10);
  }
  assert.fail("Timed out waiting for a state transition");
}

test("HTTP runs are durable and idempotent, review decisions race atomically and audit recovers after outage", async (t) => {
  const { store, service } = await fixture(t);
  const plan = fixturePlanner();
  const runs = createRuns({ store, plan, clock, pollMs: 5 });
  let brokerOnline = false;
  const attempts = [], delivered = [];
  const audit = createAudit({ store, clock, pollMs: 5, async publish(event) {
    attempts.push(event);
    if (!brokerOnline) throw new Error("Test broker offline");
    delivered.push(event);
  } });
  await runs.init();
  await audit.init();
  runs.start();
  audit.start();
  const server = createHttpServer(service, { runs, audit });
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  t.after(async () => { await Promise.all([runs.stop(), audit.stop(), new Promise((resolve) => server.close(resolve))]); });
  const base = `http://127.0.0.1:${server.address().port}/api/v1`;
  const post = (path, payload, headers) => fetch(base + path, { method: "POST", body: JSON.stringify(payload), headers });
  const runPath = "/planner/runs";
  assert.equal((await post(runPath, {})).status, 400);
  const reply = await post(runPath, {}, { "Idempotency-Key": "fixture" });
  assert.equal(reply.status, 202);
  const created = await reply.json();
  assert.equal(reply.headers.get("Location"), "/api/v1" + runPath + "/" + created.runId);
  assert.equal((await (await post(runPath, { mode: "MOCK" }, { "Idempotency-Key": "fixture" })).json()).runId, created.runId);
  assert.equal((await post(runPath, { mode: "LLM" }, { "Idempotency-Key": "fixture" })).status, 409);
  const llm = await (await post(runPath, { mode: "LLM" }, { "Idempotency-Key": "unconfigured-model" })).json();
  const failed = await eventually(async () => {
    const current = await runs.get(llm.runId);
    return current.status === "FAILED" && current;
  });
  assert.equal(failed.error.code, "MODEL_DISABLED");
  assert.deepEqual(failed.proposalIds, []);
  assert.equal((await store.read()).runEvidence[llm.runId].validation, "FAILED");
  const completed = await eventually(async () => {
    const current = await (await fetch(base + runPath + "/" + created.runId)).json();
    return current.status === "COMPLETED" && current;
  });
  assert.equal((await store.read()).runEvidence[created.runId].validation, "PASSED");
  const path = "/proposals/" + completed.proposalIds[0];
  assert.equal((await fetch(base + path)).headers.get("Proposal-Audit-Status"), "PENDING");
  assert.equal((await post(path + "/approve", { operatorId: "" })).status, 400);
  const [approve, reject] = await Promise.all([
    post(path + "/approve", { operatorId: "operator_first", comment: "First" }),
    post(path + "/reject", { operatorId: "operator_second", comment: "Second" }),
  ]);
  const winner = approve.status === 202 ? approve : reject;
  const loser = approve.status === 202 ? reject : approve;
  assert.equal(winner.status, 202);
  assert.equal(loser.status, 409);
  assert.equal(winner.headers.get("Proposal-Audit-Status"), "PENDING");
  const decided = await winner.json();
  assert.equal(decided.operationalStateChanged, false);
  brokerOnline = true;
  const same = await post(path + (decided.status === "APPROVED" ? "/approve" : "/reject"), { operatorId: "operator_retry" });
  assert.equal(same.status, 200);
  assert.equal(same.headers.get("Proposal-Audit-Status"), "CONFIRMED");
  assert.deepEqual(await same.json(), decided);
  assert.equal((await fetch(base + path)).headers.get("Proposal-Audit-Status"), "CONFIRMED");
  assert.deepEqual(delivered.map((event) => event.eventType), ["RebalancingProposalCreated", `RebalancingProposal${decided.status === "APPROVED" ? "Approved" : "Rejected"}`]);
  assert.deepEqual(attempts[0], delivered[0]);
  assert.equal(delivered[1].operatorId, decided.approval.decision.operatorId);
  const schema = JSON.parse(await readFile(new URL("../../contracts/ai-mcp/v1/schemas/proposal-lifecycle.schema.json", import.meta.url)));
  for (const message of delivered) assert.deepEqual(validate(message, schema), []);
});

test("expired approvals reject at 24 hours, rejections remain open and legacy events reconstruct once", async (t) => {
  const { store } = await fixture(t);
  const example = JSON.parse(await readFile(new URL("../../contracts/ai-mcp/v1/examples/ai-proposal.pending.json", import.meta.url)));
  const original = Date.parse(example.snapshot.readModelAsOf);
  let now = original + 24 * HOUR_MS;
  await store.saveProposal(example);
  const audit = createAudit({ store, clock: () => new Date(now) });
  await assert.rejects(audit.decide(example.proposalId, "APPROVED", { operatorId: "operator_test" }), { code: "PROPOSAL_EXPIRED" });
  const rejected = await audit.decide(example.proposalId, "REJECTED", { operatorId: "operator_test" });
  assert.equal(rejected.proposal.status, "REJECTED");
  const legacy = { ...rejected.proposal, proposalId: "proposal_legacy_001" };
  await store.saveProposal(legacy);
  const fresh = { ...example, proposalId: "proposal_fresh_001" };
  await store.saveProposal(fresh);
  now--;
  assert.equal((await audit.decide(fresh.proposalId, "APPROVED", { operatorId: "operator_test" })).proposal.status, "APPROVED");
  now++;
  assert.equal((await audit.decide(fresh.proposalId, "APPROVED", { operatorId: "operator_other" })).proposal.approval.decision.operatorId, "operator_test");
  await audit.init();
  const events = Object.values((await store.read()).outbox).filter((entry) => entry.event.proposalId === legacy.proposalId);
  assert.deepEqual(events.map(({ event }) => [event.status, event.reconstructed]), [["PENDING_APPROVAL", true], ["REJECTED", true]]);
  await audit.init();
  assert.equal(Object.keys((await store.read()).outbox).length, 6);
});

test("restart fails interrupted runs, resumes queued runs, and recovers only the latest missed 02:00 UTC slot", async (t) => {
  const { store } = await fixture(t);
  let time = Date.parse("2026-11-12T01:59:00Z");
  const controlledClock = () => new Date(time);
  const plan = async (entry, record) => {
    const execute = fixturePlanner({ asOf: entry.startedAt, vehicles: [], demand: [] });
    return execute(entry, record);
  };
  const before = createRuns({ store, plan, clock: controlledClock, nightlyMode: "MOCK" });
  await before.init();
  const interrupted = await before.submit("interrupted", {});
  const queued = await before.submit("queued", {});
  await store.update((state) => { state.runs[interrupted.runId].status = "RUNNING"; });
  time = Date.parse("2026-11-16T10:34:00Z");
  const after = createRuns({ store, plan, clock: controlledClock, nightlyMode: "MOCK", pollMs: 5 });
  await after.init();
  assert.equal((await after.get(interrupted.runId)).error.code, "RUN_INTERRUPTED");
  assert.equal((await after.submit("queued", {})).runId, queued.runId);
  after.start();
  try {
    const scheduled = await eventually(async () => Object.values((await store.read()).runs).find((entry) => entry.scheduledFor && entry.status === "COMPLETED"));
    assert.equal(scheduled.scheduledFor, "2026-11-16T02:00:00.000Z");
    assert.equal(scheduled.startedAt, "2026-11-16T10:34:00.000Z");
    const evidence = JSON.parse((await store.read()).runEvidence[scheduled.runId].canonicalEvidence);
    assert.equal(evidence.find((page) => page.toolName === "get_demand_by_area").input.from, from);
    assert.equal((await after.get(queued.runId)).status, "COMPLETED");
    assert.deepEqual(scheduled.proposalIds, []);
    time = Date.parse("2026-11-17T02:00:00Z");
    await eventually(async () => Object.values((await store.read()).runs).some((entry) => entry.scheduledFor === "2026-11-17T02:00:00.000Z"));
    assert.equal(Object.values((await store.read()).runs).length, 4);
  } finally { await after.stop(); }
});
