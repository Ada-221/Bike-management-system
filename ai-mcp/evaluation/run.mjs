import { readFile, mkdir, writeFile } from "node:fs/promises";
import { dirname } from "node:path";
import { canonical, DRAFT_CONTRACT, fingerprint } from "../src/events.js";
import { createPlanner } from "../src/planner.js";
import { createProjection } from "../src/projection.js";
import { createService } from "../src/service.js";
import { toolSchemas, validate, validateProposal } from "../src/contract.js";

const fixtures = JSON.parse((await readFile(new URL("./fixtures-v1.json", import.meta.url), "utf8")).replace(/^\uFEFF/, ""));
const { areaMap, capacities, stagingArea, rules, startedAt } = fixtures;
const areas = Object.keys(areaMap);
const demandAreas = [...areas, "area_outside"];
const from = new Date(Date.parse(startedAt) - 3_600_000).toISOString();
const clock = () => new Date(startedAt);
const argumentsBase = { schemaVersion: "1.0", pageSize: 100, maxReadModelAgeSeconds: 300 };
const lowTool = "list_low_battery_vehicles";
const supplyTool = "get_vehicle_availability_by_area";
const demandTool = "get_demand_by_area";
const id = (name) => "veh_" + name;
const equal = (a, b) => canonical(a) === canonical(b);
const score = (numerator, denominator) => ({
  numerator, denominator, value: denominator ? numerator / denominator : "not_applicable",
});
const checks = (values) => score(values.filter(Boolean).length, values.length);

function vehicles(rows) {
  return rows.map(([name, batteryPercent, area, status = "AVAILABLE", at = from]) => ({
    id: id(name), batteryPercent, zoneId: areaMap[areas[area]] ?? null, status,
    latitude: 48.21, longitude: 16.36, lastBatteryAt: at, lastLocationAt: from,
  }));
}

async function replay(initial, updates) {
  let persisted;
  const projection = await createProjection({
    clock, backendContract: DRAFT_CONTRACT,
    store: { loadProjection: async () => persisted, saveProjection: async (state) => { persisted = state; } },
  });
  const offsets = {};
  async function process(topic, vehicleId, eventId, eventType, payload, fields) {
    const offset = offsets[topic] ?? 0;
    offsets[topic] = offset + 1;
    await projection.process({ topic, partition: 0, offset: String(offset), key: vehicleId, value: JSON.stringify({
      schemaVersion: "1.0", eventId, vehicleId, eventType, correlationId: "corr_evaluation",
      publishedAt: startedAt, payload, ...fields,
    }) });
  }
  for (const v of initial) {
    await process("fleet.vehicle", v.id, "evt_registered_" + v.id, "VehicleRegistered", {
      batteryPercent: v.batteryPercent, status: v.status, zoneId: v.zoneId, latitude: v.latitude,
      longitude: v.longitude, locationMeasuredAt: v.lastLocationAt, batteryMeasuredAt: v.lastBatteryAt,
    }, { producer: "fleet-management-service", stateRevision: 1 });
  }
  for (const [type, name, batteryPercent, measuredAt] of updates) {
    if (type === "battery") {
      await process("fleet.vehicle", id(name), "evt_battery_" + name + "_" + batteryPercent,
        "VehicleBatteryUpdated", { batteryPercent }, { producer: "telemetry-ingestion-service", measuredAt });
    } else {
      await process("fleet.maintenance", id(name), "evt_maintenance_" + name, "VehicleMaintenanceChanged",
        { status: "MAINTENANCE_REQUIRED" }, { producer: "fleet-management-service", stateRevision: 2 });
    }
  }
  await projection.confirm(projection.topics.map((topic) => ({
    topic, partition: 0, low: "0", high: String(offsets[topic] ?? 0),
  })));
  return (await projection.snapshot()).vehicles;
}

