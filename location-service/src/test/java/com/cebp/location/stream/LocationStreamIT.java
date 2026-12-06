package com.cebp.location.stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.cebp.location.AbstractPostgresIT;
import com.cebp.location.location.LocationEvents;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/** Whole path with the real hub: event -> row -> trigger -> NOTIFY -> listener -> dispatcher -> client. */
class LocationStreamIT extends AbstractPostgresIT {
    private static final Instant T = Instant.parse("2026-11-10T09:00:00Z");

    @Autowired private LocationStreamHub hub;
    @Autowired private LocationEvents events;
    @Autowired private JdbcTemplate jdbc;

    private final RecordingSink sink = new RecordingSink();
    private LocationStreamHub.Client client;

    @BeforeEach
    void connect() {
        jdbc.execute("truncate vehicle_locations, processed_events");
        client = hub.connect(sink).orElseThrow();
    }

    @AfterEach
    void disconnect() {
        hub.disconnect(client);
    }

    @Test
    void aRegistrationAndALaterReadingArePushedToTheMap() {
        events.consume("veh_0001", registered("evt_reg01", "veh_0001", 45.75, 21.22));
        await().atMost(Duration.ofSeconds(10)).until(() -> sink.has("location.updated", "\"latitude\":45.75"));

        events.consume("veh_0001", reading("evt_loc01", "veh_0001", T.plusSeconds(10), 45.8, 21.3));
        await().atMost(Duration.ofSeconds(10)).until(() -> sink.has("location.updated", "\"latitude\":45.8"));
    }

    @Test
    void aVehicleThatHasNotRegisteredStaysInvisibleUntilItDoes() {
        events.consume("veh_ghost", reading("evt_loc01", "veh_ghost", T.plusSeconds(10), 1.5, 1.5));
        events.consume("veh_marker", registered("evt_reg09", "veh_marker", 2.0, 2.0));
        await().atMost(Duration.ofSeconds(10)).until(() -> sink.has("location.updated", "veh_marker"));
        assertThat(sink.has("location.updated", "veh_ghost")).isFalse();

        events.consume("veh_ghost", registered("evt_reg08", "veh_ghost", 3.0, 3.0));
        await().atMost(Duration.ofSeconds(10)).until(() -> sink.has("location.updated", "veh_ghost"));
        assertThat(sink.has("location.updated", "\"latitude\":1.5")).isTrue();   // the early reading is newer than the baseline
    }

    @Test
    void aStaleReadingPushesNothing() {
        events.consume("veh_0001", registered("evt_reg01", "veh_0001", 45.75, 21.22));
        events.consume("veh_0001", reading("evt_loc01", "veh_0001", T.plusSeconds(10), 45.8, 21.3));
        await().atMost(Duration.ofSeconds(10)).until(() -> sink.has("location.updated", "\"latitude\":45.8"));

        events.consume("veh_0001", reading("evt_loc02", "veh_0001", T.plusSeconds(5), 9.9, 9.9));   // older: rejected
        events.consume("veh_0002", registered("evt_reg02", "veh_0002", 2.0, 2.0));
        await().atMost(Duration.ofSeconds(10)).until(() -> sink.has("location.updated", "veh_0002"));

        assertThat(sink.has("location.updated", "\"latitude\":9.9")).isFalse();
    }

    @Test
    void aKilledListenerConnectionReconnectsAndClientsAreToldToResynchronise() {
        jdbc.queryForList("""
                select pg_terminate_backend(pid) from pg_stat_activity
                where application_name = ? and pid <> pg_backend_pid()
                """, PostgresLocationChangeNotifier.APPLICATION_NAME);

        await().atMost(Duration.ofSeconds(20)).until(() -> !sink.named("resync").isEmpty());
    }

    private static String registered(String id, String vehicleId, double lat, double lon) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", "AVAILABLE");
        payload.put("zoneId", null);
        payload.put("batteryPercent", 90);
        payload.put("latitude", lat);
        payload.put("longitude", lon);
        payload.put("batteryMeasuredAt", T.toString());
        payload.put("locationMeasuredAt", T.toString());
        return write(fleet(id, "VehicleRegistered", vehicleId, payload));
    }

    private static String reading(String id, String vehicleId, Instant measuredAt, double lat, double lon) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("eventId", id);
        event.put("eventType", "VehicleLocationUpdated");
        event.put("schemaVersion", "1.0");
        event.put("vehicleId", vehicleId);
        event.put("measuredAt", measuredAt.toString());
        event.put("publishedAt", measuredAt.plusSeconds(1).toString());
        event.put("correlationId", "corr_test");
        event.put("producer", "telemetry-ingestion-service");
        event.put("payload", Map.of("latitude", lat, "longitude", lon));
        return write(event);
    }

    private static Map<String, Object> fleet(String id, String type, String vehicleId, Map<String, Object> payload) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("eventId", id);
        event.put("eventType", type);
        event.put("schemaVersion", "1.0");
        event.put("vehicleId", vehicleId);
        event.put("publishedAt", T.toString());
        event.put("correlationId", "corr_test");
        event.put("producer", "fleet-management-service");
        event.put("stateRevision", 1);
        event.put("payload", payload);
        return event;
    }

    private static String write(Map<String, Object> event) {
        try {
            return new ObjectMapper().writeValueAsString(event);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
