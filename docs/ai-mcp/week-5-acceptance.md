# Week 5 AI/MCP acceptance

## Configuration

Use Node 22.12+ and Docker Compose 2.24.4+. Run the isolated smoke from the repository
root with `node scripts/compose-smoke.mjs`. It reads `.env.example`, assigns a
fresh Compose project and volumes, seeds a dedicated staging zone, and removes
its containers and volumes on exit. It enables `MCP_WEEK4_TOPICS=true`,
`MCP_BACKEND_EVENT_CONTRACT=fleet-week3-v1`, and `MCP_DEMAND_SOURCE=SYNTHETIC`.
The Java publisher seeds the prior UTC hour for the smoke.

For shared staging, use the approved `MCP_AREA_ZONE_MAP_JSON` and
`MCP_AREA_CAPACITY_JSON`, including the dedicated area named by
`MCP_STAGING_AREA`. Set `MCP_KAFKA_BROKERS` and a dedicated
`MCP_KAFKA_GROUP_ID`. Retain the full history of the projection topics,
`fleet.demand`, and `fleet.proposal`. Select a single demand source per
deployment. Confirm staging geometry before enabling `REAL` in a shared environment.

## Deterministic evaluation

Run `node ai-mcp/evaluation/run.mjs build/week5-evaluation.json` at the repository
root. This command uses the Week 4 mock planner, a fixed UTC clock, and the
versioned fixture corpus. It runs without external dependencies or LLM
credentials. It compares canonical tool results and proposals byte for byte
across ten runs per scenario, including generated IDs and timestamps. The
report records fixture and planner identity, seed, evidence and proposal hashes,
gate counts, and the quality metrics with raw denominators. A zero denominator
is reported as `not_applicable` for the scenario. The job exits nonzero when a
required corpus gate fails. GitHub Actions uploads `week5-mock-evaluation`.

The fixture arrays list areas in the order center, south, staging, then outside
for demand. Fleet rows use a zero-based mapped area index or null for an
unmapped vehicle. The projected deficit uses a 60-minute horizon and assumes
charging completes in 60 minutes. Those timings are fixture assumptions for
scoring. The production proposals are advisory.

## Recovery and audit

During a broker outage, check `/ready` and the projection diagnostics. Older
snapshots can exceed the caller's freshness limit while the connection is
down. Read `Proposal-Audit-Status` on proposal detail until delivery is
`CONFIRMED`. To trace delivery, match the Kafka key and proposal ID on
`fleet.proposal` and compare run ID, correlation ID, operator, and decision
time. Lifecycle consumers deduplicate by event ID.

Restart the service against its existing state volume. If replay is required,
stop the writer, back up its state, and follow the offline rebuild procedure.
Verify readiness, demand and fleet results, proposal details, and audit status
after recovery. The synthetic smoke stops the fleet backend during offline replay.
The REAL smoke stops route publication and the MCP writer before rebuilding. [AI/MCP service runbook](../../ai-mcp/README.md#offline-rebuild)

## Verification record, 15 December 2026

Local `integration/week-5` starts at `integration/week-4` (`9192a5a`).
It includes backend `61a2534`, telemetry `7166c1d`, dashboard `829eac9`
and the existing rider and AI/MCP implementations. The combined merge is
`7a12c5c`. The acceptance harness is `0c370cd`. No shared deployment or
external model was used.

| Check | Local result | Evidence under `build/` |
| --- | --- | --- |
| AI/MCP | 43/43 passed, including published examples and four invalid fixtures. Syntax checks passed. | `mcp-tests.log`, `contracts.log` |
| Synthetic evaluation | 11 scenarios, 10 repetitions each, 110/110 reproducible. All gates passed. | `week5-evaluation.json` and [metrics](evaluation-criteria.md#week-5-measurements) |
| Java verification | Fleet 87 unit and 96 integration, location 21 unit and 28 integration, telemetry 29 tests. No failures or skips. | `fleet-management-service-docker.log`, `location-service-docker.log`, `telemetry-ingestion-service-verify.log` |
| Dashboard | Production build and 54/54 browser tests passed with Chrome. The combined live test also passed. | `dashboard-build.log`, `dashboard-tests.log`, live browser folder below |
| Synthetic Docker | Passed fault, return, replay, restart, broker recovery, audit and offline rebuild. | `week5-smoke-1797354805309-22792/` |
| REAL Docker | Passed cutover, demand reconciliation, browser decisions, route metrics, offline replay and fleet dead-letter delivery. | `week5-real-1797354802961-16028/` |

Run `node scripts/compose-smoke.mjs --real` or the dashboard's
`npm run test:week5-live` after the [browser setup](../../ai-mcp/README.md#week-5-real-demand).
The REAL project's `workflow.log` records the SQL checks, simulator, Kafka
events and MCP totals. See `browser/` for the map, both evidence panels,
approval, offline recovery, pending delivery and confirmed rejection. Numbered
logs cover Compose startup, rebuild, replay, dead-letter consumption and teardown.

### Observations and decisions

The location database contained the agreed 300 m circle at 48.25, 16.42
before fleet froze the zone snapshot. Center and south each had capacity 10,
staging 4. Four previous-hour south trips and one six-day trip qualified for
backfill. An eight-day trip did not. A trip spanning cutover and a live trip
brought the total to seven completions. Two refused starts brought demand to
nine observations, four in center and five in south. Retries and a second
backfill preserved identities. The tenth Kafka delivery repeated the first
record. MCP retained nine observations through offline replay.

The dashboard showed four prior-hour south requests and a redistribution
action. Both mock proposals had matching trace identifiers. Approval and
rejection left the fleet unchanged. The rejection remained pending during
the Kafka outage and became confirmed after restart. Each proposal had one
creation and one terminal event after deduplication by event ID. The fleet
consumer caught up after downtime, retained 73% after late readings and
processed route updates. The route success counter reached two.

In the recorded REAL run, `proposal_c7931f0f3efe65ca39ea0e13` was approved
and `proposal_e753826767ff4bb59998699b` was rejected. Search those IDs in
`workflow.log` to match the browser screenshots with the Kafka lifecycle.
See `build/week5-defect-resolutions.md` for the local investigation notes.

### Resolutions and limits

- Docker 29 rejected the default Testcontainers client. The CI setting
  `JAVA_TOOL_OPTIONS=-Dapi.version=1.44` fixed local verification.
- The first live fixture used keys shorter than eight characters. The API
  correctly rejected them. The updated fixture uses a Week 5 prefix.
- Normal registration marks depleted vehicles unavailable. To exercise
  `BATTERY_TOO_LOW`, the test temporarily lowers the battery of an available
  fixture in the isolated database and restores it after the API calls.
- The malformed record check covers fleet's dead-letter topic after replay.
  MCP intentionally fails closed on invalid supported events. Location has
  no approved dead-letter policy. Automatic repair of corrupt shared history,
  production retention and shared activation remain unverified.
- No unresolved critical or high-severity defect was observed in the executed
  scenarios. The separate synthetic trial override passed Compose configuration validation.
  External model selection was tested with stubs only. A paid trial
  requires separate approval. See [integration dependencies](week-4-dependencies.md).
