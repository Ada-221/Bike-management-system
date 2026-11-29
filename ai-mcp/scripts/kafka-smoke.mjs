// Runs inside an isolated Compose stack. All fleet mutations use the real REST and telemetry producers.
import assert from "node:assert/strict";
import { readFile, writeFile } from "node:fs/promises";
import { setTimeout as delay } from "node:timers/promises";
import { Kafka, logLevel } from "kafkajs";
import { toolSchemas, validate } from "../src/contract.js";
import { FLEET_CONTRACT } from "../src/events.js";

assert.equal(process.env.MCP_BACKEND_EVENT_CONTRACT, FLEET_CONTRACT);
const mcp = "http://127.0.0.1:8083";
const fleet = "http://fleet-management-service:8080/api/v1";
const dashboard = "http://operator-dashboard/api/v1";
const file = "/data/smoke-evidence.json";
const mode = process.argv[2];
const key = "fleet-smoke-rental-1";
const riderId = "rider-smoke";
const center = { areaId: "area_center" };

async function request(base, path, { method = "GET", body, expected = 200, headers = {}, auditStatus } = {}) {
  const response = await fetch(base + path, {
    method,
    headers: { "content-type": "application/json", ...headers },
    ...(body === undefined ? {} : { body: JSON.stringify(body) }),
  });
  const text = await response.text();
  assert.equal(response.status, expected, `${method} ${path}: ${text}`);
  if (auditStatus) assert.equal(response.headers.get("Proposal-Audit-Status"), auditStatus, text);
  return JSON.parse(text);
}

async function call(name, args) {
  const rpc = await request(mcp, "/mcp", {
    method: "POST", headers: { "MCP-Protocol-Version": "2026-07-28" },
    body: { jsonrpc: "2.0", id: 1, method: "tools/call",
      _meta: { "io.modelcontextprotocol/protocolVersion": "2026-07-28" },
      params: { name, arguments: { schemaVersion: "1.0", maxReadModelAgeSeconds: 300, pageSize: 100, ...args } } },
  });
  const result = rpc.result?.structuredContent;
  assert.ok(result, JSON.stringify(rpc));
  assert.deepEqual(validate(result, toolSchemas.get(name).output), []);
  return result;
}

async function waitFor(predicate) {
  const deadline = Date.now() + 60000;
  while (Date.now() < deadline) {
    if (await predicate()) return;
    await delay(250);
  }
  throw new Error("Timed out waiting for integrated state: " + await (await fetch(mcp + "/ready")).text());
}

const availability = (args = {}) => call("get_vehicle_availability_by_area", { ...center, ...args });
const low = (thresholdPercent = 100) => call("list_low_battery_vehicles", { thresholdPercent });
const vehicle = (id, base = fleet) => request(base, "/vehicles/" + id);
const register = (label, batteryPercent, latitude = 48.21, longitude = 16.36) => request(fleet, "/vehicles", {
  method: "POST", expected: 201, body: { label, batteryPercent, type: "E_BIKE", latitude, longitude },
});
const save = (value) => writeFile(file, JSON.stringify(value));
const find = (result, id) => result.vehicles?.find((v) => v.vehicleId === id);
const demand = (window) => call("get_demand_by_area", { areaIds: ["area_center", "area_south", "area_staging", "area_outside"], bucketMinutes: 60, ...window });
const moves = (proposal, id) => proposal.actions.some((action) => action.type === "REDISTRIBUTE" && action.vehicleIds.includes(id));
async function runPlanner(key) {
  const queued = await request(mcp, "/api/v1/planner/runs", { method: "POST", expected: 202, headers: { "Idempotency-Key": key } });
  let current;
  await waitFor(async () => {
    current = await request(mcp, "/api/v1/planner/runs/" + queued.runId);
    return ["COMPLETED", "FAILED"].includes(current.status);
  });
  assert.equal(current.status, "COMPLETED", JSON.stringify(current));
  assert.equal(current.proposalIds.length, 1);
  return request(mcp, "/api/v1/proposals/" + current.proposalIds[0]);
}
async function assertParkedLocation(id) {
  const { projection } = JSON.parse(await readFile("/data/state.json"));
  const parked = projection.confirmed.vehicles.find((v) => v.id === id);
  assert.equal(parked.zoneId, null);
  assert.deepEqual([parked.latitude, parked.longitude], [48.24, 16.40]);
}

