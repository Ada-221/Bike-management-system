package com.cebp.location.location;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.Test;

/** The ordering rule must match the fleet service: (measuredAt, publishedAt, eventId). */
class MeasurementOrderTest {
    private static final Instant T = Instant.parse("2026-11-10T09:00:00Z");

    private static MeasurementOrder order(long measuredPlus, long publishedPlus, String id) {
        return new MeasurementOrder(T.plusSeconds(measuredPlus), T.plusSeconds(publishedPlus), id);
    }

    @Test
    void laterMeasurementWinsEvenIfPublishedEarlier() {
        String stored = order(10, 20, "evt_a01").encode();

        assertThat(order(11, 5, "evt_a00").wins(stored, T)).isTrue();
        assertThat(order(9, 99, "evt_zzz").wins(stored, T)).isFalse();
    }

    @Test
    void sameMeasurementFallsBackToPublishTimeThenEventId() {
        String stored = order(10, 20, "evt_b02").encode();

        assertThat(order(10, 21, "evt_a01").wins(stored, T)).isTrue();
        assertThat(order(10, 19, "evt_zzz").wins(stored, T)).isFalse();
        assertThat(order(10, 20, "evt_c03").wins(stored, T)).isTrue();
        assertThat(order(10, 20, "evt_a01").wins(stored, T)).isFalse();
    }

    @Test
    void anIdenticalReadingDoesNotReplaceItself() {
        MeasurementOrder same = order(10, 20, "evt_b02");

        assertThat(same.wins(same.encode(), T)).isFalse();
    }

    @Test
    void aRegistrationBaselineLosesTiesAgainstARealReading() {
        Instant baseline = T.plusSeconds(10);

        assertThat(order(10, 10, "evt_a01").wins(null, baseline)).isTrue();   // tie: the reading wins
        assertThat(order(11, 0, "evt_a01").wins(null, baseline)).isTrue();
        assertThat(order(9, 99, "evt_a01").wins(null, baseline)).isFalse();   // older than the baseline
    }

    @Test
    void keepsNanosecondPrecisionInTheEvidence() {
        MeasurementOrder precise = new MeasurementOrder(Instant.parse("2026-11-10T09:00:00.123456789Z"), T, "evt_a01");

        assertThat(precise.encode()).startsWith("2026-11-10T09:00:00.123456789Z|");
    }
}