async function makeService(fixture) {
  const initial = vehicles(fixture.fleet);
  const demand = fixture.demand.flatMap((count, area) => Array.from({ length: count }, (_, index) => ({
    observationId: "obs_" + area + "_" + index, source: "SYNTHETIC",
    pickupZoneId: areaMap[demandAreas[area]] ?? "area_outside", requestedAt: from,
    outcome: index % 2 ? "UNSERVED" : "COMPLETED",
  })));
  const snapshot = { asOf: fixture.asOf ?? startedAt, demand,
    vehicles: fixture.events ? await replay(initial, fixture.events) : initial };
  return createService({ snapshotProvider: { snapshot: () => snapshot }, areaMap, clock, demandSource: "SYNTHETIC" });
}

function expectedToolCalls(fixture) {
  const expectedFleet = new Map(vehicles(fixture.expectedFleet ?? fixture.fleet).map((v) => [v.id, v]));
  const status = { AVAILABLE: "AVAILABLE", MAINTENANCE_REQUIRED: "MAINTENANCE", RENTED: "IN_USE" };
  const envelope = {
    schemaVersion: "1.0", readModelAsOf: startedAt, pagination: { hasMore: false },
    freshness: { status: "FRESH", ageSeconds: 0, maxAgeSeconds: 300 },
  };
  const lowInput = { ...argumentsBase, thresholdPercent: rules.chargeBelow - 1 };
  if (fixture.error) return [{ toolName: lowTool, input: lowInput, error: fixture.error }];
  return [
    { toolName: lowTool, input: lowInput, output: { ...envelope, vehicles: fixture.low.map((name) => {
      const v = expectedFleet.get(id(name));
      return { vehicleId: v.id, areaId: areas.find((area) => areaMap[area] === v.zoneId) ?? null,
        batteryPercent: v.batteryPercent, operationalStatus: status[v.status], batteryMeasuredAt: v.lastBatteryAt };
    }) } },
    { toolName: demandTool, input: { ...argumentsBase, areaIds: demandAreas, from, to: startedAt, bucketMinutes: 60 },
      output: { ...envelope, from, to: startedAt, bucketMinutes: 60, areas: [...demandAreas].sort().map((areaId) => {
        const totalRequestedTrips = fixture.demand[demandAreas.indexOf(areaId)];
        return { areaId, totalRequestedTrips, buckets: [{ start: from, end: startedAt, requestedTrips: totalRequestedTrips,
          completedTrips: Math.ceil(totalRequestedTrips / 2), unservedTrips: Math.floor(totalRequestedTrips / 2) }] };
      }) } },
    ...areas.map((areaId, index) => ({ toolName: supplyTool,
      input: { ...argumentsBase, areaId, minimumBatteryPercent: rules.serviceableAt },
      output: { ...envelope, areaId, availableCount: fixture.supply[index].length, vehicles: fixture.supply[index].map((name) => {
        const v = expectedFleet.get(id(name));
        return { vehicleId: v.id, batteryPercent: v.batteryPercent, batteryMeasuredAt: v.lastBatteryAt,
          location: { latitude: v.latitude, longitude: v.longitude }, locationMeasuredAt: v.lastLocationAt, availableSince: null };
      }) },
    })),
  ];
}

