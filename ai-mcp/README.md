# AI/MCP service — Week 5

Node 22.12+ service with KafkaJS, a JSON event projection, frozen v1 MCP tools
and a deterministic mock planner with optional LLM selection. Tools query only the projection. There is no
runtime dependency on the backend API or fleet database and no REST fallback.

**Shared activation is gated.** The real fleet outbox uses the
[fleet-week3-v1 adapter](../contracts/fleet/v1/README.md). Set
`MCP_BACKEND_EVENT_CONTRACT=fleet-week3-v1` in an isolated demo or after the
affected owners review the contract. The Compose smoke opts in automatically.

## Planner activation

Set `MCP_WEEK4_TOPICS=true` to provision `fleet.demand` and `fleet.proposal`. Set
`MCP_DEMAND_SOURCE=SYNTHETIC` or `REAL` to enable the planner and the audit
publisher. The projection retains both sources and queries only the configured
source. Supply `MCP_AREA_ZONE_MAP_JSON`, a dedicated mapped `MCP_STAGING_AREA`,
and `MCP_AREA_CAPACITY_JSON` with a nonnegative integer for every mapped area.
The example center and south capacities are 10 each. Use the staging geometry,
mapping and capacity agreed for the deployment.

For synthetic demand, run the `telemetry` profile with
`TELEMETRY_SYNTHETIC_DEMAND_ENABLED=true`. Its center and target zone settings
default to `zone_001` and `zone_002`. It starts immediately, publishes
completed and unserved observations in the target every minute, and adds completed center
demand plus outside-area demand at the hour boundary. The isolated smoke seeds
the prior hour through this same publisher so it can run at any time of day.

Owner handoffs, event contracts and shared activation status are tracked in
[Integration dependencies](../docs/ai-mcp/week-4-dependencies.md).

## Startup

From the repository root, copy `.env.example` to `.env` and run:

```powershell
docker compose up --build -d --wait
```

Compose initializes `fleet.vehicle`, `fleet.rental`, and `fleet.maintenance`
before MCP starts. MCP depends on Kafka readiness. Local demo topics use
`cleanup.policy=delete` and `retention.ms=-1` to retain the complete replay
history. Existing topics are not reconfigured by `--if-not-exists`; inspect their
retention before rebuild. Keep the backend running for its CRUD APIs, but MCP
queries do not require it.

For host development, from `ai-mcp`:

```powershell
npm.cmd ci
$env:MCP_KAFKA_BROKERS = 'localhost:29092'
$env:MCP_KAFKA_GROUP_ID = 'cebp-mcp-local-v1'
$env:MCP_BACKEND_EVENT_CONTRACT = 'fleet-week3-v1'
$env:MCP_STATE_DIR = './data'
$env:MCP_AREA_ZONE_MAP_JSON = '{"area_center":"zone_001","area_south":"zone_002"}'
npm.cmd start
```

Use a dedicated group and exactly one MCP writer per state directory. The
image entrypoint holds an operating-system lock for the life of the writer.
After a process crash the lock is released automatically. Native development
uses `writer.lock`. After an unclean native exit, verify all writers have
stopped before removing that lock. Do not share a consumer group between independent projections:
each projection needs all partitions, and partial assignments are rejected.

## Kafka read behavior

Each accepted event atomically stores the projection, ordering metadata, event
fingerprint and next topic/partition offset in `state.json`. The temporary file
is flushed before atomic replacement. Kafka commits happen afterward. On
restart every assignment seeks the durable next offsets, even if group commits
disagree. Failed storage never advances the in-memory or durable checkpoint.
Broker failures retry; storage/integrity failures require repair and restart.
Back up the JSON file with its proposal records. This local-file demo does not
provide distributed storage or a guarantee against every host power-loss mode.

Battery/location measurements order independently by measurement time,
publication time and event ID (including Java nanosecond timestamps). Backend
status and zone updates use per-vehicle state revisions, not topic arrival
order. GPS only changes coordinates; it cannot assign a zone. Updates before
registration persist but block complete fleet results. Duplicate identical IDs
are harmless; conflicting IDs or contradictory same-revision fields halt.