if (mode === "seed") {
  const working = await register("SMOKE-RENT", 92);
  assert.equal(working.id, "veh_001");
  const charging = await register("SMOKE-CHARGE", 12);
  const plannerCandidate = await register("SMOKE-PLANNER", 25, 48.1858, 16.3758);
  const replacement = await register("SMOKE-REPLACEMENT", 80);
  assert.equal(replacement.id, "veh_004");
  await register("SMOKE-RESERVE", 62);
  for (const battery of [82, 77, 62]) await register("SMOKE-STAGE-" + battery, battery, 48.25, 16.42);
  assert.equal(charging.status, "MAINTENANCE_REQUIRED");
  await waitFor(async () => (await availability()).availableCount === 3
    && find(await availability(), working.id)?.batteryPercent === 92
    && (await availability({ areaId: "area_staging" })).availableCount === 3
    && find(await low(20), charging.id)?.operationalStatus === "MAINTENANCE"
    && find(await low(29), plannerCandidate.id)?.operationalStatus === "AVAILABLE");

  const hour = 3_600_000, end = Math.floor(Date.now() / hour) * hour;
  const window = { from: new Date(end - hour).toISOString(), to: new Date(end).toISOString() };
  let demandAreas;
  await waitFor(async () => {
    demandAreas = (await demand(window)).areas;
    const bucket = demandAreas?.find((area) => area.areaId === "area_south").buckets[0];
    return bucket?.completedTrips === 60 && bucket.unservedTrips === 60;
  });
  assert.equal(demandAreas.find((area) => area.areaId === "area_outside").totalRequestedTrips, 1);
  const proposal = await runPlanner("week4-smoke-seed");
  assert.ok(proposal.actions.some((action) => action.type === "CHARGE" && action.vehicleId === plannerCandidate.id));
  assert.ok(moves(proposal, working.id));
  assert.ok(!moves(proposal, replacement.id));
  assert.equal(proposal.actions.filter((action) => action.type === "REDISTRIBUTE" && action.sourceAreaId === "area_staging" && action.targetAreaId === "area_south").length, 1);
  const fleetBefore = await request(fleet, "/vehicles");
  const approved = await request(mcp, `/api/v1/proposals/${proposal.proposalId}/approve`, {
    method: "POST", body: { operatorId: "operator_smoke" }, auditStatus: "CONFIRMED",
  });
  assert.equal(approved.status, "APPROVED");
  assert.equal(approved.operationalStateChanged, false);
  assert.deepEqual(await request(fleet, "/vehicles"), fleetBefore);
  const awaitingDecision = await runPlanner("week4-smoke-outage-decision");
  await save({ workingId: working.id, chargingId: charging.id, replacementId: replacement.id,
    proposalId: proposal.proposalId, pendingId: awaitingDecision.proposalId, window, demandAreas });
} else {
  const evidence = JSON.parse(await readFile(file));
  const { workingId, chargingId, replacementId } = evidence;
  if (mode === "rent") {
    await waitFor(async () => {
      const [api, model] = await Promise.all([vehicle(workingId, dashboard), availability()]);
      return api.batteryPercent === 73 && api.latitude === 48.2106 && find(model, workingId)?.batteryPercent === 73;
    });
    const proposal = await runPlanner("week5-smoke-out-of-order");
    assert.ok(moves(proposal, replacementId));
    assert.ok(!moves(proposal, workingId));
    const nearby = await request(fleet, "/vehicles/nearby?lat=48.21&lon=16.36");
    assert.ok(nearby.some((v) => v.id === workingId));
    const options = { method: "POST", body: { vehicleId: workingId, riderId }, headers: { "Idempotency-Key": key } };
    const rental = await request(fleet, "/rentals", { ...options, expected: 201 });
    assert.deepEqual(await request(fleet, "/rentals", options), rental);
    await waitFor(async () => find(await low(), workingId)?.operationalStatus === "IN_USE");
    assert.equal(find(await availability(), workingId), undefined);
    await save({ ...evidence, rentalId: rental.id });
  } else if (mode === "fault-return") {
    await waitFor(async () => (await vehicle(workingId, dashboard)).status === "MAINTENANCE_REQUIRED"
      && find(await low(), workingId)?.operationalStatus === "MAINTENANCE"
      && find(await low(), replacementId)?.operationalStatus === "MAINTENANCE");
    assert.equal(find(await availability(), replacementId), undefined);
    const proposal = await runPlanner("week5-smoke-fault");
    assert.ok(!moves(proposal, replacementId));
    assert.ok(!moves(proposal, workingId));
    const afterReplay = await vehicle(workingId, dashboard);
    assert.equal(afterReplay.batteryPercent, 65);
    assert.equal(afterReplay.latitude, 48.2105);
    assert.equal(afterReplay.longitude, 16.3605);
    assert.equal(find(await low(), workingId)?.batteryPercent, 65);
    assert.equal((await request(dashboard, "/fleet/status")).activeRentals, 1);
    const nearby = await request(fleet, "/vehicles/nearby?lat=48.21&lon=16.36");
    assert.ok(nearby.every((v) => ![workingId, replacementId].includes(v.id)));
    const recovered = await request(fleet, `/rentals?riderId=${riderId}&status=ACTIVE`);
    assert.deepEqual(recovered.map((trip) => trip.id), [evidence.rentalId]);
    const path = `/rentals/${evidence.rentalId}/return`;
    const returned = await request(fleet, path, { method: "POST", body: { latitude: 48.24, longitude: 16.40 } });
    assert.equal(returned.status, "COMPLETED");
    assert.deepEqual(await request(fleet, path, { method: "POST", body: { latitude: 48.21, longitude: 16.36 } }), returned);
    const parked = await vehicle(workingId);
    assert.equal(parked.zoneId, null);
    assert.equal(parked.status, "MAINTENANCE_REQUIRED");
    assert.equal((await request(dashboard, "/fleet/status")).activeRentals, 0);
    await waitFor(async () => {
      const result = find(await low(), workingId);
      return result?.areaId === null && result.operationalStatus === "MAINTENANCE";
    });
    await assertParkedLocation(workingId);
    evidence.vehicleState = (await low()).vehicles;
    await save(evidence);
  } else if (mode === "outage") {
    await waitFor(async () => (await fetch(mcp + "/ready")).status === 503);
    const first = await availability();
    assert.ok(first.vehicles.every((v) => ![workingId, replacementId].includes(v.vehicleId)));
    await delay(2500);
    assert.equal((await availability()).readModelAsOf, first.readModelAsOf);
    assert.equal((await availability({ maxReadModelAgeSeconds: 0 })).error.code, "STALE_READ_MODEL");
    const fleetBefore = await request(fleet, "/vehicles");
    const rejected = await request(mcp, `/api/v1/proposals/${evidence.pendingId}/reject`, {
      method: "POST", body: { operatorId: "operator_smoke" }, expected: 202, auditStatus: "PENDING",
    });
    assert.equal(rejected.status, "REJECTED");
    assert.equal(rejected.operationalStateChanged, false);
    assert.deepEqual(await request(fleet, "/vehicles"), fleetBefore);
    const queued = await register("SMOKE-OUTBOX", 85);
    await save({ ...evidence, queuedId: queued.id });
  } else if (mode === "verify") {
    await waitFor(async () => (await fetch(mcp + "/ready")).ok
      && (!evidence.queuedId || find(await availability(), evidence.queuedId)?.batteryPercent === 85));
    const result = await low();
    assert.deepEqual(result.vehicles.filter((v) => v.vehicleId !== evidence.queuedId), evidence.vehicleState);
    await assertParkedLocation(workingId);
    assert.equal(find(result, chargingId)?.operationalStatus, "MAINTENANCE");
    assert.deepEqual((await demand(evidence.window)).areas, evidence.demandAreas);
    const proposal = await request(mcp, "/api/v1/proposals/" + evidence.proposalId, { auditStatus: "CONFIRMED" });
    assert.equal(proposal.status, "APPROVED");
    assert.equal(proposal.operationalStateChanged, false);
    if (evidence.queuedId) {
      await waitFor(async () => (await fetch(mcp + "/api/v1/proposals/" + evidence.pendingId)).headers.get("Proposal-Audit-Status") === "CONFIRMED");
      assert.equal((await request(mcp, "/api/v1/proposals/" + evidence.pendingId)).status, "REJECTED");
    }
  } else if (mode === "audit") {
    const proposals = await Promise.all([evidence.proposalId, evidence.pendingId]
      .map((id) => request(mcp, "/api/v1/proposals/" + id, { auditStatus: "CONFIRMED" })));
    const schema = JSON.parse(await readFile(new URL("../../contracts/ai-mcp/v1/schemas/proposal-lifecycle.schema.json", import.meta.url)));
    const kafka = new Kafka({ brokers: process.env.MCP_KAFKA_BROKERS.split(","), logLevel: logLevel.WARN });
    const consumer = kafka.consumer({ groupId: "week5-smoke-audit-reader" });
    const events = new Map();
    await consumer.connect();
    try {
      await consumer.subscribe({ topic: "fleet.proposal", fromBeginning: true });
      await consumer.run({ eachMessage: async ({ message }) => {
        const event = JSON.parse(message.value);
        if (proposals.some(({ proposalId }) => proposalId === event.proposalId)) {
          events.set(event.eventId, { event, key: message.key?.toString() });
        }
      } });
      await waitFor(() => proposals.every((proposal) => [...events.values()].some(({ event }) =>
        event.proposalId === proposal.proposalId && event.status === proposal.status)));
      const trace = [];
      for (const proposal of proposals) {
        const lifecycle = [...events.values()].filter(({ event }) => event.proposalId === proposal.proposalId);
        assert.deepEqual(lifecycle.map(({ event }) => event.status), ["PENDING_APPROVAL", proposal.status]);
        for (const { event, key } of lifecycle) {
          assert.deepEqual(validate(event, schema), []);
          assert.equal(key, proposal.proposalId);
          assert.equal(event.runId, proposal.runId);
          assert.equal(event.correlationId, proposal.audit.correlationId);
          assert.equal(event.reconstructed, false);
          trace.push(event);
        }
        const decision = lifecycle[1].event;
        assert.equal(decision.operatorId, proposal.approval.decision.operatorId);
        assert.equal(decision.decidedAt, proposal.approval.decision.decidedAt);
      }
      console.log(JSON.stringify(trace, null, 2));
    } finally {
      await consumer.disconnect();
    }
  } else throw new Error(`Unknown mode ${mode}`);
}
console.log(`PASS real fleet Kafka smoke: ${mode}`);