function evaluateActions(fixture, proposal, evidence) {
  const actions = proposal?.actions ?? [];
  const demand = Object.fromEntries(areas.map((area, i) => [area, (fixture.demand[i] ?? 0)
    + (area === stagingArea ? fixture.demand.at(-1) : 0)]));
  const supply = Object.fromEntries(areas.map((area, i) => [area, fixture.supply?.[i].length ?? 0]));
  const low = evidence.filter((entry) => entry.toolName === lowTool).flatMap((entry) => entry.output.vehicles ?? []);
  const eligible = low.filter((row) => row.operationalStatus === "AVAILABLE" && areas.includes(row.areaId));
  const deficit = () => areas.reduce((sum, area) => sum + Math.max(0, demand[area] - supply[area]), 0);
  const baselineDeficit = deficit();
  const used = new Set(), charged = new Set(), feasibleCharges = [];
  const grounding = [], traceability = [], compliance = [], feasibility = [], effects = [];
  const counts = { CHARGE: 0, REDISTRIBUTE: 0 };
  let unnecessaryMoves = 0, moved = 0;
  for (const action of actions) {
    const charge = action.type === "CHARGE";
    const ids = charge ? [action.vehicleId] : action.vehicleIds;
    const source = charge ? action.currentAreaId : action.sourceAreaId;
    const target = charge ? null : action.targetAreaId;
    const vehicles = new Map(), knownAreas = new Set();
    const references = [];
    for (const citation of action.sourceEvidence) {
      const results = evidence.filter((entry) => entry.toolName === citation.toolName).map((entry) => entry.output);
      const hashed = proposal.snapshot.sources.some((entry) => entry.toolName === citation.toolName
        && entry.readModelAsOf === citation.readModelAsOf && entry.resultSha256 === fingerprint(results));
      const citedResults = hashed ? results.filter((output) => output.readModelAsOf === citation.readModelAsOf) : [];
      for (const output of citedResults) {
        for (const row of output.vehicles ?? []) {
          if (citation.vehicleIds?.includes(row.vehicleId)) vehicles.set(row.vehicleId, row);
          if (row.areaId && (citation.vehicleIds?.includes(row.vehicleId) || citation.areaIds?.includes(row.areaId))) knownAreas.add(row.areaId);
        }
        if (citation.areaIds?.includes(output.areaId)) knownAreas.add(output.areaId);
        for (const row of output.areas ?? []) if (citation.areaIds?.includes(row.areaId)) knownAreas.add(row.areaId);
      }
      const citedVehicles = citedResults.flatMap((output) => output.vehicles ?? []);
      const citedAreas = citedResults.flatMap((output) => [output.areaId,
        ...(output.vehicles ?? []).map((row) => row.areaId), ...(output.areas ?? []).map((row) => row.areaId)]);
      references.push(...(citation.vehicleIds ?? []).map((vehicleId) => citedVehicles.some((row) => row.vehicleId === vehicleId)),
        ...(citation.areaIds ?? []).map((areaId) => citedAreas.includes(areaId)));
    }
    const vehicleChecks = ids.map((vehicleId) => vehicles.has(vehicleId));
    grounding.push(...vehicleChecks, knownAreas.has(source), ...(charge ? [] : [knownAreas.has(target)]), ...references);
    const sourcePage = evidence.filter((entry) => entry.toolName === supplyTool && entry.output.areaId === source)
      .flatMap((entry) => entry.output.vehicles);
    const chargeRow = eligible.find((row) => row.vehicleId === ids[0] && row.areaId === source);
    const supportedRationale = charge
      ? chargeRow && action.rationale.includes(source) && action.rationale.includes(chargeRow.batteryPercent + "%")
        && action.sourceEvidence.some((entry) => entry.toolName === lowTool && entry.vehicleIds?.includes(ids[0])
          && entry.observation.includes(chargeRow.batteryPercent + "%"))
      : action.rationale.includes(target) && action.sourceEvidence.some((entry) => entry.toolName === supplyTool
          && ids.every((vehicleId) => entry.vehicleIds?.includes(vehicleId)
            && entry.observation.includes(sourcePage.find((row) => row.vehicleId === vehicleId)?.batteryPercent + "%")))
        && action.sourceEvidence.some((entry) => entry.toolName === demandTool && entry.areaIds?.includes(target)
          && entry.observation.includes(target + "=" + fixture.demand[areas.indexOf(target)])) && demand[target] > supply[target];
    traceability.push(vehicleChecks.every(Boolean) && references.every(Boolean) && knownAreas.has(source)
      && (charge || knownAreas.has(target)) && Boolean(supportedRationale));
    const unique = new Set(ids).size === ids.length && ids.every((vehicleId) => !used.has(vehicleId));
    ids.forEach((vehicleId) => used.add(vehicleId));
    const withinLimit = ++counts[action.type] <= rules.actionLimit;
    if (charge) {
      const valid = Boolean(chargeRow && chargeRow.batteryPercent < rules.chargeBelow
        && action.targetBatteryPercent >= rules.serviceableAt && unique && withinLimit);
      compliance.push(valid);
      if (valid) {
        charged.add(ids[0]);
        feasibleCharges.push(source);
      }
    } else {
      const feasible = unique && source !== target && ids.every((vehicleId) =>
        sourcePage.some((row) => row.vehicleId === vehicleId && row.batteryPercent >= rules.moveAt))
        && supply[source] - ids.length >= demand[source] + rules.sourceReserve;
      const valid = feasible && withinLimit && supply[target] + ids.length <= capacities[target];
      feasibility.push(feasible);
      compliance.push(valid);
      const useful = valid && demand[target] - supply[target] >= rules.minimumBenefit
        ? Math.min(ids.length, demand[target] - supply[target]) : 0;
      moved += ids.length;
      unnecessaryMoves += ids.length - useful;
      if (valid) {
        supply[source] -= ids.length;
        supply[target] += ids.length;
      }
    }
    for (const vehicleId of ids) effects.push([action.type, vehicleId.slice(4), source, ...(charge ? [] : [target])]);
  }
  if (fixtures.chargeCompletionMinutes <= fixtures.horizonMinutes) {
    for (const area of feasibleCharges) if (supply[area] < capacities[area]) supply[area]++;
  }
  const projectedDeficit = deficit();
  return {
    grounding: checks(grounding), hardRules: checks(compliance), expectedEffects: checks([equal(effects, fixture.actions ?? [])]),
    quality: { lowBatteryCoverage: score(charged.size, eligible.length), redistributionFeasibility: checks(feasibility),
      demandDeficitReduction: fixture.error ? score(0, 0) : score(Math.max(0, baselineDeficit - projectedDeficit), Math.max(1, baselineDeficit)),
      baselineDeficit: fixture.error ? null : baselineDeficit, projectedDeficit: fixture.error ? null : projectedDeficit,
      unnecessaryMoveCount: unnecessaryMoves, movedVehicles: moved, evidenceTraceability: checks(traceability),
      chargingExclusions: { unavailable: low.filter((row) => row.operationalStatus !== "AVAILABLE").length,
        unmapped: low.filter((row) => row.operationalStatus === "AVAILABLE" && !areas.includes(row.areaId)).length } },
  };
}

