import { canonical, fingerprint } from "./events.js";
import { HOUR_MS, OUTSIDE } from "./demand.js";
import { validateProposal } from "./contract.js";
import { ServiceError } from "./errors.js";

const LOW_BATTERY = "list_low_battery_vehicles";
const AVAILABILITY = "get_vehicle_availability_by_area";
const DEMAND = "get_demand_by_area";
const MOCK = { plannerVersion: "2.0.0", mode: "DETERMINISTIC_MOCK", modelProvider: "local", modelId: "deterministic-mock-v2", temperature: 0, seed: 1 };
const priority = ["LOW", "MEDIUM", "HIGH", "CRITICAL"];
const compareId = (a, b) => a < b ? -1 : a > b ? 1 : 0;

export function planningAreas(areaMap, capacities, stagingArea) {
  const areas = Object.keys(areaMap).sort(compareId);
  if (!Object.hasOwn(areaMap, stagingArea) || ["area_center", "area_south"].includes(stagingArea)) throw new Error("Configure a dedicated mapped staging area with MCP_STAGING_AREA");
  if (areas.some((area) => !Number.isSafeInteger(capacities[area]) || capacities[area] < 0) ||
    Object.keys(capacities).some((area) => !Object.hasOwn(areaMap, area))) throw new Error("Configure a nonnegative serviceable capacity for every mapped area");
  return areas;
}

export function createPlanner({ service, areaMap, capacities, stagingArea, model }) {
  const areas = planningAreas(areaMap, capacities, stagingArea);
  return async function plan(run, recordEvidence) {
    const now = Date.parse(run.startedAt);
    let snapshot;
    try { snapshot = await service.loadState(); }
    catch (error) { throw new ServiceError("READ_MODEL_UNAVAILABLE", error.message, error.retryable ?? true); }
    const to = Math.floor(now / HOUR_MS) * HOUR_MS;
    const fromIso = new Date(to - HOUR_MS).toISOString(), toIso = new Date(to).toISOString();
    const evidence = [];
    async function collect(toolName, query, field) {
      const values = [];
      let cursor;
      do {
        const input = { schemaVersion: "1.0", pageSize: 100, maxReadModelAgeSeconds: 300, ...query, ...(cursor ? { cursor } : {}) };
        const output = await service.callTool(toolName, input, { snapshot, now });
        evidence.push({ toolName, input, output });
        if (output.error) throw new ServiceError(output.error.code, output.error.message, output.error.retryable);
        values.push(...output[field]);
        cursor = output.pagination.nextCursor;
      } while (cursor);
      return values;
    }
    const asOf = snapshot.asOf;
    const planner = run.mode === "LLM" ? model?.identity : MOCK;
    let lowBattery, demand, supply, pinnedEvidence;
    try {
      lowBattery = await collect(LOW_BATTERY, { thresholdPercent: 29 }, "vehicles");
      demand = [];
      const demandAreas = [...areas, OUTSIDE];
      for (let offset = 0; offset < demandAreas.length; offset += 50) {
        const areaIds = demandAreas.slice(offset, offset + 50);
        demand.push(...await collect(DEMAND, { areaIds, from: fromIso, to: toIso, bucketMinutes: 60 }, "areas"));
      }
      supply = new Map();
      for (const area of areas) supply.set(area, await collect(AVAILABILITY, { areaId: area, minimumBatteryPercent: 30 }, "vehicles"));
    } finally {
      const sources = [...new Set(evidence.map((entry) => entry.toolName))].map((toolName) => ({
        toolName, readModelAsOf: asOf, resultSha256: fingerprint(evidence.filter((entry) => entry.toolName === toolName).map((entry) => entry.output)),
      }));
      pinnedEvidence = { snapshotId: `snapshot_${fingerprint({ asOf, sources }).slice(0, 24)}`, readModelAsOf: asOf, sources };
      await recordEvidence({ snapshot: pinnedEvidence, planner, canonicalEvidence: canonical(evidence), evidenceSha256: fingerprint(evidence) });
    }
    if (!planner) throw new ServiceError("MODEL_DISABLED", "LLM mode is disabled");
    const forecast = Object.fromEntries(demand.map((area) => [area.areaId, area.totalRequestedTrips]));
    const forecasts = areas.map((area) => ({
      area, demand: forecast[area] + (area === stagingArea ? forecast[OUTSIDE] : 0),
      capacity: capacities[area], serviceable: supply.get(area).length,
    }));
    const actions = buildCandidates({ lowBattery, supply, forecasts, forecast, stagingArea, asOf, fromIso, toIso });
    const selected = run.mode === "LLM" && actions.length
      ? selectActions(actions, await model.select({
        interval: { from: fromIso, to: toIso }, forecasts,
        candidates: actions.map(({ actionId, type, currentAreaId, sourceAreaId, targetAreaId, priority, rationale }) => ({
          actionId, type, currentAreaId, sourceAreaId, targetAreaId, priority, rationale,
        })),
      }))
      : actions;
    if (!selected.length) return null;
    const proposal = {
      schemaVersion: "1.0", proposalId: `proposal_${fingerprint(run.runId).slice(0, 24)}`, runId: run.runId, createdAt: run.startedAt,
      status: "PENDING_APPROVAL", effectPolicy: "HUMAN_APPROVAL_REQUIRED", operationalStateChanged: false,
      snapshot: pinnedEvidence,
      planner, actions: selected, approval: { required: true },
      audit: { correlationId: run.correlationId, createdBy: "ai-planner", promptTemplateVersion: "1.0", outputSha256: "",
        validation: { schema: "PASSED", knownIdGrounding: "PASSED", hardRules: "PASSED", approvalSafety: "PASSED" } },
    };
    proposal.audit.outputSha256 = fingerprint(proposal);
    const errors = validateProposal(proposal);
    if (errors.length) throw new ServiceError(run.mode === "LLM" ? "MODEL_OUTPUT_INVALID" : "INTERNAL_ERROR", errors[0]);
    return proposal;
  };
}

