package com.cebp.location.location;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cebp.location.AbstractPostgresIT;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/** Event -> latest position, against a real PostgreSQL (Testcontainers). */
class LocationEventsIT extends AbstractPostgresIT {
    private static final String V = "veh_0001";
    private static final Instant T = Instant.parse("2026-11-10T09:00:00Z");

    @Autowired private LocationEvents events;
    @Autowired private LocationStore store;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void reset() {
        jdbc.execute("truncate vehicle_locations, processed_events");
    }

    private void register(String id, Instant baseline, double lat, double lon) {
        events.consume(V, Events.registered(id, V, baseline, lat, lon, baseline));
    }

    private void reading(String id, long measuredPlus, long publishedPlus, double lat, double lon) {
        events.consume(V, Events.telemetryLocation(id, V, T.plusSeconds(measuredPlus), T.plusSeconds(publishedPlus), lat, lon));
    }

    private VehicleLocation current() {
        return store.find(V).orElseThrow();
    }

    @Test
    void registrationMakesTheVehicleVisibleAtItsBaselinePosition() {
        register("evt_reg01", T, 45.75, 21.22);

        VehicleLocation location = current();
        assertThat(location.latitude()).isEqualTo(45.75);
        assertThat(location.longitude()).isEqualTo(21.22);
        assertThat(location.source()).isEqualTo("REGISTRATION");
        assertThat(location.measuredAt()).isEqualTo(T);
    }

    @Test
    void aNewerReadingReplacesThePositionAndAnOlderOneIsIgnored() {
        register("evt_reg01", T, 45.75, 21.22);

        reading("evt_loc01", 10, 12, 45.80, 21.30);
        assertThat(current().latitude()).isEqualTo(45.80);
        assertThat(current().source()).isEqualTo("TELEMETRY");

        reading("evt_loc02", 5, 13, 45.99, 21.99);   // measured earlier, arrived later
        assertThat(current().latitude()).isEqualTo(45.80);
        assertThat(current().measuredAt()).isEqualTo(T.plusSeconds(10));
    }

    @Test
    void sameMeasurementInstantIsDecidedByPublishTimeThenEventId() {
        register("evt_reg01", T, 45.75, 21.22);
        reading("evt_loc05", 10, 12, 1.0, 1.0);

        reading("evt_loc01", 10, 11, 2.0, 2.0);     // published earlier: loses
        assertThat(current().latitude()).isEqualTo(1.0);
        reading("evt_loc02", 10, 13, 3.0, 3.0);     // published later: wins
        assertThat(current().latitude()).isEqualTo(3.0);
        reading("evt_loc09", 10, 13, 4.0, 4.0);     // same everything, higher id: wins
        assertThat(current().latitude()).isEqualTo(4.0);
        reading("evt_loc03", 10, 13, 5.0, 5.0);     // lower id: loses
        assertThat(current().latitude()).isEqualTo(4.0);
    }

    @Test
    void aReadingEqualToTheRegistrationBaselineWinsButAnOlderOneDoesNot() {
        register("evt_reg01", T, 45.75, 21.22);

        reading("evt_loc01", -1, 1, 9.0, 9.0);
        assertThat(current().latitude()).isEqualTo(45.75);

        reading("evt_loc02", 0, 1, 8.0, 8.0);
        assertThat(current().latitude()).isEqualTo(8.0);
    }

    @Test
    void aReadingThatOvertakesRegistrationIsKeptHiddenUntilTheVehicleRegisters() {
        reading("evt_loc01", 10, 11, 45.80, 21.30);
        assertThat(store.find(V)).isEmpty();
        assertThat(store.list(10)).isEmpty();

        register("evt_reg01", T, 45.75, 21.22);

        assertThat(current().latitude()).isEqualTo(45.80);   // the reading is newer than the baseline
        assertThat(current().source()).isEqualTo("TELEMETRY");
    }

    @Test
    void aReadingOlderThanTheRegistrationBaselineIsReplacedByTheBaseline() {
        reading("evt_loc01", -30, -29, 45.80, 21.30);

        register("evt_reg01", T, 45.75, 21.22);

        assertThat(current().latitude()).isEqualTo(45.75);
        assertThat(current().source()).isEqualTo("REGISTRATION");
    }

    @Test
    void aSecondRegistrationEventDoesNotMoveAnAlreadyRegisteredVehicle() {
        register("evt_reg01", T, 45.75, 21.22);
        reading("evt_loc01", 10, 11, 45.80, 21.30);

        register("evt_reg02", T.plusSeconds(30), 1.0, 1.0);

        assertThat(current().latitude()).isEqualTo(45.80);
    }

    @Test
    void aReturnThatReplacedTheLocationMovesTheVehicleButOneThatDidNotIsIgnored() {
        register("evt_reg01", T, 45.75, 21.22);

        events.consume(V, Events.rentalEnded("evt_end01", V, T.plusSeconds(60), 46.0, 22.0, T.plusSeconds(59)));
        assertThat(current().latitude()).isEqualTo(46.0);
        assertThat(current().source()).isEqualTo("RETURN");

        events.consume(V, Events.rentalEnded("evt_end02", V, T.plusSeconds(120), 10.0, 10.0, null));
        assertThat(current().latitude()).isEqualTo(46.0);
    }

    @Test
    void aReturnIsOrderedAgainstTelemetryLikeAnyOtherReading() {
        register("evt_reg01", T, 45.75, 21.22);
        reading("evt_loc01", 100, 101, 47.0, 23.0);   // newer than the return below

        events.consume(V, Events.rentalEnded("evt_end01", V, T.plusSeconds(60), 46.0, 22.0, T.plusSeconds(59)));

        assertThat(current().latitude()).isEqualTo(47.0);
    }

    @Test
    void redeliveringAnEventChangesNothingAndTheSameIdWithOtherContentIsRejected() {
        register("evt_reg01", T, 45.75, 21.22);
        String first = Events.telemetryLocation("evt_loc01", V, T.plusSeconds(10), T.plusSeconds(11), 45.80, 21.30);
        events.consume(V, first);
        reading("evt_loc02", 20, 21, 46.0, 22.0);   // a newer reading arrives

        events.consume(V, first);                    // redelivery of the old one must not roll back

        assertThat(current().latitude()).isEqualTo(46.0);
        assertThat(jdbc.queryForObject("select count(*) from processed_events", Integer.class)).isEqualTo(3);

        String changed = Events.telemetryLocation("evt_loc01", V, T.plusSeconds(10), T.plusSeconds(11), 1.0, 1.0);
        assertThatThrownBy(() -> events.consume(V, changed)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Conflicting content");
    }

    @Test
    void otherEventTypesAreIgnoredAndLeaveNoTrace() {
        events.consume(V, Events.stateUpdated("evt_state1", V, T));

        assertThat(jdbc.queryForObject("select count(*) from processed_events", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from vehicle_locations", Integer.class)).isZero();
    }

    @Test
    void malformedRecordsAreRejectedBeforeAnythingIsWritten() {
        assertThatThrownBy(() -> events.consume(V, "not json")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> events.consume("veh_other", Events.telemetryLocation("evt_loc01", V, T, T, 1, 1)))
                .as("record key must equal vehicleId").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> events.consume(V, Events.telemetryLocation("evt_loc01", V, T, T, 91, 1)))
                .as("latitude out of range").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> events.consume(V, Events.telemetryLocation("bad", V, T, T, 1, 1)))
                .as("event id pattern").isInstanceOf(IllegalArgumentException.class);

        assertThat(jdbc.queryForObject("select count(*) from processed_events", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from vehicle_locations", Integer.class)).isZero();
    }
}