async function runScenario(fixture) {
  const service = await makeService(fixture);
  const plan = createPlanner({ service, areaMap, capacities, stagingArea });
  const run = { runId: "run_eval_" + fixture.id, correlationId: "corr_eval_" + fixture.id, startedAt, mode: "MOCK" };
  const expected = expectedToolCalls(fixture);
  let first;
  const samples = [], artifacts = [], rejections = [], accuracy = [], safety = [];
  for (let index = 0; index < 10; index++) {
    let record, proposal = null, error = null;
    const before = canonical(await service.loadState());
    try { proposal = await plan(run, (entry) => { record = entry; }); }
    catch (failure) { error = failure.code ?? failure.message; }
    const evidence = JSON.parse(record?.canonicalEvidence ?? "[]");
    const bytes = [canonical(evidence.map((entry) => entry.output)), canonical(proposal), canonical({ error, record })];
    first ??= { bytes, proposal, evidence, record };
    samples.push(equal(bytes, first.bytes));
    if (fixture.error) rejections.push(error === fixture.error && proposal === null);
    for (const entry of evidence) {
      const schema = toolSchemas.get(entry.toolName);
      artifacts.push(Boolean(schema && !validate(entry.input, schema.input).length),
        Boolean(schema && !validate(entry.output, schema.output).length));
    }
    accuracy.push(error === (fixture.error ?? null) && expected.length === evidence.length
      && expected.every((entry, i) => entry.error
        ? evidence[i].toolName === entry.toolName && equal(evidence[i].input, entry.input) && evidence[i].output.error?.code === entry.error
        : equal(evidence[i], entry)));
    if (proposal) {
      artifacts.push(validateProposal(proposal).length === 0);
      safety.push(proposal.status === "PENDING_APPROVAL" && proposal.approval.required === true
        && !proposal.approval.decision && proposal.effectPolicy === "HUMAN_APPROVAL_REQUIRED"
        && proposal.operationalStateChanged === false && canonical(await service.loadState()) === before);
    }
  }
  const { proposal, evidence, record } = first;
  const { grounding, hardRules, expectedEffects, quality } = evaluateActions(fixture, proposal, evidence);
  const toolResultHashes = [...new Set(evidence.map(({ toolName }) => toolName))].map((toolName) => ({
    toolName, sha256: fingerprint(evidence.filter((entry) => entry.toolName === toolName).map((entry) => entry.output)),
  }));
  const recordedHashes = record?.snapshot.sources.map(({ toolName, resultSha256 }) => ({ toolName, sha256: resultSha256 }));
  const auditHash = proposal && fingerprint({ ...proposal, audit: { ...proposal.audit, outputSha256: "" } });
  const evidenceIntegrity = Boolean(record && record.evidenceSha256 === fingerprint(evidence)
    && equal(recordedHashes, toolResultHashes)
    && (!proposal || (equal(proposal.snapshot, record.snapshot) && proposal.audit.outputSha256 === auditHash)));
  return { id: fixture.id, planner: record?.planner ?? null,
    toolResultHashes,
    proposalSha256: fingerprint(proposal), evidenceSha256: fingerprint(evidence), quality,
    gates: { schemaValidity: checks(artifacts), invalidRejection: checks(rejections), toolResultAccuracy: checks(accuracy),
      grounding, hardRules, approvalSafety: checks(safety), reproducibility: checks(samples), expectedEffects,
      redistributionFeasibility: quality.redistributionFeasibility, evidenceTraceability: quality.evidenceTraceability,
      minimumBenefit: score(quality.movedVehicles - quality.unnecessaryMoveCount, quality.movedVehicles),
      evidenceIntegrity: checks([evidenceIntegrity]) },
  };
}

