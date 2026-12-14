# location-service

Keeps the latest position of every registered vehicle and serves it to the live map.
It has its own database and only reads Kafka; it never writes to the fleet database.

## What it does

| Input (existing topics, own consumer group `location-service-v1`) | Effect |
| --- | --- |
| `fleet.vehicle` `VehicleRegistered` | the vehicle becomes visible at its registration position (a baseline) |
| `fleet.vehicle` `VehicleLocationUpdated` (telemetry) | replaces the position if it is the latest reading |
| `fleet.rental` `RentalEnded` with `locationMeasuredAt` | replaces the position like a reading (source `RETURN`) |

All other events are ignored. No new topic is added.

Readings are ordered by `(measuredAt, publishedAt, eventId)`, exactly like the fleet service, and a
registration baseline loses ties against a real reading. A reading that overtakes the registration event is
kept but hidden until the vehicle registers, so nothing is lost and nothing needs retrying.
Duplicate delivery is harmless (`processed_events`); the same event id with different content is rejected.

## API (base path `/api/v1`, port 8084)

| Endpoint | Description |
| --- | --- |
| `GET /locations?limit=` | registered vehicles, ordered by id (default 100, max 500) |
| `GET /locations/{vehicleId}` | one vehicle, `404 NOT_FOUND` if unknown or not registered |
| `GET /locations/stream` | Server-Sent Events: `location.updated` (a Location), `heartbeat`, `resync` |
| `GET /locations/nearby?lat=&lon=&radiusMeters=&limit=` | registered vehicles within a radius, closest first: `[{ vehicleId, latitude, longitude, distanceMeters, measuredAt }]` (radius default 1000, max 5000; limit default 100, max 500). Candidates for fleet's `GET /vehicles/nearby`; it carries no status or battery |
| `GET /zones` | all zones, ordered by id: `[{ id, name, centerLatitude, centerLongitude, radiusMeters }]` (the Zone schema of `fleet-api.yaml`) |
| `GET /health` | liveness |

Errors use the same body as the fleet service (`code`, `message`, `timestamp`, `correlationId`, `details`).
A Location is `{ vehicleId, latitude, longitude, measuredAt, source, updatedAt }`.

`/locations/stream` works like `/fleet/stream`: a trigger sends `pg_notify` with the vehicle id inside the
writing transaction, one dedicated listener connection per instance receives it, one dispatcher thread
re-reads the current rows and pushes them (many signals for one vehicle in a window become one push), each
client has a bounded queue and is disconnected if it falls behind. After a listener reconnect every client
gets `resync` and should call `GET /locations` again. Nothing is replayed.

## Zones

location-service owns the zones table (Flyway `V2__zones.sql`). The `dev` profile (`SPRING_PROFILES_ACTIVE=dev`)
loads the two demo zones `zone_001` and `zone_002` from `db/dev-seed/R__dev_zones.sql`; they are the same ids and
coordinates fleet used to seed (central Vienna: they match the rider app, the MCP zone map and the API examples).
Without the `dev` profile the table starts empty. Fleet fetches `GET /zones`, caches it and assigns each vehicle's
zone itself, so this service does not need to know which zone a vehicle is in.

## Configuration

Environment variables: `LOCATION_DB_URL`, `LOCATION_DB_USER`, `LOCATION_DB_PASSWORD`, `KAFKA_BOOTSTRAP_SERVERS`,
`LOCATION_KAFKA_ENABLED` (default `false`, set `true` in Docker Compose), `LOCATION_KAFKA_GROUP_ID`.
Tuning (`location.*` in `application.yml`): list and nearby limits, nearby radius, heartbeat seconds,
`location.stream.*`.

## Build and test

```
mvn test      # fast unit tests, no Docker
mvn verify    # also runs the *IT classes (needs Docker for Testcontainers)
```

## Known limits

- The database is derived data: to rebuild it, start with an empty database and a new consumer group (or reset
  offsets); the retained topics are replayed.
- A malformed record is retried every 5 s without limit, like in the fleet service. Dead-letter policy is an
  open team decision.
- Readings for vehicles that never register stay in the table, hidden. They are never served.
- Positions are eventually consistent with the fleet database (they follow Kafka). Fleet therefore re-checks
  every nearby candidate in its own database before returning it; see `docs/backend/location-split.md`.
- Existing deployments that created zones by hand in the fleet database must copy them into this service's
  `zones` table (the fleet `zones` table is kept but no longer read).
