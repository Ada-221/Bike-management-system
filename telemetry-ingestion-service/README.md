
# Telemetry Ingestion Service — Week 5

This service publishes `VehicleBatteryUpdated`, `VehicleLocationUpdated`, and
`VehicleFaultReported` records to Kafka topic `fleet.vehicle`, keyed by vehicle ID.
The producer validates readings before sending. The fleet backend applies events
to the database, deduplicates IDs, and ignores stale measurements.

## Run unit and embedded Kafka tests

From the repository root:

```bash
mvn -f telemetry-ingestion-service/pom.xml test
```

Alternatively, run tests using Docker:

```bash
docker run --rm \
  -v "$PWD/telemetry-ingestion-service:/app" \
  -w /app maven:3.9-eclipse-temurin-21 mvn -ntp test
```

## Run scenarios

Register a vehicle with the fleet API first; use the returned ID. The default
simulator ID is `veh_001`. Run Kafka and the telemetry image from the repo root:

```bash
docker compose --profile telemetry up --build -d --wait kafka
docker compose --profile telemetry build telemetry
```

Start the simulator with a selected scenario:

```bash
docker compose --profile telemetry run --rm \
  -e TELEMETRY_SIMULATOR_ENABLED=true \
  -e SPRING_MAIN_WEB_APPLICATION_TYPE=none \
  -e TELEMETRY_SIMULATOR_VEHICLE_ID=veh_001 \
  -e TELEMETRY_SIMULATOR_SCENARIO=out-of-order telemetry
```

Available scenarios:

- `baseline` (or `normal`): 2 battery and 2 location events
  (75% then 74%).
- `out-of-order`: newer measurement followed by an older measurement;
  downstream state should retain the newer battery/location.
- `duplicate-event`: 2 battery and 2 location deliveries with the **same
  original IDs and JSON** (4 messages total); downstream application should
  count each event ID only once.
- `replay`: combines duplicates and late battery and location measurements.
  For the same vehicle and `TELEMETRY_SIMULATOR_REPLAY_AT` (UTC ISO timestamp),
  it emits the same records, including IDs, in the same order. The default date
  is fixed for fixture replay. For a live check, choose a time newer than the
  registration and the vehicle's latest readings. The final battery should be
  65% and the location should be `48.2105, 16.3605`.
- `fault`: one `VehicleFaultReported` for the configured vehicle. Fleet marks it
  `MAINTENANCE_REQUIRED`. The rider can still return an active rental.
- `continuous`: continuously publishes battery and location events with a
  5-second delay between completed publishing cycles. Battery starts at 100%
  and gradually decreases to 0%. Stop with Ctrl+C.
- `route-following`: continuous movement along eight GPS points (see below).
- `low-battery`: publishes deterministic battery readings of 25%, 15%, 10%,
  and 5%.

For one-shot scenarios other than `replay`, supply
`TELEMETRY_SIMULATOR_START_AT=2026-11-22T12:00:00Z` to repeat the exact
`measuredAt` timestamps; omit it for fresh live demos. Do not use an old
fixed timestamp for a newly registered vehicle: the fleet backend can
correctly reject historical measurements as stale.

The continuous scenario uses current measurement timestamps.

You can inspect the raw Kafka records with:

```bash
docker compose exec kafka /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server kafka:9092 --topic fleet.vehicle \
  --from-beginning --property print.key=true --max-messages 4 --timeout-ms 10000
```

The topic may contain older records, so compare event IDs/timestamps rather
than treating old messages as the latest run. Run `node scripts/compose-smoke.mjs`
from the repository root to verify telemetry replay against fleet REST and MCP
on a fresh broker.

## Week 4 — Continuous telemetry and reliability

### Run continuous telemetry

```bash
docker compose --profile telemetry run --rm \
  -e TELEMETRY_SIMULATOR_ENABLED=true \
  -e SPRING_MAIN_WEB_APPLICATION_TYPE=none \
  -e TELEMETRY_SIMULATOR_VEHICLE_ID=veh_001 \
  -e TELEMETRY_SIMULATOR_SCENARIO=continuous telemetry
```

Use `low-battery` instead of `continuous` to run the low-battery scenario.

### Kafka producer reliability

| Setting | Value |
|---|---|
| Acknowledgments | all |
| Retries | 5 |
| Idempotence | true |
| Retry backoff | 1000 ms |
| Request timeout | 30000 ms |
| Delivery timeout | 120000 ms |

### Broker outage and recovery test

Start the continuous simulator. In a separate terminal, run:

```bash
docker compose stop kafka && sleep 10 && docker compose start kafka
```

The producer should reconnect and resume publishing after Kafka becomes
available again, without restarting the simulator.

This behavior was verified during local integration testing.

### Dead-letter queue integration

The existing fleet consumer supports the `fleet.vehicle.DLT` topic.

In the Week 3 fleet consumer the dead-letter policy is disabled by default and can be enabled for local
integration testing with:

```bash
FLEET_KAFKA_DEAD_LETTER_ENABLED=true \
docker compose --profile telemetry up -d --build --wait fleet-management-service
```

Send an intentionally malformed record in the local test environment:

```bash
printf 'week4-dlq-test:invalid-json\n' | \
docker compose exec -T kafka /opt/kafka/bin/kafka-console-producer.sh \
  --bootstrap-server kafka:9092 \
  --topic fleet.vehicle \
  --property parse.key=true \
  --property key.separator=:
```

