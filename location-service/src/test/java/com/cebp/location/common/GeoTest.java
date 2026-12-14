package com.cebp.location.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import org.junit.jupiter.api.Test;

class GeoTest {

    @Test
    void haversineDistanceIsSane() {
        // 0.001 degrees of latitude is about 111 m everywhere.
        assertThat(Geo.distanceMeters(48.0, 16.0, 48.001, 16.0)).isCloseTo(111.2, within(1.0));
        assertThat(Geo.distanceMeters(48.0, 16.0, 48.0, 16.0)).isZero();
    }

    @Test
    void longitudeBoxIsWiderThanLatitudeBoxAwayFromTheEquatorAndUnboundedAtThePole() {
        assertThat(Geo.longitudeDelta(0, 1000)).isCloseTo(Geo.latitudeDelta(1000), within(1e-6));
        assertThat(Geo.longitudeDelta(60, 1000)).isGreaterThan(Geo.latitudeDelta(1000) * 1.9);
        assertThat(Geo.longitudeDelta(89.999, 5000)).isEqualTo(180);
    }
}
