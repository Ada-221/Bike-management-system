# Zones, live locations and nearby search after the location-service split (Week 4, batch 5)

`location-service` (port 8084, own database) owns zones, the latest position of every vehicle and the
distance search. `fleet-management-service` still owns vehicles, status, battery, rentals and maintenance.

## Who does what

| Concern | Owner | How fleet uses it |
| --- | --- | --- |
| Zone list (`GET /zones`) | location-service | `ZoneCatalog` caches it (TTL `fleet.zone-cache-ttl-seconds`, default 60). Fleet serves `GET /zones` on its own URL from that copy, so clients keep one base URL. |
| Zone of a vehicle | fleet | `ZoneAssigner` picks the nearest containing zone from the cached list. `vehicles.zone_id` stays a plain column (migration `V5`). |
| Zone names in `/fleet/status` | location-service (names), fleet (counters) | Counters come from fleet's database; names from the cached zone list. A zone id that is not in the list is shown with its id as the name. Response shape unchanged. |
| Candidates for `/vehicles/nearby` | location-service | Fleet calls `GET /locations/nearby` (up to `fleet.list-max-limit` candidates). |
| Is a vehicle rentable? | fleet | Every candidate is re-read from fleet's database; only `AVAILABLE` vehicles with enough battery are returned. Rental start validates against fleet's database as before. |

## Consistency

`GET /vehicles/nearby` is **eventually consistent in position only**. location-service learns positions from
Kafka, so for a short moment (normally well under a second, longer if Kafka or the consumer lags) it may place a
vehicle where it was a moment ago. It can therefore briefly list or omit a vehicle compared with fleet's own
latitude/longitude, and the distance shown is the location-service distance. Status and battery are never
stale: a vehicle that was just rented, sent to maintenance or drained is filtered out by fleet's own database
check, and `POST /rentals` re-validates availability under the vehicle row lock regardless of what nearby showed.

## When location-service is unavailable (short timeout, then fallback)

Calls use a 500 ms connect and a 1 s request timeout and a small circuit breaker (3 consecutive failures open it
for 15 s, then one trial call). Nothing in fleet's write path waits for location-service in steady state: the
zone list is refreshed in the background and a stale copy keeps being served.

| Case | Behaviour |
| --- | --- |
| `GET /vehicles/nearby` | Falls back to fleet's own database search (same response shape, strongly consistent). |
| Zone assignment (registration, telemetry, return) | Uses the last known zone list. If no list was ever loaded the vehicle gets no zone (`zoneId` null) and is zoned by its next location fix. Never fails the request or the Kafka record. |
| `GET /zones` | Serves the last known list; `503 SERVICE_BUSY` only if none was ever loaded. |
| `GET /fleet/status` | Zone names fall back to the zone id. |

## Configuration (fleet)

`fleet.location-service.base-url` (default `http://localhost:8084/api/v1`; environment variable
`FLEET_LOCATION_SERVICE_BASE_URL`), `connect-timeout-ms`, `request-timeout-ms`, `breaker-failures`,
`breaker-open-seconds`. An **empty** base URL switches the integration off: zones are read from the legacy local
`zones` table (kept by `V5`, deprecated) and nearby uses the local search. The Docker integration tests use this.

## Migration notes

- `V5__zone_id_plain_column.sql` drops the foreign key `vehicles.zone_id -> zones` (found by catalog lookup, not by
  name). No row is changed or deleted; the `zones` table stays.
- Zones created by hand in the fleet database are not copied automatically. The `dev` profile seeds the demo
  zones in location-service.
