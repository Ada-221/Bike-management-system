import { createHash, randomBytes } from "node:crypto";
export { createJsonStore } from "./store.js";
import { toolSchemas, validate } from "./contract.js";
import { demandByArea, demandInterval, OUTSIDE } from "./demand.js";
import { ServiceError } from "./errors.js";
export { ServiceError } from "./errors.js";

const vehicleIdPattern = /^veh_[A-Za-z0-9][A-Za-z0-9_-]{2,63}$/;
const areaIdPattern = /^area_[A-Za-z0-9][A-Za-z0-9_-]{2,63}$/;

export function parseMap(raw, variableName) {
  if (!raw) return {};
  let map;
  try { map = JSON.parse(raw); } catch { throw new Error(`${variableName} must contain a JSON object`); }
  if (!map || Array.isArray(map) || typeof map !== "object") throw new Error(`${variableName} must contain a JSON object`);
  return map;
}

export function statusForMcp(status) {
  const mapping = { AVAILABLE: "AVAILABLE", RENTED: "IN_USE", MAINTENANCE_REQUIRED: "MAINTENANCE" };
  if (!mapping[status]) throw new ServiceError("READ_MODEL_UNAVAILABLE", `Backend status '${status}' has no settled MCP mapping`, true);
  return mapping[status];
}