function buildCandidates({ lowBattery, supply, forecasts, forecast, stagingArea, asOf, fromIso, toIso }) {
  const actions = lowBattery.filter((v) => v.operationalStatus === "AVAILABLE" && supply.has(v.areaId)).slice(0, 5).map((v) => ({
    actionId: `action_${fingerprint(["CHARGE", v.vehicleId]).slice(0, 16)}`, type: "CHARGE", priority: v.batteryPercent <= 10 ? "HIGH" : "MEDIUM",
    vehicleId: v.vehicleId, currentAreaId: v.areaId, targetBatteryPercent: 80,
    rationale: `An available vehicle in ${v.areaId} has ${v.batteryPercent}% battery.`,
    sourceEvidence: [{ toolName: LOW_BATTERY, readModelAsOf: asOf, vehicleIds: [v.vehicleId],
      observation: `AVAILABLE at ${v.batteryPercent}% battery.` }], warnings: [],
  }));
  const donors = forecasts.map(({ area, demand, serviceable }) => ({
    area, remaining: serviceable - demand - 1,
    vehicles: supply.get(area).filter((v) => v.batteryPercent >= 40).sort((a, b) => b.batteryPercent - a.batteryPercent || compareId(a.vehicleId, b.vehicleId)),
  })).filter((area) => area.remaining > 0 && area.vehicles.length);
  const targets = forecasts.map(({ area, demand, capacity, serviceable }) => ({
    area, deficit: demand - serviceable, remaining: Math.min(demand, capacity) - serviceable,
  })).filter((area) => area.remaining > 0);
  const order = (a, b) => b.remaining - a.remaining || compareId(a.area, b.area);
  for (let count = 0; count < 5; count++) {
    const source = donors.filter((d) => d.remaining > 0 && d.vehicles.length).sort(order)[0];
    const target = targets.filter((d) => d.remaining > 0).sort((a, b) => b.deficit - a.deficit || compareId(a.area, b.area))[0];
    if (!source || !target) break;
    const vehicle = source.vehicles.shift();
    source.remaining--;
    target.remaining--;
    target.deficit--;
    const forecastAreas = [source.area, target.area, ...([source.area, target.area].includes(stagingArea) ? [OUTSIDE] : [])];
    actions.push({
      actionId: `action_${fingerprint(["REDISTRIBUTE", vehicle.vehicleId, target.area]).slice(0, 16)}`, type: "REDISTRIBUTE", priority: "MEDIUM",
      vehicleIds: [vehicle.vehicleId], sourceAreaId: source.area, targetAreaId: target.area,
      rationale: `Move a serviceable vehicle to ${target.area} to meet forecast demand within capacity.`,
      sourceEvidence: [
        { toolName: AVAILABILITY, readModelAsOf: asOf, areaIds: [source.area, target.area], vehicleIds: [vehicle.vehicleId],
          observation: `Available at ${vehicle.batteryPercent}% battery.` },
        { toolName: DEMAND, readModelAsOf: asOf, areaIds: forecastAreas,
          observation: `${fromIso} to ${toIso}: ${forecastAreas.map((area) => `${area}=${forecast[area]}`).join(", ")} requested trips.` },
      ], warnings: [],
    });
  }
  return actions;
}

// Every candidate is a unique vehicle. Donor reserves and target limits hold for
// the entire list independently, so any subset or ordering preserves them.
function selectActions(actions, response) {
  const invalid = () => new ServiceError("MODEL_OUTPUT_INVALID", "Model must return unique candidate action IDs with valid priorities and explanations");
  if (!response || Object.keys(response).length !== 1 || !Array.isArray(response.actions)) throw invalid();
  const remaining = new Map(actions.map((action) => [action.actionId, action]));
  return response.actions.map((selection) => {
    if (!selection || typeof selection !== "object" || Object.keys(selection).length !== 3 ||
      !remaining.has(selection.actionId) || !priority.includes(selection.priority) ||
      typeof selection.rationale !== "string" || !selection.rationale.trim() || selection.rationale.length > 1000) throw invalid();
    const action = remaining.get(selection.actionId);
    const knownAreas = new Set([action.currentAreaId, action.sourceAreaId, action.targetAreaId]);
    const mentionedIds = selection.rationale.match(/\b(?:veh|area|zone)_[A-Za-z0-9_-]+/g) ?? [];
    if (mentionedIds.some((id) => !knownAreas.has(id))) throw invalid();
    remaining.delete(selection.actionId);
    return { ...action, priority: selection.priority, rationale: selection.rationale };
  });
}
