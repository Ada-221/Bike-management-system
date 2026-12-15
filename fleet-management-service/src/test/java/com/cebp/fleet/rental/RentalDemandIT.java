package com.cebp.fleet.rental;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cebp.fleet.AbstractPostgresIT;
import com.cebp.fleet.common.ConflictException;
import com.cebp.fleet.demand.DemandBackfill;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

/**
 * Demand publication on the rental path and the backfill. Needs Docker, like the other *IT classes.
 * The schedulers are pushed far out so that only the explicit calls in these tests run.
 */
@TestPropertySource(properties = {
        "fleet.demand.enabled=true",
        "fleet.demand.backfill-interval-ms=3600000",
        "fleet.demand.snapshot-retry-ms=3600000"})
class RentalDemandIT extends AbstractPostgresIT {
    private static final String VEHICLE = "veh_demand1";
    private static final String RIDER = "rider-demand-1";
    /** One zone that contains the vehicle's position. */
    private static final String SNAPSHOT = "[{\"id\":\"zone_001\",\"name\":\"Centre\",\"centerLatitude\":48.21,"
            + "\"centerLongitude\":16.36,\"radiusMeters\":300}]";

    @Autowired private RentalStarts starts;
    @Autowired private RentalService rentals;
    @Autowired private DemandBackfill backfill;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void reset() {
        jdbc.execute("truncate fleet_outbox, rentals, maintenance_records, vehicles, processed_events, zones, demand_observations");
        jdbc.update("insert into vehicles (id, label, type, battery_percent, latitude, longitude) "
                + "values (?, 'Demo', 'E_BIKE', 90, 48.21, 16.36)", VEHICLE);
        setCutover(Instant.now().minus(Duration.ofHours(1)), SNAPSHOT);
    }

    @Test
    void aLowBatteryRefusalIsRecordedOnceEvenWhenRetried() {
        jdbc.update("update vehicles set battery_percent = 10 where id = ?", VEHICLE);

        assertThatThrownBy(() -> starts.start(VEHICLE, RIDER, "demand-key-1")).isInstanceOf(ConflictException.class);
        assertThatThrownBy(() -> starts.start(VEHICLE, RIDER, "demand-key-1")).isInstanceOf(ConflictException.class);

        assertThat(outcomeOf("demand-key-1")).isEqualTo("UNSERVED");
        assertThat(demandEvents()).isEqualTo(1);
    }

    @Test
    void aKeyThatWasRefusedThenSucceededProducesOnlyTheRefusal() {
        jdbc.update("update vehicles set battery_percent = 10 where id = ?", VEHICLE);
        assertThatThrownBy(() -> starts.start(VEHICLE, RIDER, "demand-key-2")).isInstanceOf(ConflictException.class);

        jdbc.update("update vehicles set battery_percent = 90 where id = ?", VEHICLE);
        starts.start(VEHICLE, RIDER, "demand-key-2");

        assertThat(outcomeOf("demand-key-2")).isEqualTo("UNSERVED");
        assertThat(demandEvents()).isEqualTo(1);
    }

    @Test
    void aReturnedRentalIsRecordedAsCompleted() {
        RentalService.Start start = starts.start(VEHICLE, RIDER, "demand-key-3");

        rentals.end(start.rental().id(), 48.21, 16.36);

        assertThat(outcomeOf("demand-key-3")).isEqualTo("COMPLETED");
        assertThat(demandEvents()).isEqualTo(1);
    }

    @Test
    void theBackfillRecordsCompletedRentalsInTheWindowOnceAndThenStops() {
        insertCompletedRental("rnt_901", "backfill-key-1", Instant.now().minus(Duration.ofDays(2)));
        insertCompletedRental("rnt_902", "backfill-key-2", Instant.now().minus(Duration.ofDays(10)));

        assertThat(backfill.backfill()).isTrue();
        assertThat(backfill.backfill()).isTrue();

        assertThat(outcomeOf("backfill-key-1")).isEqualTo("COMPLETED");
        assertThat(outcomeCount("backfill-key-2")).isZero();   // requested before the 7-day window
        assertThat(demandEvents()).isEqualTo(1);
    }

    @Test
    void theBackfillIsNotMarkedDoneWhileZonesAreMissing() {
        setCutover(Instant.now().minus(Duration.ofHours(1)), null);
        insertCompletedRental("rnt_903", "backfill-key-3", Instant.now().minus(Duration.ofDays(2)));

        assertThat(backfill.backfill()).isFalse();
        assertThat(backfillDone()).isFalse();
        assertThat(outcomeCount("backfill-key-3")).isZero();

        setCutover(Instant.now().minus(Duration.ofHours(1)), SNAPSHOT);
        assertThat(backfill.backfill()).isTrue();
        assertThat(outcomeOf("backfill-key-3")).isEqualTo("COMPLETED");
    }

    /** Sets the cutover row. Setting it again also clears the backfill-done mark, so each test starts clean. */
    private void setCutover(Instant cutoverAt, String snapshot) {
        jdbc.update("""
                insert into demand_cutover (id, cutover_at, zone_snapshot) values (1, ?, cast(? as jsonb))
                on conflict (id) do update set cutover_at = excluded.cutover_at,
                                               zone_snapshot = excluded.zone_snapshot,
                                               backfill_done_at = null
                """, Timestamp.from(cutoverAt), snapshot);
    }

    private void insertCompletedRental(String id, String key, Instant startedAt) {
        jdbc.update("""
                insert into rentals (id, vehicle_id, rider_id, status, started_at, start_latitude, start_longitude,
                                     start_battery_percent, idempotency_key, ended_at, end_latitude, end_longitude,
                                     end_battery_percent)
                values (?, ?, ?, 'COMPLETED', ?, 48.21, 16.36, 90, ?, ?, 48.21, 16.36, 88)
                """, id, VEHICLE, RIDER, Timestamp.from(startedAt), key, Timestamp.from(startedAt.plusSeconds(600)));
    }

    private boolean backfillDone() {
        return jdbc.queryForObject("select backfill_done_at is not null from demand_cutover where id = 1", Boolean.class);
    }

    private String outcomeOf(String key) {
        return jdbc.queryForObject("select outcome from demand_observations where idempotency_key = ?", String.class, key);
    }

    private int outcomeCount(String key) {
        return jdbc.queryForObject("select count(*) from demand_observations where idempotency_key = ?", Integer.class, key);
    }

    private int demandEvents() {
        return jdbc.queryForObject("select count(*) from fleet_outbox where topic = 'fleet.demand'", Integer.class);
    }
}