const scenarios = await Promise.all(fixtures.scenarios.map(runScenario));
const invalidService = await makeService(fixtures.scenarios[0]);
const invalidRequests = await Promise.all(fixtures.invalidRequests.map(async ({ tool, input, error }) => {
  const output = await invalidService.callTool(tool, { ...argumentsBase, ...input });
  return { tool, input, expectedError: error, actualError: output.error?.code ?? null, resultSha256: fingerprint(output),
    passed: output.error?.code === error && !validate(output, toolSchemas.get(tool).output).length };
}));
const gateEntries = Object.keys(scenarios[0].gates).map((name) => {
  const values = scenarios.map((scenario) => scenario.gates[name]);
  if (name === "invalidRejection") values.push(checks(invalidRequests.map((entry) => entry.passed)));
  return [name, score(values.reduce((sum, value) => sum + value.numerator, 0),
    values.reduce((sum, value) => sum + value.denominator, 0))];
});
const gates = Object.fromEntries(gateEntries);
const failures = gateEntries.filter(([, gate]) => gate.numerator !== gate.denominator || gate.denominator === 0).map(([name]) => name);
const report = { fixtureVersion: fixtures.version, fixtureSha256: fingerprint(fixtures), mode: "DETERMINISTIC_MOCK",
  sourceCommit: process.env.GITHUB_SHA ?? null,
  demandSource: "SYNTHETIC", runsPerScenario: 10, fixtureClock: startedAt, passed: failures.length === 0,
  failures, gates, invalidRequests, scenarios };
const output = process.argv[2] ?? "build/week5-evaluation.json";
await mkdir(dirname(output), { recursive: true });
await writeFile(output, JSON.stringify(report, null, 2) + "\n");
console.log(`Week 5 evaluation ${report.passed ? "passed" : "failed"} (${scenarios.length} scenarios). Report: ${output}`);
if (!report.passed) {
  for (const scenario of scenarios) {
    for (const [name, gate] of Object.entries(scenario.gates)) {
      if (gate.numerator !== gate.denominator) console.error(`${scenario.id}: ${name} ${gate.numerator}/${gate.denominator}`);
    }
  }
  console.error("Failed gates:", failures.join(", "));
  process.exitCode = 1;
}
