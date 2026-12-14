# Fleet live stream (GET /api/v1/fleet/stream)

Server side of the dashboard's live updates (Week 4). Client contract: `api/fleet-api.yaml`, path `/fleet/stream`.

## Flow

```
vehicle row changed (REST, Kafka telemetry, maintenance, rental)  -- one DB transaction
   -> trigger trg_vehicles_notify (migration V6) calls pg_notify('fleet_vehicle_changed', vehicle id)
   -> delivered by Postgres only if the transaction COMMITS, in commit order
   -> PostgresFleetChangeNotifier (one dedicated connection per instance, outside Hikari)
   -> FleetStreamHub: a set of changed ids (repeats collapse)
   -> ONE dispatcher thread (every 100 ms) RE-READS the current rows and queues messages per client
   -> writer pool drains each client's bounded queue into its SseEmitter
```

* The signal carries **only the vehicle id**. The hub never sends data from a signal, so a late or out-of-order
  signal still shows the latest committed state.
* Rejected, stale and duplicate telemetry readings modify no vehicle row, so no trigger fires and nothing is pushed.
* Request threads, Kafka consumer threads and the listener thread never write to a client connection.
* `fleet.status` is sent at most once per second (`fleet.stream.status-interval-ms`), with a trailing push so the
  last change is always followed by up-to-date counters. `heartbeat` every `fleet.sse-heartbeat-seconds` (15).
* A client whose queue (256 messages) is full is disconnected; `EventSource` reconnects. At most 200 clients per
  instance, then `503` + `Retry-After`.
* No replay on reconnect: the client re-fetches `GET /fleet/status` and `GET /vehicles`.
* **`resync`** (additive event): sent to all clients whenever the listener connection is (re)established, because
  notifications are lost while it is down. Clients should re-fetch state. Old clients may ignore it.
* The transport is behind `FleetChangeNotifier`; a different transport only needs another implementation.
* No Kafka topic or event was added, `VehicleStateUpdated` and the v1 contracts are untouched, and the raw
  telemetry topic is not read.

## Configuration (`fleet.stream.*`, all defaulted)

`enabled`, `dispatch-interval-ms` (100), `status-interval-ms` (1000), `client-queue-capacity` (256),
`max-clients` (200), `writer-threads` (4).

## Limits

* Every instance holds one extra database connection for LISTEN, and serves only its own clients (every instance
  listens, so that is fine behind a load balancer).
* Behind nginx the response header `X-Accel-Buffering: no` disables buffering. The dashboard's default `/api/v1/`
  location has a 60 s read timeout, which the 15 s heartbeat stays under.
* The migration is **V6** on purpose: V5 (`zone_id_plain_column`) already exists on real databases and Flyway
  refuses to apply a lower version afterwards. There is no V4 in this module.

## Tests

`FleetStreamHubTest` (no Docker, fake clock), `PostgresFleetChangeNotifierIT` and `FleetStreamIT` (Docker).
