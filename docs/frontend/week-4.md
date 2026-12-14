# Person 3 — Week 4 frontend

Local branch: `feature/frontend-week-4`, based on integrated `main` at `c2106f6`.
Changes are confined to
`operator-dashboard/` and `docs/frontend/`; shared contracts, service code,
shared Compose files and colleagues' branches are unchanged.

## Repository review — 7 December 2026

Reviewed all 12 remote branch heads, recent commits, pull requests, service code,
contracts, implementation plan and CI results. Week 4's Person 3 requirements
remain: implement SSE, update map/fleet indicators in real time, and implement
the proposal review interface. There is no separate rider-app assignment for
Person 3 in this milestone.

| Addition | Branch / revision | Frontend consequence |
| --- | --- | --- |
| Weeks 2–3 integration, including dashboard filters/details and telemetry | `main`, `integration/week-3` at `c2106f6` | Stable base for this frontend branch |
| Week 4 fleet SSE, committed-change notifications, dedicated location service, location SSE, zones and nearby support; API/idempotency hardening | `feature/fleet-domain-model` at `69b618a` | Separate fleet and location streams/proxies; reconnect must resnapshot |
| Continuous low-battery/fault/retry/replay telemetry scenarios and reliability work | `feature/event-telemetry` at `44f4f76` | Real producer for live-update testing; PR #5 remains open |
| Demand-backed mock planning, persistent runs/proposals, operator decisions, expiry, Kafka audit delivery and additional acceptance tests | `feature/ai-mcp-contracts` at `ea44ed2` | Implement review against actual planner API; distinguish saved decisions from audit confirmation |
| Rider discovery, faults and error handling | `rider-mobile-app` at `93c32fd` | Separate Android work; that branch predates current integration |

Other branch heads retain earlier Week 1–3 work. Apparent deletions when comparing
an older branch to `main` are not new removals. The implementation plan itself
has not changed on the newer feature branches.

CI at review: integrated main and latest telemetry runs passed. Latest fleet
Java, location, web and Compose jobs passed; Android instrumentation failed.
AI/MCP's own check passed; its combined Compose test failed during an AI service
restart with exit 137 after earlier rental/fault/return checks passed. The log
alone does not establish the cause. The frontend integration test independently
checks the selected service combination; it does not certify every team scenario.

Relevant GitHub branches:
[fleet/location](https://github.com/Ada-221/Bike-management-system/tree/feature/fleet-domain-model),
[AI/MCP](https://github.com/Ada-221/Bike-management-system/tree/feature/ai-mcp-contracts),
[telemetry](https://github.com/Ada-221/Bike-management-system/tree/feature/event-telemetry),
[open telemetry PR](https://github.com/Ada-221/Bike-management-system/pull/5).

## Requirements and implementation

| Week 4 requirement | Implemented behavior |
| --- | --- |
| Implement SSE | Native EventSource clients for `/fleet/stream` and `/locations/stream`; status labels, heartbeat watchdog, browser reconnection and cleanup on source changes/unmount |
| Live map and indicators | Events invalidate validated REST snapshots; 250 ms burst coalescing; resnapshot after open/resync; filtered list/map membership and open vehicle details refresh automatically; global indicators remain unfiltered |
| Geographic display | Leaflet + OpenStreetMap tiles, approved by the user; colored keyboard-selectable vehicle markers, measurement times, zone circles, Fit vehicles and table alternative |
| Proposal review | Charging/redistribution actions, priorities, rationale, warnings, source evidence/age, planner metadata, run/snapshot/correlation IDs and SHA-256 traces |
| Human decision and audit | Enter assigned operator ID, optionally comment, choose approve/reject, explicitly confirm; immutable server outcome; 24-hour approval expiry; saved/pending audit and confirmed audit states; ambiguous responses read back rather than automatically repeating POST |
| Planner demonstration | Explicit deterministic mock run, retry-stable idempotency key, progress polling, failed/completed/zero-action results; no paid AI calls |

React, TypeScript, Vite, native Fetch/EventSource, Leaflet, CSS and Playwright are
used. Nginx/Vite proxy routing belongs to the dashboard. No framework change,
backend mutation feature or maintenance-editing feature was added.

## Compatibility and local testing

The user approved Leaflet/OpenStreetMap and an isolated combined stack using the
newest fleet/location and AI/MCP service versions with synthetic demand. These
service branches remain unmerged; the integrated main stack is not sufficient
for all new endpoints. `scripts/week4-smoke.mjs` exports exact source revisions
under ignored test output and runs frontend-owned Compose overlays.

Fleet/location pin: `69b618a962dfdb602a5ca169a80806ddde6bce2c`.
AI/MCP and compatible telemetry pin: `ea44ed2a0104f91febb4b7c0da93d089e1143b1d`.
The latter includes the separate telemetry work plus the synthetic-demand
publisher needed by this planner setup. Synthetic mappings/capacities/staging
geometry are confined to the test stack; they are not proposed shared defaults.

Follow the [dashboard README](../../operator-dashboard/README.md) for running
Vite, test commands, proxy targets, source limits and evidence locations.

## Verification — 7 December 2026

- Strict TypeScript check and Vite production build passed.
- Prettier formatting check passed.
- 44 client/browser tests passed in Microsoft Edge, including the 37 earlier
  checks and seven Week 4 cases. Coverage includes event-driven map/indicator
  changes, filter membership, reconnect/resync, stream cleanup, superseded REST
  responses, review evidence, confirmation/cancel, expiry, unsafe responses,
  saved/pending audit delivery, lost-response readback and planner idempotency.
- The real-service browser scenario passed against PostgreSQL, Kafka, the latest
  fleet/location services, actual Java telemetry and AI/MCP. Vehicle registration
  and telemetry updated the dashboard without Refresh. A real mock-planner
  proposal was approved through the UI, audit delivery was confirmed, and the
  vehicle REST state remained identical before and after approval.
- Fleet, location, zone and planner requests also passed through the actual Vite
  development proxy. Nginx routing/SSE was exercised by the Docker browser test.
- Screenshots were inspected. External map tiles are deliberately blocked in
  automated tests; tile availability is not part of this test result.

Final real-service evidence is under
`operator-dashboard/test-results/frontend-week4-1796632154758-10284/`, including
`source-pins.json`, `result.txt`, `compose.log`, `live-map.png` and
`approved-proposal.png` (screenshots are nested under `browser/`). Evidence is
ignored by Git. The runner removed its own containers and volumes after testing.

The newer service branches still need the team's integration/activation decisions
for a shared deployment. Synthetic demand, fixture capacities and staging geometry
used here do not resolve those production configuration questions. No shared
configuration, branch, contract or colleague-owned document was modified.