Invalid supported records fail readiness with topic/partition/offset details.
Unrelated named event types are skipped and checkpointed. There is no automatic
dead-letter skipping or inferred OFFLINE behavior. Legacy REST cache is never
used as event bootstrap; initializing/rebuilding preserves proposals.

`/health` is process liveness. `/ready` checks consumer initialization,
all-partition catch-up and integrity. Successful broker offset checks refresh
`readModelAsOf` even on idle topics. Query calls never renew it. Before first
catch-up tools return `READ_MODEL_UNAVAILABLE`. After disconnection the last
complete snapshot remains usable within the caller's `maxReadModelAgeSeconds`,
then tools return `STALE_READ_MODEL`. Readiness stays false until recovery.

Explicit `area_...` → `zone_...` mappings are required. Malformed/ambiguous maps
fail startup. Unknown query areas return `UNKNOWN_AREA`. A vehicle outside
all fleet zones has a null `areaId` in low-battery results. A non-null zone
without a configured mapping fails clearly. Status translation remains `RENTED` → `IN_USE` and
`MAINTENANCE_REQUIRED` → `MAINTENANCE`. Independent measurement timestamps are
preserved; `availableSince` remains null. No 500-vehicle backend cap applies.

Cursors are process-local, single-use, expire after 15 minutes and invalidate
when query-relevant content changes (including change-and-revert), the query
changes, or the process restarts. Idle broker checks and duplicate redelivery
do not invalidate them.

## Requests and Kafka exercise

The following requests read the Kafka projection. A fresh empty broker has an
empty fleet until complete registration history is available. Run the isolated
smoke below for examples driven by the fleet and telemetry services.

```powershell
$headers = @{ 'MCP-Protocol-Version' = '2026-07-28'; 'Content-Type' = 'application/json' }
$meta = @{ 'io.modelcontextprotocol/protocolVersion' = '2026-07-28'; 'io.modelcontextprotocol/clientCapabilities' = @{} }
$query = @{ schemaVersion = '1.0'; thresholdPercent = 25; pageSize = 50; maxReadModelAgeSeconds = 300 }
Invoke-RestMethod http://localhost:8083/mcp -Method Post -Headers $headers -Body (@{ jsonrpc = '2.0'; id = 'low-1'; method = 'tools/call'; params = @{ name = 'list_low_battery_vehicles'; arguments = $query }; _meta = $meta } | ConvertTo-Json -Depth 10)
$query = @{ schemaVersion = '1.0'; areaId = 'area_center'; minimumBatteryPercent = 20; pageSize = 50; maxReadModelAgeSeconds = 300 }
Invoke-RestMethod http://localhost:8083/mcp -Method Post -Headers $headers -Body (@{ jsonrpc = '2.0'; id = 'available-1'; method = 'tools/call'; params = @{ name = 'get_vehicle_availability_by_area'; arguments = $query }; _meta = $meta } | ConvertTo-Json -Depth 10)
$run = Invoke-RestMethod http://localhost:8083/api/v1/planner/runs -Method Post -Headers @{ 'Idempotency-Key' = [guid]::NewGuid().ToString() }
Invoke-RestMethod "http://localhost:8083/api/v1/planner/runs/$($run.runId)"
Invoke-RestMethod http://localhost:8083/api/v1/proposals
```

Demand results use half-open request-time buckets anchored at `from` over a
maximum seven-day window. Each requested area receives zero-filled buckets
after catch-up. Late completions and refusals update their original request
bucket. `area_outside` is queryable and contributes once to the staging forecast.

Poll the run URL until `COMPLETED` or `FAILED`. Reuse the key with the same mode
on retry. The planner uses all three tools from a single snapshot and the last
complete UTC hour before execution. It creates an advisory proposal when
eligible actions exist. Nightly runs use `MOCK` at 02:00 UTC. Once initialized,
the scheduler recovers at most the latest missed slot. Restart marks
interrupted runs failed and resumes queued work.

