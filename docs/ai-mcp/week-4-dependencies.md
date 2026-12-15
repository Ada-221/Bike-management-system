# Integration dependencies through Week 5

| Owner | Handoff and contract | Verification | Status |
| --- | --- | --- | --- |
| Person 1 | Supply a dedicated staging zone ID and geometry, plus its planner mapping and capacity with Person 5. Publish real completed rentals and start refusals caused by unavailable vehicles or low battery using the original UTC request time and pickup zone, falling back to `area_outside`. Backfill eligible completions requested during the seven days before cutover using frozen cutover geometry. Use the same identities across retries, backfill and live publication, including post-cutover completions. | Compare source counts and identities across backfill and live ingestion. Exercise the staging mapping and a trip spanning cutover. | Verified locally with 61a2534. Center and south each have capacity 10. Staging uses zone_stage at 48.25, 16.42 with a 300 m radius and capacity 4. Shared activation remains open. |
| Person 2 | Publish repeatable synthetic completed and unserved observations every minute from startup on `fleet.demand`. Provide a pattern with a source surplus and a target deficit after a full UTC hour. | Exercise the synthetic producer in Compose and review routing, retention, replay and diagnostics with Person 5. | Verified synthetic seeding, route movement, metrics and recovery locally with 7166c1d. |
| Person 3 | Proxy planner and proposal endpoints to port 8083. Poll run progress and audit delivery, require explicit confirmation, and display evidence age, approval expiry and pending audit. | Verify the proxy and operator flow against the service, including a pending decision that becomes confirmed. | Verified locally with 829eac9. Chrome showed approval, pending rejection and confirmation after Kafka restart. Both fleet comparisons matched. |
| Affected owners | Approve the fleet adapter and the `fleet.demand` and `fleet.proposal` contracts. Retain replay history on projection topics. Keep shared activation opt-in. | Review contracts and verify retention and recovery in the target deployment before activation. | Pending shared approval. |

## Kafka contracts for review

- `fleet.demand` uses the backend pickup zone ID as its key, with `area_outside`
  for unmatched pickups. `fleet-management-service` owns `REAL` and
  `telemetry-ingestion-service` owns `SYNTHETIC`. Version 1.0 publishes one
  terminal outcome per source and observation ID. Keep an event ID on exact
  retries and the same observation ID across live and backfill publication.
  Keep the original request timestamp and pickup zone. A different event ID for
  the same source and observation is accepted only when those fields and the
  terminal outcome agree. Request time must be at or before publication time.
  Retain records from offset zero for offline replay.
  [DemandRecorded schema](../../contracts/ai-mcp/v1/schemas/demand-recorded.schema.json)
- `fleet.proposal` uses the proposal ID as its key. The service publishes lifecycle
  events with stable event IDs and creation before a terminal decision. The
  outbox gives at-least-once delivery, so downstream consumers deduplicate by
  event ID. Historical records backfilled from persisted proposals set
  `reconstructed: true`. Preserve the topic for audit use.
  [Proposal lifecycle schema](../../contracts/ai-mcp/v1/schemas/proposal-lifecycle.schema.json)
