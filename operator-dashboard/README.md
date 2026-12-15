# Operator dashboard

Person 3's React + TypeScript frontend, through Week 5. Backend mode is the
default. **Demo** is an explicit, disconnected source with fixed synthetic
vehicles; failed service requests never silently become demo data.

- Overview indicators report the full fleet, independently of table filters.
- Fleet supports server-side status and inclusive maximum-battery filters,
  read-only vehicle details, and unresolved maintenance records.
- Leaflet displays vehicle positions from the separate location service and
  service-zone circles. Status determines marker color. Markers support keyboard
  selection; the table provides another route to vehicle details.
- Fleet and location SSE notifications automatically refresh validated REST
  snapshots. Reconnection/resync also reloads snapshots because streams have no
  replay. Bursts coalesce over 250 ms. Source/filter changes cancel old requests;
  live events queue one follow-up behind an in-flight request instead of starving
  slow responses. Connection
  labels and failed-refresh notices distinguish live connections from stale data.
- Proposal review shows charging/redistribution actions, evidence, warnings,
  evidence age, validation, source hashes and correlation/run/snapshot IDs.
  An operator ID and explicit confirmation are required to approve or reject.
  Decisions remain advisory: approval never executes fleet operations.
- Select a proposal card to open its matching review panel. Cards use readable
  action summaries and a short reference; reviews resolve vehicle names where
  available. Enter an operator ID (for example `operator_lab` in the local demo)
  to enable Approve/Reject. The confirmation repeats the selected reference and
  included actions. One decision applies to the whole proposal, not individual
  actions; complete IDs and hashes remain under Trace and validation.
- A mock-planner request uses a retry-stable idempotency key and polls run status.
  Audit delivery is polled separately: HTTP 202 means the decision was saved but
  audit confirmation is pending. A lost decision response triggers readback,
  never an automatic repeated decision POST.
- Week 5: pending proposals appear first, with **Show all proposals** for history.
  The operator ID survives proposal/navigation changes in memory until reload;
  comments remain specific to each selected review. Planner request identity and
  progress survive navigation, and polling pauses in Demo mode.
- Explicit offline/reconnecting states, a manual reconnect button, heartbeat
  watchdog and online/tab-resume recovery make interrupted live data visible.
  Closed-stream callbacks are ignored. Map tile failures have a retry notice;
  overlapping markers offer individual vehicle choices without moving their
  coordinates. Filter edits are labelled until applied. Proposal controls and
  evidence have a verified 320px layout.

## Run locally

Prerequisites: Node.js 22.12+, npm, Git. Docker Desktop is needed only for real
services and integration tests. On Windows use `npm.cmd` to avoid PowerShell's
script-policy restriction.

```powershell
cd operator-dashboard
npm.cmd ci
npm.cmd run dev
```

Open the URL Vite prints, normally `http://127.0.0.1:5173`. Keep the terminal
running; stopping the server causes “connection refused.” Demo mode works without
backend services. OpenStreetMap background tiles require internet even in Demo;
positions, markers and the vehicle table do not depend on tile downloads.

Backend mode requires the newer Week 4 fleet, location and planner services.
The current integrated `main` contains Week 3 services, so its shared Compose
stack alone does **not** supply all Week 4 endpoints. No shared configuration
or backend source was changed for this frontend. See the pinned isolated test
below and the [Week 4 handoff](../docs/frontend/week-4.md).

Vite's development and production-preview proxies default to:

| Paths                                                         | Service             | Target setting        |
| ------------------------------------------------------------- | ------------------- | --------------------- |
| `/api/v1/locations` and its children                          | Location, port 8084 | `LOCATION_API_TARGET` |
| `/api/v1/proposals`, `/api/v1/planner` and children           | AI/MCP, port 8083   | `PLANNER_API_TARGET`  |
| Other `/api/v1` paths, including `/fleet/stream` and `/zones` | Fleet, port 8080    | `FLEET_API_TARGET`    |

Copy `.env.example` to `.env.local`, or set these server-side environment
variables before starting Vite. Restart Vite after changing targets. Docker's
Nginx resolves service names internally and disables buffering for SSE; Vite
settings do not affect that Docker proxy.

## Validate

```powershell
npm.cmd run format:check
npm.cmd run build
$env:PLAYWRIGHT_CHANNEL = 'msedge'
npm.cmd test
```

The build includes strict TypeScript checking. Browser tests use the production
build, so build first after source changes. Playwright owns preview port 4173;
keep it free. It uses installed Chromium by default; CI installs Chromium. Local
Edge can be selected as above. Mocked service tests abort external map tiles and
exercise SSE invalidations, filtering, source changes, decisions, expiry, pending
audit delivery, lost-response readback and planner retry behavior.

For a real-service Week 4 test:

```powershell
$env:PLAYWRIGHT_CHANNEL = 'msedge'
npm.cmd run test:week4-live
```

This exports exact Git commits into ignored `test-results/service-sources/`,
without checking out or changing colleagues' branches:

- Fleet/location: `69b618a962dfdb602a5ca169a80806ddde6bce2c`.
- AI/MCP and its compatible synthetic-demand telemetry producer:
  `ea44ed2a0104f91febb4b7c0da93d089e1143b1d`.

The objects must exist locally (`git fetch origin` if needed). The runner uses
frontend-owned Compose files, a unique project, fresh PostgreSQL/Kafka/MCP
volumes, and an ephemeral loopback dashboard port. Demand is explicitly
**SYNTHETIC**, planning is **MOCK**, and paid LLM calls are disabled. The staging
circle, area mapping and capacities are test fixtures, not production settings.
The test registers vehicles through REST, checks map/indicators updating without
Refresh, runs the actual Java telemetry producer, reviews a real planner result,
records approval and checks confirmed audit delivery without fleet mutation.
It also verifies the real Vite proxy routes. Logs, source pins, screenshots and
results remain in ignored `test-results/frontend-week4-*/`; the runner removes
only its own containers and volumes, including on failure.

`npm.cmd run test:live` retains the earlier isolated Week 3 regression test. It
uses the integrated backend and explicitly checks changes via manual Refresh.

For Week 5 use `npm.cmd run test:week5-live`. This reuses the pinned isolated
stack and additionally disconnects the browser, registers a vehicle through the
real API while the browser is offline, and verifies that map/list/indicators
recover automatically on reconnection. Evidence is under
`test-results/frontend-week5-*/`. External map tiles are deliberately blocked in
automated tests; tile availability itself is not certified.

## Boundaries

The REST vehicle/location lists are capped at 500, with no pagination contract.
The map shows loaded vehicles matching the current filters that also have a
location; its positioned/loaded counts make omissions visible. Full-fleet metrics
come from `/fleet/status`, never from these capped lists. Fleet status/battery
and position data are separate, eventually consistent resources. Location
measurement time appears in marker popups. Pan/zoom is preserved during updates;
**Fit vehicles** recentres explicitly.

Source names and area IDs come from the API; the frontend does not guess the
planner's area-to-zone mapping. Runtime checks reject missing/unsafe review data;
the planner remains responsible for complete schema and hard-rule validation.
Approving evidence at least 24 hours old is disabled locally; the server enforces
expiry authoritatively. Rejection remains possible. Operator IDs are decision
attribution, not authentication. There is no login, operational dispatch, paid AI
mode, persistent client session or claim of full accessibility/browser coverage.

Earlier deliverables: [Week 1](../docs/frontend/week-1.md),
[Week 2](../docs/frontend/week-2.md), [Week 3](../docs/frontend/week-3.md).
Week 5 scope, decisions and verification: [Week 5 handoff](../docs/frontend/week-5.md).
