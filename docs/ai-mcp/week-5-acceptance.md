# Week 5 AI/MCP acceptance

## Configuration

Use Node 22 and Docker Compose v2. Run the isolated smoke from the repository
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
deployment. Use `REAL` after the backend producer and staging geometry have
passed the handoff checks.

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
after recovery. The smoke checks these conditions with the fleet backend
stopped during offline replay. [AI/MCP service runbook](../../ai-mcp/README.md#offline-rebuild)

## Verification record

The test candidate used base commit `c2106f642d4e25c49634546907861cf58a15238b`,
the local Week 4 candidate, and the telemetry changes from
`44f4f765562eb8ce1200e0f8da065d039c9e78b1`. The Week 4 and Week 5 changes were
tested together in the working tree.

| Demand source or surface | Result |
| --- | --- |
| Synthetic fixtures | All 11 scenarios passed with 10 byte-identical runs each and 13 expected rejections across stale-plan runs and invalid requests. All 41 AI/MCP tests and the contract check passed. A clean Node 22 container with networking disabled produced the same report as the host. Swapping two expected results in a scratch copy failed the tool-result accuracy gate and exited with status 1. |
| Synthetic producer and Compose | Passed real fleet and telemetry ingestion, out-of-order battery selection, duplicate replay, removal of a faulted candidate, process restart, broker recovery, and offline rebuild. Isolated smoke logs are under `build/week5-smoke-*`. |
| Proposal REST and Kafka | Approved and rejected proposals left fleet state unchanged. The rejection became confirmed after broker recovery. Kafka contained the creation and terminal events for both decisions, with matching proposal, run, and correlation IDs. |
| Real demand | Pending Person 1. Component tests cover request-time boundaries, source isolation, and observation deduplication. Verify the staging geometry, refusal and completion publication, seven-day backfill counts, and a live completion of a pre-cutover request with the actual producer. |
| Dashboard review | Pending Person 3. Verify explicit approval and rejection, expiry and evidence age, and the pending-to-confirmed transition through the dashboard. The synthetic smoke covers dashboard fleet reads and the MCP review API. |

No critical or high-severity defect was observed in the executed checks.
Full Week 5 acceptance stays open until both handoffs pass in the target
environment. [Week 4 dependency record](week-4-dependencies.md)
