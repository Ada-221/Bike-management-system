# Week 5 backend (fleet-management-service, Person 1)

Status: written, NOT yet verified under Maven. The student must run `mvn -B -f fleet-management-service/pom.xml verify`
(Docker needed for the `*IT` classes) and report the result before any of this is treated as done.

## 1. Validation (batch 1)

- Path IDs and filters are checked at the edge in both services (fleet: all ID routes and filters; location: GET /locations/{vehicleId}). A malformed ID gives `400 VALIDATION_ERROR` naming the field
  (`vehicleId`, `zoneId`, `riderId`, `id`). A well-formed ID that matches nothing still gives `200 []` or `404`.
- Patterns (`common/Ids.java`): vehicle `^veh_[A-Za-z0-9_-]+$`, zone `^zone_...$`, rental `^rnt_...$`,
  maintenance `^mnt_...$`, rider `^rider-[A-Za-z0-9_-]{1,60}$` (the approved rule; the spec now carries it too).
- A blank filter (`zoneId=` or spaces) means no filter, as before.
- Telemetry and location event IDs follow the spec: `^veh_[A-Za-z0-9_-]+$` and `^evt_[A-Za-z0-9_-]+$`.
- Future timestamps: a telemetry reading with `measuredAt` or `publishedAt` more than 5 minutes ahead of the clock is
  logged and skipped. It is not thrown (a throw would block the partition) and not recorded (a corrected re-send still applies).
  Applied in the fleet service (all telemetry) and in location-service (`VehicleLocationUpdated` only).

## 2. Dead-letter queue (batch 2)

- On by default (`fleet.kafka.dead-letter-enabled`, env `FLEET_KAFKA_DEAD_LETTER_ENABLED`, compose `:-true`).
- Only invalid records (`IllegalArgumentException` from validation, including conflicting duplicates) go to
  `fleet.vehicle.DLT`. Unknown-vehicle readings and transient failures are still retried every 5 s, without limit.
- Requires the `fleet.vehicle.DLT` topic. Compose creates it; a deployment without Compose must create it first,
  because a failed dead-letter publish blocks the partition again.

## 3. Demand publishing (batch 3, flag `fleet.demand.enabled`, env `FLEET_DEMAND_ENABLED`, default off)

Contract: `contracts/ai-mcp/v1/schemas/demand-recorded.schema.json` on the ai-mcp branch (`feature/ai-mcp-contracts`).
Topic `fleet.demand`, key = pickup zone ID (or `area_outside`), one partition, retention forever.
Envelope exactly seven fields; payload exactly five; `source` is `REAL`; `requestedAt` is never after `publishedAt`.

- `COMPLETED`: when a rental is returned. Time = the start request's time, zone = the zone of the start coordinates.
- `UNSERVED`: a start refused with `VEHICLE_NOT_AVAILABLE` or `BATTERY_TOO_LOW`, recorded after the rental rollback.
  The client's response is unchanged.
- One outcome per `Idempotency-Key` (primary key in `demand_observations`). The first outcome wins.
- Observation ID = `obs_` + first 32 hex characters of SHA-256 of the key. The same for retries and backfill.
- Events go through the outbox (`fleet_outbox`). The outbox delivers strictly in order, so the topic is declared
  by the fleet service when the feature is on (`NewTopic`, 1 partition, `retention.ms=-1`).

## 4. Cutover and backfill (batch 4)

- The first start with the flag on fixes `cutover_at` in `demand_cutover` (never overwritten).
- The zone geometry is frozen into the same row the first time zones load. Retries every 30 s until then.
  Live and backfilled observations both use the frozen zones.
- Backfill window: completed rentals requested in the 7 days before cutover, and after it. Older rentals are not published.
- The backfill runs every 60 s, in batches of 200, and only marks itself done after a complete pass with zones loaded.
- Migration numbering: `V7__demand_observations.sql`, `V8__demand_cutover.sql`. (V7 was already in batch 3, so the
  cutover table went into V8 rather than editing a migration that may have run.)

## 5. Known limitations (state them in the report, do not hide them)

- location-service has no dead-letter topic; a malformed event still blocks its partition (retries forever).
  Dead-letter policy there is not approved.
- location-service validates its one ID-bearing route, GET /locations/{vehicleId}, with the same vehicle pattern (400 naming the field).
  It has no ID filters. Its other routes take numbers or nothing, so there is nothing else to validate.
- Demand zones are frozen at the first successful load. A zone change made later does not reach demand. Confirm this is wanted.
- A refusal that happens before zones are frozen is logged and not published (no backfill for refusals; there is no history).
- A rental return fails if its COMPLETED observation cannot be written. This is a deliberate choice: the rider is not
  charged without the outcome being recorded. Confirm it.
- The outbox is one ordered queue: a missing `fleet.demand` topic would block every fleet event. The topic is declared
  when the feature is on, but it must exist before the flag is turned on in a deployment without Compose.
- The ai-mcp consumer has not yet been run against the fleet's `fleet.demand` output. Its checks are on the
  branch; the fleet's JSON is covered by `DemandEventTest`, which has not been run.
- Operator key (off by default): one shared key, no operator identity, no rider ownership check, plain HTTP locally.
  `UNAUTHORIZED` and `FLEET_OPERATOR_API_KEY` are not yet in the spec or in compose.
- Verification status: no Maven or Docker result has been reported for batches 1–6. Batch 0's CI `android`
  failure has no test log yet.

## 6. Merging teammate branches (trial, batch 7)

Trial-merged in a scratch copy at the commit of batches 0–6. The four branches (`feature/frontend-week-5`,
`rider-mobile-app`, `feature/event-telemetry`, `feature/ai-mcp-contracts`) merge without content conflicts
when line endings are ignored. None of them changes fleet-management-service or location-service.

The real merge will NOT be clean without action: the P5 branch and the other branches store files with LF
line endings, while this repository uses CRLF in most files. Normalize line endings in one step before merging
(for example `git add --renormalize` on a clean tree, or a `.gitattributes` agreed by the team), then merge.
Merged `compose.yaml` still has the fleet dead-letter and demand variables, and the topic loop creates
`fleet.demand` and `fleet.proposal` when `MCP_WEEK4_TOPICS` is set. `api/fleet-api.yaml` merges with the rider rule.
The spec does not yet list `UNAUTHORIZED`.

## 7. Staging values for Person 5 (documentation only)

These values are for the staging zone used in the ai-mcp / planner tests. They are NOT added to the normal demo seed.

- Zone: `zone_stage`, centre 48.25, 16.42, radius 300 m.
- Area map: `{"area_center":"zone_001","area_south":"zone_002","area_staging":"zone_stage"}`.
- Capacities: `zone_001` 10, `zone_002` 10, `zone_stage` 4.
- `compose-smoke.mjs` seeds `zone_stage` for its test; keep that as it is.

Person 5 and Person 2 must be told once: the demand topic is on when the flag is on, and the staging zone is
documented here, not seeded.
