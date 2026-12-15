package com.cebp.fleet.vehicle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cebp.fleet.AbstractPostgresIT;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/** A reading that overtakes the vehicle registration must be retried, not lost. */
class EarlyTelemetryIT extends AbstractPostgresIT {
    private static final String VEHICLE = "veh_early01";

    @Autowired private FleetTelemetry telemetry;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    @BeforeEach
    void reset() {
        jdbc.execute("truncate fleet_outbox, rentals, maintenance_records, vehicles, processed_events, zones");
    }

    @Test
    void readingBeforeRegistrationIsRetriedAndAppliedOnceTheVehicleExists() throws Exception {
        Instant now = Instant.now();
        String reading = battery("evt_early_1", now.plusSeconds(5), now, 77);

        assertThatThrownBy(() -> telemetry.consume(VEHICLE, reading)).isInstanceOf(UnknownVehicleException.class);
        assertThat(processedCount()).isZero();

        register();
        telemetry.consume(VEHICLE, reading);   // the listener's retry
        assertThat(batteryOf()).isEqualTo(77);
        assertThat(processedCount()).isEqualTo(1);

        telemetry.consume(VEHICLE, reading);   // a later duplicate delivery
        assertThat(batteryOf()).isEqualTo(77);
        assertThat(processedCount()).isEqualTo(1);
    }

    @Test
    void readingForAVehicleThatNeverAppearsIsDroppedAfterTheGraceWindow() throws Exception {
        Instant old = Instant.now().minusSeconds(3600);
        String reading = battery("evt_early_2", old, old, 60);

        telemetry.consume(VEHICLE, reading);   // returns normally: acknowledged and dropped

        assertThat(processedCount()).isZero();
    }

    @Test
    void duplicatesAreIgnoredAndSameIdWithOtherContentIsRejected() throws Exception {
        register();
        Instant now = Instant.now();
        String reading = battery("evt_early_3", now.plusSeconds(5), now, 70);
        telemetry.consume(VEHICLE, reading);
        telemetry.consume(VEHICLE, reading);
        assertThat(batteryOf()).isEqualTo(70);

        String changed = battery("evt_early_3", now.plusSeconds(5), now, 71);
        assertThatThrownBy(() -> telemetry.consume(VEHICLE, changed))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Conflicting content");
        assertThat(batteryOf()).isEqualTo(70);
    }

    @Test
    void readingStampedFarAheadOfTheClockIsSkippedAndNotRecorded() throws Exception {
        register();
        Instant now = Instant.now();
        String future = battery("evt_future_1", now.plusSeconds(3600), now, 40);

        telemetry.consume(VEHICLE, future);   // returns normally: skipped, not a failure

        assertThat(batteryOf()).isEqualTo(90);
        assertThat(processedCount()).isZero();
    }

    @Test
    void publishedAtFarAheadOfTheClockIsSkippedToo() throws Exception {
        register();
        Instant now = Instant.now();
        String future = battery("evt_future_2", now, now.plusSeconds(3600), 40);

        telemetry.consume(VEHICLE, future);

        assertThat(batteryOf()).isEqualTo(90);
        assertThat(processedCount()).isZero();
    }

    @Test
    void realReadingsStillApplyAfterAFutureOneWasSkipped() throws Exception {
        register();
        Instant now = Instant.now();
        telemetry.consume(VEHICLE, battery("evt_future_3", now.plusSeconds(3600), now, 40));

        telemetry.consume(VEHICLE, battery("evt_real_1", now, now, 65));

        assertThat(batteryOf()).isEqualTo(65);
        assertThat(processedCount()).isEqualTo(1);
    }

    @Test
    void readingWithinTheFiveMinuteToleranceIsApplied() throws Exception {
        register();
        Instant now = Instant.now();
        telemetry.consume(VEHICLE, battery("evt_near_1", now.plusSeconds(240), now.plusSeconds(240), 55));

        assertThat(batteryOf()).isEqualTo(55);
        assertThat(processedCount()).isEqualTo(1);
    }

    private void register() {
        jdbc.update("""
                insert into vehicles (id, label, type, battery_percent, latitude, longitude)
                values (?, 'Early', 'E_BIKE', 90, 48.21, 16.36)
                """, VEHICLE);
    }

    private int batteryOf() {
        return jdbc.queryForObject("select battery_percent from vehicles where id = ?", Integer.class, VEHICLE);
    }

    private int processedCount() {
        return jdbc.queryForObject("select count(*) from processed_events", Integer.class);
    }

    private String battery(String id, Instant measured, Instant published, int percent) throws Exception {
        return json.writeValueAsString(Map.of("eventType", "VehicleBatteryUpdated", "eventId", id,
                "schemaVersion", "1.0", "vehicleId", VEHICLE, "correlationId", "corr_test",
                "producer", "telemetry-ingestion-service", "measuredAt", measured, "publishedAt", published,
                "payload", Map.of("batteryPercent", percent)));
    }
}