Proposal review requires `operatorId` and accepts an optional comment. The
first decision is permanent. New approvals expire after 24 hours measured from
the snapshot time. Decision requests return `200` after Kafka acknowledgment
or `202` when the decision is durable and delivery is pending. Poll proposal
detail and read `Proposal-Audit-Status` for delivery. Proposals preserve
`operationalStateChanged: false`. The REST routes are documented in
[Fleet API](../api/fleet-api.yaml).

Enable LLM selection only in an approved synthetic deployment using
`MCP_LLM_ENABLED=true` and `MCP_LLM_SYNTHETIC_EVIDENCE_APPROVED=true`. Set
`MCP_LLM_BASE_URL` to the HTTPS API base (including the provider's version path),
`MCP_LLM_MODEL`, and `MCP_LLM_API_KEY`. Choose `LLM` on a manual run. Scheduled
LLM also requires `MCP_NIGHTLY_MODE=LLM` and `MCP_NIGHTLY_LLM_ENABLED=true`.
The model receives aggregate synthetic forecasts and eligible action references.
The local planner keeps the exact hashed tool evidence. Selection cannot add
vehicles or change capacity, movement, or approval rules.

## Offline rebuild

Stop the writer and pause producers for a stable comparison. Back up `state.json`.
The command first acquires the writer lock and verifies all topic log starts
are zero, then clears only projection/cache/checkpoints/deduplication data and
replays retained events, including both demand sources when demand is enabled.
Runs, evidence, proposals and audit records are preserved. Group commits do not
control replay. Run with the same owner-approved contract and area config.

```powershell
docker compose stop ai-mcp-service
docker compose run --rm --no-deps ai-mcp-service npm run rebuild
docker compose up -d --no-deps --wait ai-mcp-service
```

Host alternative, after stopping `npm start`: `npm.cmd run rebuild` with the same
environment. Rebuild exits nonzero on missing/truncated history, contract or
integrity errors, missing registrations, broker failure or timeout. Proposals
remain intact on failure, although projection replay may be incomplete. Restore
the complete broker history and rerun; do not turn cached backend state into a
bootstrap. Never compact, delete or recreate demo topics before replay. A zero
log start is a necessary check, not proof that an operator has preserved every
historical event; complete producer coverage and retained history remain owner
acceptance obligations.

## Verification

```powershell
# ai-mcp directory
npm.cmd test
npm.cmd run check
# repository root: fresh project, no host port collisions, own-volume cleanup
node ai-mcp/evaluation/run.mjs
node scripts/compose-smoke.mjs
```

The evaluator writes `build/week5-evaluation.json`. The smoke writes evidence
under `build/week5-smoke-*`. It exercises the Java telemetry and synthetic
demand producers, planner eligibility before and after telemetry changes,
advisory review, Kafka audit delivery, process restart, and offline replay.
See the [Week 5 acceptance runbook](../docs/ai-mcp/week-5-acceptance.md).
The old `scripts/backend-smoke.mjs` is historical Week 2 coverage, not the active
acceptance path. See [plan](../docs/ai-mcp/week-3-implementation-plan.md) and
[Week 3 evidence](../docs/ai-mcp/week-3-verification.md).

## Week 5 real demand

From the repository root, install the dashboard dependencies and run the
combined checkout. Use Docker Compose 2.24.4 or newer for port overrides.
Chrome users can set `$env:PLAYWRIGHT_CHANNEL='chrome'` instead of installing
Playwright Chromium.

```powershell
npm.cmd ci --prefix operator-dashboard
npm.cmd --prefix operator-dashboard exec -- playwright install chromium
node scripts/compose-smoke.mjs --real
```

The runner uses a fresh project, a random loopback dashboard port and private
volumes. It records logs, SQL results, Kafka payloads and screenshots in
`build/week5-real-*` before removing that project's containers and volumes.
Run the SQL fixtures only through this isolated harness.

For a separate deployment, start location-service first. Check that the location
database has center and south, then insert the staging circle before the first
demand-enabled fleet startup. The harness does this automatically.

```sql
INSERT INTO zones (id, name, center_latitude, center_longitude, radius_meters)
VALUES ('zone_stage', 'Staging', 48.25, 16.42, 300);
```

Use these Compose settings at cutover. Enable topic creation before starting
the producers and restart the fleet service with the new flag.

```dotenv
FLEET_DEMAND_ENABLED=true
MCP_WEEK4_TOPICS=true
MCP_BACKEND_EVENT_CONTRACT=fleet-week3-v1
MCP_DEMAND_SOURCE=REAL
MCP_AREA_ZONE_MAP_JSON={"area_center":"zone_001","area_south":"zone_002","area_staging":"zone_stage"}
MCP_AREA_CAPACITY_JSON={"area_center":10,"area_south":10,"area_staging":4}
MCP_STAGING_AREA=area_staging
MCP_NIGHTLY_MODE=MOCK
MCP_NIGHTLY_LLM_ENABLED=false
MCP_LLM_ENABLED=false
TELEMETRY_SYNTHETIC_DEMAND_ENABLED=false
```

If demand looks empty, check `demand_cutover.zone_snapshot`, `backfill_done_at`,
`demand_observations`, the fleet outbox and MCP readiness in that order.
Changing location data after cutover cannot repair an already frozen snapshot.
Use a fresh isolated project for a corrected rehearsal. Wait for zones to load
before testing refusals because declined starts have no rental history to backfill.
A current-hour trip contributes to planning only after the next UTC boundary.

### Optional manual model trial

Use a separate project with synthetic fleet fixtures, its own broker and state,
the same area settings, `FLEET_DEMAND_ENABLED=false`, and the telemetry profile.
After approval of the provider, evidence and costs, configure the following
locally. Inject the API key from a local secret store and keep it out of Git and
evidence logs.

```dotenv
TELEMETRY_SYNTHETIC_DEMAND_ENABLED=true
MCP_DEMAND_SOURCE=SYNTHETIC
MCP_LLM_ENABLED=true
MCP_LLM_SYNTHETIC_EVIDENCE_APPROVED=true
MCP_LLM_BASE_URL=<provider HTTPS API base>
MCP_LLM_MODEL=<model identifier>
MCP_LLM_API_KEY=<local secret>
MCP_LLM_TIMEOUT_MS=10000
MCP_NIGHTLY_MODE=MOCK
MCP_NIGHTLY_LLM_ENABLED=false
```

The [trial override](compose.synthetic-trial.yaml) isolates storage and Kafka,
publishes the dashboard and MCP on random loopback ports and seeds the previous
UTC hour. The base Compose file reads the provider settings from the environment.
With no opt-in flags the trial uses MOCK. From the repository root in PowerShell,
use a new project for each trial and keep the same arguments for its lifetime.

```powershell
$trial = @('compose','-p',"week5-synthetic-$([guid]::NewGuid().ToString('N'))",
  '--env-file','.env.example','-f','compose.yaml','-f','ai-mcp/compose.synthetic-trial.yaml',
  '--profile','telemetry')
docker @trial up --build -d --wait
docker @trial port operator-dashboard 80
docker @trial port ai-mcp-service 8083
```

Register synthetic vehicles via the dashboard's fleet API proxy. Use the MCP
port for planner requests. Stop the trial with `docker @trial down` when finished.

```powershell
$proxy = docker @trial port operator-dashboard 80
foreach ($battery in 25,75,82,92) {
  $vehicle = @{label="Trial-$battery";type='E_BIKE';batteryPercent=$battery;
    latitude=48.2102;longitude=16.3598} | ConvertTo-Json
  Invoke-RestMethod -Method Post -Uri "http://$proxy/api/v1/vehicles" -ContentType application/json -Body $vehicle
}
```

Once a complete synthetic hour is available, POST `{"mode":"LLM"}` to
`/api/v1/planner/runs` with a fresh `Idempotency-Key`. The dashboard requests
MOCK. Check model ID, rationale, validation, advisory status and provider
timeout/error recovery before the Week 6 freeze. REAL deployments reject LLM
enablement. The external trial is optional and excluded from Week 5 checks.
