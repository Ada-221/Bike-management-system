# Person 3 — Week 5 frontend

Week 4 was committed as `ce6fb83655f7baa423b6448258840008972942e9` and pushed
only to `origin/feature/frontend-week-4`. Week 5 builds on that commit
on `feature/frontend-week-5`, with a separate milestone commit.
The existing untracked lab presentation is left untouched.

## Requirement

The implementation plan assigns Person 3:
“Complete responsive layout, map markers, filters, loading/error states, SSE
reconnect behavior, and operator workflow polish.” Week 5 is stabilization of
the existing operator dashboard. Rider application work belongs to Person 4.

| Deliverable | Implementation |
| --- | --- |
| Responsive layout | Proposal evidence, hashes, actions and confirmation fit 320px; buttons wrap and remain usable; long IDs/errors wrap; existing table scrolling and vehicle dialog behavior remain |
| Map markers | Overlapping markers offer individual vehicle inspection at the current zoom without changing coordinates; keyboard selection and measurement time remain; failed background tiles show a retry notice while table/positions remain available |
| Filters | Existing status and battery filters continue to affect list/map, not global indicators; edited-but-unapplied values have an explicit notice |
| Loading/error states | Resource errors expose safe code/correlation references; refresh notices avoid repeated screen-reader announcements; known planner/decision errors have actionable descriptions; existing data remains visible with a stale warning after failure |
| SSE reconnect behavior | Explicit offline status, browser-online/tab-resume recovery, manual reconnect, heartbeat watchdog and ignored late callbacks from closed streams; opening/resync reloads REST snapshots |
| Slow-service resilience | Live events queue one follow-up behind an in-flight REST request instead of constantly cancelling slow requests; source/filter changes and explicit refresh still abort obsolete requests |
| Operator workflow | Pending-first proposal list with Show all, preserved operator identity until reload, proposal-specific comments, focus on loaded review details, and retained final decision/audit details |
| Planner workflow | Request key/run/busy state survives navigation, duplicate clicks are guarded, retries reuse the key, completed retries allow a fresh run, polling pauses in Demo and resumes the same run in Backend mode |

## User decisions

- Keep Leaflet/OpenStreetMap and existing geographic data; do not move the demo
  to Timișoara. No zone/vehicle/planner geography was changed.
- Remember the entered operator ID for this open page and clear it on reload.
  This uses React memory, not browser storage or authentication.
- Show pending proposals first and provide a Show all proposals option.
- Preserve the earlier approved synthetic isolated service configuration. No
  shared Compose file, service implementation, contract or colleague branch changes.

## Verification

Tests cover the earlier frontend behavior plus operator identity across
navigation/reload, isolated comments, narrow proposal review, marker overlap,
tile failures, manual/silent reconnect, stale callbacks, planner retry identity,
Demo polling pause, pending/history selection and location-service outage recovery.

The real-service test uses the same pinned fleet/location and AI/MCP/telemetry
sources as Week 4, with PostgreSQL and Kafka in fresh frontend-owned volumes.
It checks real registration/telemetry SSE, mock-planner review, confirmed approval
audit with no vehicle mutation, then browser offline/online recovery of changes
committed while disconnected. Nginx and Vite proxy routes are also checked.

An initial offline test exposed the Live badge remaining visible after the
browser lost connectivity; explicit offline event handling fixes that case.
A clock-controlled navigation test exposed a Leaflet zoom-transition callback
after map removal; map zoom transitions are disabled to prevent this lifecycle
error. Pan, zoom controls and Fit vehicles remain available.

Verification on 7 December 2026:

- Strict TypeScript check and Vite production build passed.
- Prettier formatting and Git whitespace checks passed.
- All **53** client/browser tests passed in Microsoft Edge. These include the
  earlier regression suite and nine new Week 5 scenarios. The slow-request
  regression now checks serial requests and the queued follow-up behavior.
- The real-service workflow passed with live Kafka telemetry, planner review,
  confirmed approval audit, unchanged vehicle state after approval, and automatic
  recovery of a fifth vehicle registered while the browser was offline.
- Actual Nginx routing/SSE and Vite fleet/location/zone/planner proxies passed.
- Narrow-screen screenshots were inspected; automated tests intentionally block
  external map tiles and verify the resulting fallback notice.

Real-service evidence: ignored
`operator-dashboard/test-results/frontend-week5-1796633595544-27892/`, with
`result.txt` (PASS), source pins, service logs and screenshots nested under
`browser/`, including `recovered-after-offline.png`. The test's containers and
volumes were removed after completion. The map lifecycle correction was then
verified by the affected tests and the final full 53-test suite.

These frontend checks do not certify every team-owned acceptance scenario,
production authorization, real demand, cloud deployment, all browsers or complete
accessibility compliance. Unmerged service activation/configuration decisions
remain with their owners. No external LLM is required or enabled here.

## Run

From `operator-dashboard/`:

```powershell
npm.cmd run dev
```

Open the printed local URL and keep the terminal running. Demo mode is available
without the backend; map background tiles need internet. Full Backend mode still
needs the newer fleet/location/planner services, not just integrated main's
Week 3 shared stack. See the [dashboard README](../../operator-dashboard/README.md).

```powershell
npm.cmd run format:check
npm.cmd run build
$env:PLAYWRIGHT_CHANNEL = 'msedge'
npm.cmd test
npm.cmd run test:week5-live
```