export function validateAreaMap(areaMap) {
  if (!areaMap || Array.isArray(areaMap) || typeof areaMap !== "object") throw new Error("Area mappings must be an object");
  const zones = new Set();
  for (const [area, zone] of Object.entries(areaMap)) {
    if (area === OUTSIDE || !areaIdPattern.test(area) || typeof zone !== "string" || !/^zone_[A-Za-z0-9][A-Za-z0-9_-]{2,63}$/.test(zone)) throw new Error("Area mappings must map area_ identifiers to zone_ identifiers and reserve area_outside");
    if (zones.has(zone)) throw new Error("Area mappings must not map multiple areas to the same zone");
    zones.add(zone);
  }
}
export function areaZone(areaId, areaMap) {
  if (!Object.hasOwn(areaMap, areaId)) throw new ServiceError("UNKNOWN_AREA", "Area has no configured mapping to a backend zone");
  return areaMap[areaId];
}
export function createService({ snapshotProvider, areaMap = {}, store, clock = () => new Date(), demandSource }) {
  validateAreaMap(areaMap);
  areaMap = { ...areaMap };
  const cursors = new Map();

  async function loadState() {
    const snapshot = await snapshotProvider.snapshot();
    if (!snapshot || !Array.isArray(snapshot.vehicles) || !Number.isFinite(Date.parse(snapshot.asOf))) throw new ServiceError("READ_MODEL_UNAVAILABLE", "Projection snapshot is invalid", true);
    const { vehicles } = snapshot;
    if (vehicles.some((v) => !v || !vehicleIdPattern.test(v.id ?? "")) || new Set(vehicles.map((v) => v.id)).size !== vehicles.length) throw new ServiceError("READ_MODEL_UNAVAILABLE", "Projection vehicle IDs are invalid or duplicated", true);
    return snapshot;
  }

  function page(items, args, snapshotId, pinned) {
    const size = args.pageSize;
    if (pinned) {
      const offset = args.cursor ? Number(Buffer.from(args.cursor, "base64url").toString()) : 0;
      const hasMore = offset + size < items.length;
      return { values: items.slice(offset, offset + size), pagination: { hasMore, ...(hasMore ? { nextCursor: Buffer.from(String(offset + size)).toString("base64url") } : {}) } };
    }
    let offset = 0;
    if (args.cursor) {
      const state = cursors.get(args.cursor);
      if (!state || state.snapshotId !== snapshotId || state.expiresAt < clock().getTime()) throw new ServiceError("CURSOR_EXPIRED", "Pagination cursor expired or fleet data changed");
      offset = state.offset;
      cursors.delete(args.cursor);
    }
    const values = items.slice(offset, offset + size);
    const hasMore = offset + size < items.length;
    const result = { values, pagination: { hasMore } };
    if (hasMore) {
      for (const [token, state] of cursors) if (state.expiresAt < clock().getTime()) cursors.delete(token);
      const cursor = randomBytes(32).toString("base64url");
      cursors.set(cursor, { offset: offset + size, snapshotId, expiresAt: clock().getTime() + 15 * 60 * 1000 });
      result.pagination.nextCursor = cursor;
    }
    return result;
  }

  async function callTool(name, args, pinned) {
    const spec = toolSchemas.get(name);
    if (!spec) throw new ServiceError("INVALID_ARGUMENT", `Unknown MCP tool '${name}'`);
    const inputErrors = validate(args, spec.input);
    if (inputErrors.length) return { schemaVersion: "1.0", readModelAsOf: null, error: { code: "INVALID_ARGUMENT", message: inputErrors.slice(0, 3).join("; ").slice(0, 500), retryable: false } };
    try {
      const isDemand = name === "get_demand_by_area";
      if (isDemand && !demandSource) throw new ServiceError("READ_MODEL_UNAVAILABLE", "Demand source is not configured", true);
      const interval = isDemand ? demandInterval(args) : null;
      if (isDemand) for (const area of args.areaIds) if (area !== OUTSIDE) areaZone(area, areaMap);
      const { asOf, vehicles, contentRevision, demand } = pinned?.snapshot ?? await loadState();
      const ageMs = (pinned?.now ?? clock().getTime()) - Date.parse(asOf);
      const ageSeconds = Math.max(0, Math.floor(ageMs / 1000));
      if (ageMs > args.maxReadModelAgeSeconds * 1000) throw new ServiceError("STALE_READ_MODEL", "Kafka read model exceeds the requested maximum age", true);
      const identity = isDemand ? { demand: demand?.filter((item) => item.source === demandSource), demandSource } : { vehicles, contentRevision };
      const snapshotId = pinned ? null : createHash("sha256").update(JSON.stringify({ name, args: Object.fromEntries(Object.entries(args).filter(([key]) => key !== "cursor").sort(([a], [b]) => a.localeCompare(b))), areaMap, ...identity })).digest("hex");
      const freshness = { status: "FRESH", ageSeconds, maxAgeSeconds: args.maxReadModelAgeSeconds };
      const compareIds = (a, b) => pinned ? (a < b ? -1 : a > b ? 1 : 0) : a.localeCompare(b);
      let result;
      if (isDemand) {
        if (!Array.isArray(demand)) throw new ServiceError("READ_MODEL_UNAVAILABLE", "Demand projection has not caught up", true);
        const selected = demandByArea(demand, demandSource, args, areaMap, interval);
        const selectedPage = page(selected, args, snapshotId, pinned);
        result = { schemaVersion: "1.0", readModelAsOf: asOf, freshness, from: args.from, to: args.to, bucketMinutes: args.bucketMinutes, areas: selectedPage.values, pagination: selectedPage.pagination };
      } else if (name === "list_low_battery_vehicles") {
        const candidates = vehicles.filter((v) => v.batteryPercent <= args.thresholdPercent);
        const selected = candidates.map((v) => {
          const areas = Object.entries(areaMap).filter(([, zoneId]) => zoneId === v.zoneId).map(([areaId]) => areaId);
          if (!pinned && v.zoneId !== null && areas.length !== 1) throw new ServiceError("READ_MODEL_UNAVAILABLE", `Low-battery vehicle '${v.id}' has no unique configured area mapping`, true);
          if (!vehicleIdPattern.test(v.id ?? "")) throw new ServiceError("READ_MODEL_UNAVAILABLE", `Vehicle '${v.id}' has no configured public vehicle ID`, true);
          return { vehicleId: v.id, areaId: areas[0] ?? null, batteryPercent: v.batteryPercent, operationalStatus: statusForMcp(v.status), batteryMeasuredAt: v.lastBatteryAt };
        })
          .sort((a, b) => a.batteryPercent - b.batteryPercent || compareIds(a.vehicleId, b.vehicleId));
        const selectedPage = page(selected, args, snapshotId, pinned);
        result = { schemaVersion: "1.0", readModelAsOf: asOf, freshness, vehicles: selectedPage.values, pagination: selectedPage.pagination };
      } else {
        const zoneId = areaZone(args.areaId, areaMap);
        const selected = vehicles.filter((v) => v.zoneId === zoneId && v.status === "AVAILABLE" && (args.minimumBatteryPercent === undefined || v.batteryPercent >= args.minimumBatteryPercent))
          .sort((a, b) => compareIds(a.id, b.id));
        if (selected.some((v) => !vehicleIdPattern.test(v.id ?? ""))) throw new ServiceError("READ_MODEL_UNAVAILABLE", "An available vehicle is missing its configured public vehicle ID", true);
        const selectedPage = page(selected, args, snapshotId, pinned);
        result = { schemaVersion: "1.0", readModelAsOf: asOf, freshness, areaId: args.areaId, availableCount: selected.length,
          vehicles: selectedPage.values.map((v) => ({ vehicleId: v.id, batteryPercent: v.batteryPercent, batteryMeasuredAt: v.lastBatteryAt, location: { latitude: v.latitude, longitude: v.longitude }, locationMeasuredAt: v.lastLocationAt, availableSince: null })), pagination: selectedPage.pagination };
      }
      const outputErrors = validate(result, spec.output);
      if (outputErrors.length) throw new ServiceError("INTERNAL_ERROR", `Tool output failed its contract: ${outputErrors[0]}`);
      return result;
    } catch (error) {
      const code = error.code ?? "READ_MODEL_UNAVAILABLE";
      const message = error.message ?? "Kafka fleet projection is unavailable";
      const result = { schemaVersion: "1.0", readModelAsOf: null, error: { code, message: message.slice(0, 500), retryable: error.retryable ?? true } };
      if (!validate(result, spec.output).length) return result;
      return { schemaVersion: "1.0", readModelAsOf: null, error: { code: "INTERNAL_ERROR", message: "Tool failed contract validation", retryable: true } };
    }
  }

  return { callTool, listProposals: () => store.listProposals(), loadState, readiness: () => snapshotProvider.readiness() };
}