Inspect the dead-letter topic:

```bash
docker compose exec kafka /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server kafka:9092 \
  --topic fleet.vehicle.DLT \
  --from-beginning \
  --property print.key=true \
  --timeout-ms 10000
```

Verified output:

```text
week4-dlq-test  invalid-json
```

The malformed record was successfully routed to `fleet.vehicle.DLT`.
The existing backend implementation and default configuration remain unchanged.

See `docs/integration/dead-letter-draft.md` for the proposed policy.

### Test results

| Test | Result |
|---|---|
| Unit tests | 24 passed, 0 failures |
| Docker image build | Passed |
| Continuous telemetry publishing | Passed |
| Low-battery publishing | Passed |
| Fault event publishing | Passed |
| Kafka broker outage and recovery | Passed |
| Dead-letter topic routing | Passed |

Message loss and duplicate counts during broker recovery were not
independently verified.

### Week 5 demand handoff

The synthetic demand publisher and topic setup come from Alexandra Pescaru's
AI/MCP branch at `ea44ed2`. They are opt-in. To run the publisher in isolation
with a fresh Compose project, use the following command from the repo root.

```bash
MCP_WEEK4_TOPICS=true TELEMETRY_SYNTHETIC_DEMAND_ENABLED=true \
  docker compose --profile telemetry up --build telemetry
```

With the default zones, expect COMPLETED and UNSERVED each UTC minute for
zone_002. On the hour, also expect a completion in zone_001 and an unserved
request outside the zones. The fleet.demand key is the pickup zone. Retries
reuse IDs derived from the UTC minute, zone and outcome. Keep a single source
per deployment. For an integrated synthetic demo, select MCP_DEMAND_SOURCE=SYNTHETIC
on the AI/MCP branch and leave fleet demand disabled. For REAL demand, disable
the synthetic publisher and coordinate cutover with the backend owner.

## Constraints

Validation rules match the Week 3 fleet consumer's ID length and battery/GPS
bounds. The shared telemetry.schema.json currently allows longer IDs; do not
relax the consumer-facing limit without coordinating contract updates.

The `fleet.vehicle` topic, record key and schemaVersion `1.0` stay unchanged.

## Week 5 route-following demo

From the repository root, choose a vehicle already registered in the fleet.

```bash
TELEMETRY_SIMULATOR_ENABLED=true TELEMETRY_SIMULATOR_SCENARIO=route-following TELEMETRY_SIMULATOR_VEHICLE_ID=veh_001 docker compose --profile telemetry up --build telemetry
```

The simulator sends the first reading immediately and waits five seconds after
each attempt. It follows eight synthetic GPS points around the Vienna sample
location, then loops. Battery decreases by one percentage point per successful
reading down to zero. The original continuous scenario keeps its fixed location.

Check the telemetry_published logs for changing coordinates and the same vehicleId.
The published and failures counters cover readings in this process only.
If a send fails, the next attempt uses the same point and battery with a fresh
timestamp. A partial failure can still deliver one event. The pair is not atomic.
To verify integration, run the fleet consumer and dashboard and watch the selected
vehicle return to its starting point on the ninth update.

## Monitoring and recovery

Set TELEMETRY_LOG_FORMAT=logstash for JSON console logs. Continuous and
route-following modes record one Micrometer counter per scenario and result
(success or failure). A successful reading requires both acknowledgements.
The route index stays unchanged on failure. Interrupting shutdown does not
count as a failed publish.

To inspect the counters locally, start the service with a loopback port
mapping instead of the route command above. Substitute a registered ID.

```bash
docker compose --profile telemetry run --rm -p 127.0.0.1:18080:8080 \
  -e TELEMETRY_LOG_FORMAT=logstash -e TELEMETRY_SIMULATOR_ENABLED=true \
  -e TELEMETRY_SIMULATOR_SCENARIO=route-following \
  -e TELEMETRY_SIMULATOR_VEHICLE_ID=veh_001 telemetry
# In another terminal
curl -fsS 'http://127.0.0.1:18080/actuator/metrics/telemetry.simulator.readings?tag=result:success'
```

For an isolated recovery check, stop Kafka with `docker compose stop kafka`,
then use `docker compose start kafka`. Check for new readings after recovery.
A short outage may be covered by producer retries. Compare event IDs and
offsets before claiming loss-free delivery. Keep fleet.vehicle.DLT available
when dead-letter routing is enabled. Diagnose unknown vehicle IDs before
replaying records, as the Week 5 fleet consumer retries those indefinitely.

## Repeat the Week 5 checks

From the repository root with a JDK 17 and Maven:

```bash
mvn -B -f telemetry-ingestion-service/pom.xml clean verify
mvn -B -f fleet-management-service/pom.xml -Dtest=FleetKafkaErrorHandlingTest,FleetRetryBrokerTest test
```

The telemetry tests use embedded Kafka for route and synthetic demand records.
The separate fleet test uses the real Spring Kafka listener and error handler
with dead-letter routing explicitly enabled and a 100 ms retry delay. A mock
of the telemetry processing service injects a temporary failure and an invalid
record error. The test checks redelivery, dead-letter key and value, and
progress to the next record. It does not exercise PostgreSQL or the dashboard.
