import { ServiceError } from "./errors.js";

export const OUTSIDE = "area_outside";
export const HOUR_MS = 60 * 60 * 1000;

// Date stores milliseconds. Keep any finer fraction for the half-open bounds.
function instant(value) {
  const ms = Date.parse(value);
  if (!Number.isFinite(ms) || new Date(ms).toISOString().slice(0, 19) !== value.slice(0, 19)) {
    throw new ServiceError("INVALID_ARGUMENT", "Demand bounds must be valid UTC timestamps");
  }
  const finer = (value.split(".")[1]?.slice(3, -1) ?? "").replace(/0+$/, "");
  return { ms, finer };
}
const compare = (a, b) => a.ms - b.ms || (a.finer > b.finer ? 1 : a.finer < b.finer ? -1 : 0);
const iso = ({ ms, finer }) => new Date(ms).toISOString().replace(/Z$/, finer + "Z");

export function demandInterval({ from, to }) {
  const start = instant(from), end = instant(to);
  if (compare(start, end) >= 0 || compare(end, { ...start, ms: start.ms + 7 * 24 * HOUR_MS }) > 0) {
    throw new ServiceError("INVALID_ARGUMENT", "Demand window must be positive and at most seven days");
  }
  return { start, end };
}

export function demandByArea(observations, source, args, areaMap, { start, end }) {
  const step = args.bucketMinutes * 60_000;
  const byZone = new Map();
  const areas = [...args.areaIds].sort().map((areaId) => {
    const buckets = [];
    for (let time = start; compare(time, end) < 0; ) {
      const next = { ...time, ms: time.ms + step };
      buckets.push({ start: iso(time), end: iso(compare(next, end) < 0 ? next : end), requestedTrips: 0, completedTrips: 0, unservedTrips: 0 });
      time = next;
    }
    const area = { areaId, totalRequestedTrips: 0, buckets };
    byZone.set(areaId === OUTSIDE ? OUTSIDE : areaMap[areaId], area);
    return area;
  });
  for (const observation of observations) {
    if (observation.source !== source) continue;
    const area = byZone.get(observation.pickupZoneId);
    if (!area) continue;
    const time = instant(observation.requestedAt);
    if (compare(time, start) < 0 || compare(time, end) >= 0) continue;
    const delta = time.ms - start.ms;
    const index = Math.floor(delta / step) - Number(delta % step === 0 && time.finer < start.finer);
    const bucket = area.buckets[index];
    area.totalRequestedTrips++;
    bucket.requestedTrips++;
    bucket[observation.outcome === "COMPLETED" ? "completedTrips" : "unservedTrips"]++;
  }
  return areas;
}
