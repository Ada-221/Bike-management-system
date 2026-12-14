# Fleet Service: Events Published and Consumed

The [v1 event contract](../../contracts/fleet/v1/README.md) is the source of truth for event
shapes. Every fleet event uses the same envelope (`schemaVersion`, `vehicleId`, `correlationId`,
`producer`, `eventId`, `eventType`, `publishedAt`, `stateRevision`, nested `payload`). The full
JSON Schema is [fleet-event.schema.json](../../contracts/fleet/v1/fleet-event.schema.json) and
real examples of `VehicleRegistered`, `RentalStarted`, `VehicleMaintenanceChanged` and
`RentalEnded` are in
[rental-fault-return.example.json](../../contracts/fleet/v1/rental-fault-return.example.json).
The Week 1 flat examples that used to be in this file were removed because they no longer match
the envelope.

## 1. Events Published

| Topic | Event | Producer |
|---|---|---|
| `fleet.vehicle` | `VehicleRegistered`, `VehicleStateUpdated` | fleet-management-service |
| `fleet.rental` | `RentalStarted`, `RentalEnded` | fleet-management-service |
| `fleet.maintenance` | `VehicleMaintenanceChanged` | fleet-management-service |

## 2. Events Consumed

Telemetry shapes (`VehicleBatteryUpdated`, `VehicleLocationUpdated`, `VehicleFaultReported`) are
owned by telemetry-ingestion; see the [fault schema](../../fault.schema.json) and the
[telemetry schema](../../telemetry.schema.json). Fleet validates required fields and ignores
unknown additional fields in the envelope and payload.

| Event | Producer | Payload Requirements | Action / Rule Applied |
|---|---|---|---|
| `VehicleBatteryUpdated` | telemetry-ingestion |  `eventId`, `vehicleId`, `batteryPercent`, `measuredAt`, `publishedAt` | Update `batteryPercent`; apply BR-08 and BR-10; trigger SSE `vehicle.updated`. |
| `VehicleLocationUpdated` | telemetry-ingestion | `eventId`, `vehicleId`, `latitude`, `longitude`, `measuredAt`, `publishedAt` | Update `latitude` / `longitude`; recompute `zoneId`; trigger SSE `vehicle.updated`. |
| `VehicleFaultReported` | telemetry-ingestion |  `eventId`, `vehicleId`, `faultCode`, `description` (optional), `measuredAt`, `publishedAt`| Create `FAULT` record per BR-09; publish `VehicleMaintenanceChanged`. |

**Proposals are not consumed.** Fleet does not read any proposal event. ai-planner (Person 5) records
approve/reject decisions itself (who, when, comment, `operationalStateChanged: false`) and nothing about an
approval changes fleet state. There is no `fleet.proposal` topic today: the plan's "approval changes emit
auditable events" criterion would need a new topic (Person 2) and a producer in ai-planner (Person 5), which is
open for team agreement.

## 2b. location-service (separate service, port 8084)

location-service has its own consumer group (`location-service-v1`) and its own `processed_events` table. It
publishes nothing to Kafka. It reads the existing topics only:

| Topic | Event | Used for |
|---|---|---|
| `fleet.vehicle` | `VehicleRegistered` | Baseline position of a new vehicle (`payload.latitude/longitude`, `payload.locationMeasuredAt`) |
| `fleet.vehicle` | `VehicleLocationUpdated` (telemetry-ingestion) | Latest position, ordered by `(measuredAt, publishedAt, eventId)` exactly like fleet |
| `fleet.rental` | `RentalEnded` | Position at return (only when fleet accepted it: `payload.locationMeasuredAt` present) |

Other events on these topics are ignored. Fleet does **not** consume anything from location-service; it calls
its REST API (zones, nearby candidates), see [location-split.md](location-split.md). A reading that arrives
before `VehicleRegistered` is kept in a hidden row and reconciled when the registration arrives (so it never
needs a retry). A record that fails is retried every 5 s without limit, like in fleet; there is no dead-lettering
yet, the policy is an open item with Person 2 (see Q3 in the domain model).

---

## 3. Consumer Event Handling Logic

1. **Idempotency Check:** Search `eventId` in `processed_events`. If present, skip execution. Otherwise, process message and persist `eventId` within the same database transaction.
2. **Stale Event Check:** For telemetry events, if `measuredAt < vehicle.last_telemetry_at`, skip execution.
3. **Missing Record Handling:** If `vehicleId` does not match an existing entity, the event is **not** marked processed: the transaction rolls back and the record is retried every 5 s (a reading can arrive before the registration commits). Once its `publishedAt` is older than `fleet.telemetry.unknown-vehicle-grace-seconds` (default 60) it is dropped with a warning, so a vehicle that never registers cannot block the partition.
4. **Context Propagation:** Preserve `correlationId` in all downstream events emitted during handling.
5. **Independent Freshness Check:**
  - For VehicleBatteryUpdated, compare measuredAt against vehicle.last_battery_at (skip if stale).
  - For VehicleLocationUpdated, compare measuredAt against vehicle.last_location_at (skip if stale).
  - Update vehicle.last_telemetry_at as a general activity indicator on accepted telemetry, never using it to validate or reject battery or location measurements.
  - (Open item: Confirm exact behavior when measuredAt equals last_battery_at / last_location_at.)
