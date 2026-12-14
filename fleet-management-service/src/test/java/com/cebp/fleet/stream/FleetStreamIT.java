package com.cebp.fleet.stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.cebp.fleet.AbstractPostgresIT;
import com.cebp.fleet.vehicle.FleetTelemetry;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/** Whole path with the real hub: row change -> trigger -> NOTIFY -> listener -> dispatcher -> client (needs Docker). */
class FleetStreamIT extends AbstractPostgresIT {
    private static final String VEHICLE = "veh_stream01";

    @Autowired private FleetStreamHub hub;
    @Autowired private FleetTelemetry telemetry;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private final RecordingSink sink = new RecordingSink();
    private FleetStreamHub.Client client;

    @BeforeEach
    void connect() {
        jdbc.execute("truncate fleet_outbox, rentals, maintenance_records, vehicles, processed_events, zones");
        client = hub.connect(sink).orElseThrow();
    }

    @AfterEach
    void disconnect() {
        hub.disconnect(client);
    }

    @Test
    void aNewClientReceivesAHeartbeatAtOnce() {
        await().atMost(Duration.ofSeconds(5)).until(() -> !sink.named("heartbeat").isEmpty());
    }

    @Test
    void aRegistrationAndAStatusChangeArePushedWithTheFullVehicleAndTheCounters() {
        insert(VEHICLE, 90);
        await().atMost(Duration.ofSeconds(10)).until(() -> sink.has("vehicle.updated", "\"id\":\"" + VEHICLE + "\""));
        await().atMost(Duration.ofSeconds(10)).until(() -> sink.has("fleet.status", "\"totalVehicles\":1"));

        jdbc.update("update vehicles set status = 'RENTED' where id = ?", VEHICLE);
        await().atMost(Duration.ofSeconds(10)).until(() -> sink.has("vehicle.updated", "\"status\":\"RENTED\""));
        await().atMost(Duration.ofSeconds(10)).until(() -> sink.has("fleet.status", "\"RENTED\":1"));
        assertThat(sink.named("vehicle.updated").get(0).json()).contains("\"rentable\"", "\"batteryPercent\":90");
    }

    @Test
    void anAppliedTelemetryReadingIsPushed() throws Exception {
        insert(VEHICLE, 90);
        await().atMost(Duration.ofSeconds(10)).until(() -> sink.has("vehicle.updated", VEHICLE));
        Instant now = Instant.now();

        telemetry.consume(VEHICLE, battery("evt_stream_1", now.plusSeconds(10), now, 77));

        await().atMost(Duration.ofSeconds(10)).until(() -> sink.has("vehicle.updated", "\"batteryPercent\":77"));
    }

    @Test
    void staleAndDuplicateReadingsPushNothing() throws Exception {
        insert(VEHICLE, 90);
        Instant now = Instant.now();
        String fresh = battery("evt_stream_2", now.plusSeconds(10), now, 77);
        telemetry.consume(VEHICLE, fresh);
        await().atMost(Duration.ofSeconds(10)).until(() -> sink.has("vehicle.updated", "\"batteryPercent\":77"));
        int pushes = sink.named("vehicle.updated").size();

        telemetry.consume(VEHICLE, fresh);                                                  // duplicate
        telemetry.consume(VEHICLE, battery("evt_stream_3", now.plusSeconds(5), now, 12));   // stale
        insert("veh_stream02", 80);                                                        // marker

        await().atMost(Duration.ofSeconds(10)).until(() -> sink.has("vehicle.updated", "veh_stream02"));
        assertThat(sink.has("vehicle.updated", "\"batteryPercent\":12")).isFalse();
        assertThat(sink.named("vehicle.updated")).hasSize(pushes + 1);   // only the marker
    }

    @Test
    void aKilledListenerConnectionLeadsToResync() {
        jdbc.queryForList("""
                select pg_terminate_backend(pid) from pg_stat_activity
                where application_name = ? and pid <> pg_backend_pid()
                """, PostgresFleetChangeNotifier.APPLICATION_NAME);

        await().atMost(Duration.ofSeconds(20)).until(() -> !sink.named("resync").isEmpty());
    }

    private void insert(String id, int battery) {
        jdbc.update("""
                insert into vehicles (id, label, type, battery_percent, latitude, longitude)
                values (?, ?, 'E_BIKE', ?, 48.21, 16.36)
                """, id, "L-" + id, battery);
    }

    private String battery(String id, Instant measured, Instant published, int percent) throws Exception {
        return json.writeValueAsString(Map.of("eventType", "VehicleBatteryUpdated", "eventId", id,
                "schemaVersion", "1.0", "vehicleId", VEHICLE, "correlationId", "corr_test",
                "producer", "telemetry-ingestion-service", "measuredAt", measured, "publishedAt", published,
                "payload", Map.of("batteryPercent", percent)));
    }
}
