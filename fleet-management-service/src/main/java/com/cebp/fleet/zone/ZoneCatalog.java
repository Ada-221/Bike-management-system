package com.cebp.fleet.zone;

import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Cached copy of the zone list owned by the location service.
 *
 * <ul>
 *   <li>Fresh copy (younger than {@code fleet.zone-cache-ttl-seconds}, default 60): returned as is.</li>
 *   <li>Stale copy: still returned immediately, and ONE background refresh is started. Request and Kafka threads
 *       therefore do not wait for an HTTP call while they hold a vehicle row lock.</li>
 *   <li>No copy yet: the first call loads synchronously (short timeout in the client).</li>
 *   <li>Location service unavailable: the last known copy keeps being used; if there never was one,
 *       {@link #zones()} returns an empty list (vehicles get no zone until the next location fix) and
 *       {@link #requireZones()} throws {@link ZoneSourceException}.</li>
 * </ul>
 * A TTL of 0 disables caching: every call asks the source and falls back to the last known copy on failure.
 */
@Component
public class ZoneCatalog {
    private static final Logger log = LoggerFactory.getLogger(ZoneCatalog.class);

    private record Snapshot(List<Zone> zones, long loadedAtNanos) {}

    private final ZoneSource source;
    private final long ttlNanos;
    private final LongSupplier nanoClock;
    private final Executor refresher;
    private final AtomicReference<Snapshot> cache = new AtomicReference<>();
    private final AtomicReference<Snapshot> lastKnown = new AtomicReference<>();
    private final AtomicBoolean refreshing = new AtomicBoolean();

    @Autowired
    public ZoneCatalog(ZoneSource source, @Value("${fleet.zone-cache-ttl-seconds:60}") long ttlSeconds) {
        this(source, ttlSeconds, System::nanoTime, Executors.newSingleThreadExecutor(runnable -> {
            Thread t = new Thread(runnable, "zone-catalog-refresh");
            t.setDaemon(true);
            return t;
        }));
    }

    /** Test constructor: pass {@code Runnable::run} as the executor to make refreshes synchronous. */
    public ZoneCatalog(ZoneSource source, long ttlSeconds, LongSupplier nanoClock, Executor refresher) {
        this.source = source;
        this.ttlNanos = Math.max(0, ttlSeconds) * 1_000_000_000L;
        this.nanoClock = nanoClock;
        this.refresher = refresher;
    }

    /** Best available zone list; empty when none was ever obtained. Never throws. */
    public List<Zone> zones() {
        try {
            return current();
        } catch (ZoneSourceException e) {
            return List.of();
        }
    }

    /** Best available zone list; throws when none was ever obtained. */
    public List<Zone> requireZones() {
        return current();
    }

    /** Drops the cached copy so the next lookup asks the source again (the last known copy stays as fallback). */
    public void invalidate() {
        cache.set(null);
    }

    private List<Zone> current() {
        long now = nanoClock.getAsLong();
        Snapshot snapshot = cache.get();
        if (snapshot != null && ttlNanos > 0) {
            if (now - snapshot.loadedAtNanos() < ttlNanos) return snapshot.zones();
            refreshInBackground();
            return snapshot.zones();
        }
        try {
            return load();
        } catch (ZoneSourceException e) {
            Snapshot fallback = lastKnown.get();
            if (fallback != null) {
                log.warn("Zone source unavailable ({}); using the last known zone list", e.getMessage());
                return fallback.zones();
            }
            throw e;
        }
    }

    private List<Zone> load() {
        List<Zone> loaded = List.copyOf(source.fetch());
        Snapshot snapshot = new Snapshot(loaded, nanoClock.getAsLong());
        cache.set(snapshot);
        lastKnown.set(snapshot);
        return loaded;
    }

    private void refreshInBackground() {
        if (!refreshing.compareAndSet(false, true)) return;
        try {
            refresher.execute(() -> {
                try {
                    load();
                } catch (RuntimeException e) {
                    // Keep serving the stale copy, but retry soon rather than after another full TTL.
                    log.warn("Zone refresh failed ({}); keeping the previous zone list", e.getMessage());
                } finally {
                    refreshing.set(false);
                }
            });
        } catch (RuntimeException rejected) {
            refreshing.set(false);
        }
    }
}
