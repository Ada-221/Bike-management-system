package com.cebp.fleet.zone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class ZoneCatalogTest {
    private static final Zone A = new Zone("zone_001", "City Center", 48.21, 16.36, 800);
    private static final Zone B = new Zone("zone_002", "South Station", 48.1858, 16.3758, 800);

    private final AtomicLong nanos = new AtomicLong();
    private final AtomicInteger calls = new AtomicInteger();
    private volatile List<Zone> answer = List.of(A);
    private volatile boolean down;

    private final ZoneSource source = () -> {
        calls.incrementAndGet();
        if (down) throw new ZoneSourceException("location-service is down");
        return answer;
    };

    private ZoneCatalog catalog(long ttlSeconds) {
        return new ZoneCatalog(source, ttlSeconds, nanos::get, Runnable::run);   // refreshes run inline
    }

    @Test
    void listIsFetchedOnceAcrossManyLookups() {
        ZoneCatalog catalog = catalog(60);
        for (int i = 0; i < 50; i++) assertThat(catalog.zones()).containsExactly(A);
        assertThat(calls).hasValue(1);
    }

    @Test
    void staleCopyIsStillServedAndRefreshedInTheBackground() {
        ZoneCatalog catalog = catalog(60);
        catalog.zones();
        answer = List.of(A, B);
        nanos.addAndGet(59_000_000_000L);
        assertThat(catalog.zones()).containsExactly(A);
        assertThat(calls).hasValue(1);

        nanos.addAndGet(2_000_000_000L);
        assertThat(catalog.zones()).containsExactly(A);       // old copy returned immediately ...
        assertThat(calls).hasValue(2);                         // ... while the refresh ran
        assertThat(catalog.zones()).containsExactly(A, B);    // and the next lookup sees the new list
    }

    @Test
    void invalidateForcesAReloadOnTheNextLookup() {
        ZoneCatalog catalog = catalog(60);
        catalog.zones();
        answer = List.of(B);
        catalog.invalidate();
        assertThat(catalog.zones()).containsExactly(B);
        assertThat(calls).hasValue(2);
    }

    @Test
    void ttlZeroAsksTheSourceEveryTime() {
        ZoneCatalog catalog = catalog(0);
        catalog.zones();
        catalog.zones();
        assertThat(calls).hasValue(2);
    }

    @Test
    void lastKnownListIsUsedWhileTheSourceIsDown() {
        ZoneCatalog catalog = catalog(0);
        catalog.zones();
        down = true;
        assertThat(catalog.zones()).containsExactly(A);
        assertThat(catalog.requireZones()).containsExactly(A);
    }

    @Test
    void failedBackgroundRefreshKeepsTheStaleListAndRetriesNextTime() {
        ZoneCatalog catalog = catalog(60);
        catalog.zones();
        nanos.addAndGet(61_000_000_000L);
        down = true;
        assertThat(catalog.zones()).containsExactly(A);
        assertThat(calls).hasValue(2);
        down = false;
        answer = List.of(B);
        assertThat(catalog.zones()).containsExactly(A);       // retry happens now, result visible next time
        assertThat(catalog.zones()).containsExactly(B);
    }

    @Test
    void neverLoadedAndDownGivesNoZonesOrAnError() {
        down = true;
        ZoneCatalog catalog = catalog(60);
        assertThat(catalog.zones()).isEmpty();
        assertThatThrownBy(catalog::requireZones).isInstanceOf(ZoneSourceException.class);
    }
}
