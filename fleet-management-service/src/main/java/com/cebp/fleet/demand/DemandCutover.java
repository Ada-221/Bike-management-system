package com.cebp.fleet.demand;

import com.cebp.fleet.zone.Zone;
import com.cebp.fleet.zone.ZoneCatalog;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The demand cutover: the instant the feature started, and the zone geometry frozen with it.
 * Both are written once and never changed. Live and backfilled observations use the same frozen zones, so a rental
 * gets the same pickup zone however and whenever it is recorded.
 */
@Component
@EnableScheduling
public class DemandCutover {
    private static final Logger log = LoggerFactory.getLogger(DemandCutover.class);
    /** Completed rentals requested this far before cutover are backfilled; older rentals are never published. */
    public static final Duration BACKFILL_WINDOW = Duration.ofDays(7);
    private static final TypeReference<List<FrozenZone>> ZONES = new TypeReference<>() {};

    /** A zone as stored in the snapshot: the fields a Zone needs to decide which zone contains a point. */
    record FrozenZone(String id, String name, double centerLatitude, double centerLongitude, int radiusMeters) {}

    private final JdbcTemplate jdbc;
    private final ZoneCatalog catalog;
    private final ObjectMapper json;
    private final Clock clock;
    private final boolean enabled;

    public DemandCutover(JdbcTemplate jdbc, ZoneCatalog catalog, ObjectMapper json, Clock clock,
                         @Value("${fleet.demand.enabled:false}") boolean enabled) {
        this.jdbc = jdbc;
        this.catalog = catalog;
        this.json = json;
        this.clock = clock;
        this.enabled = enabled;
    }

    /** First start with the feature on: fix the cutover instant and try to freeze the zones. */
    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!enabled) return;
        jdbc.update("insert into demand_cutover (id, cutover_at) values (1, ?) on conflict (id) do nothing",
                Timestamp.from(clock.instant().truncatedTo(ChronoUnit.MICROS)));
        freezeZonesIfMissing();
    }

    /** Keeps trying until the zones can be loaded. */
    @Scheduled(fixedDelayString = "${fleet.demand.snapshot-retry-ms:30000}")
    void retryFreeze() {
        freezeZonesIfMissing();
    }

    /** Freezes the zone geometry once. An empty or unavailable zone list is never frozen. */
    public void freezeZonesIfMissing() {
        if (!enabled || frozenZones().isPresent()) return;
        List<Zone> zones;
        try {
            zones = catalog.requireZones();
        } catch (RuntimeException unavailable) {
            log.warn("Demand zones are not loaded yet; the cutover zone snapshot is not frozen. Will retry.");
            return;
        }
        if (zones.isEmpty()) {
            log.warn("Zone list is empty; the cutover zone snapshot is not frozen. Will retry.");
            return;
        }
        List<FrozenZone> frozen = zones.stream()
                .map(z -> new FrozenZone(z.getId(), z.getName(), z.getCenterLatitude(), z.getCenterLongitude(),
                        z.getRadiusMeters()))
                .toList();
        jdbc.update("update demand_cutover set zone_snapshot = cast(? as jsonb) where id = 1 and zone_snapshot is null",
                write(frozen));
    }

    public Optional<Instant> cutoverAt() {
        List<Timestamp> rows = jdbc.query("select cutover_at from demand_cutover where id = 1",
                (rs, row) -> rs.getTimestamp(1));
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0).toInstant());
    }

    /** The earliest request time that is backfilled and recorded live: cutover minus the window. */
    public Optional<Instant> backfillWindowStart() {
        return cutoverAt().map(cutover -> cutover.minus(BACKFILL_WINDOW));
    }

    public Optional<List<Zone>> frozenZones() {
        List<String> rows = jdbc.query("select zone_snapshot::text from demand_cutover where id = 1",
                (rs, row) -> rs.getString(1));
        if (rows.isEmpty() || rows.get(0) == null) return Optional.empty();
        try {
            return Optional.of(json.readValue(rows.get(0), ZONES).stream()
                    .map(f -> new Zone(f.id(), f.name(), f.centerLatitude(), f.centerLongitude(), f.radiusMeters()))
                    .toList());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("The frozen demand zone snapshot is unreadable", e);
        }
    }

    public boolean backfillDone() {
        List<Boolean> rows = jdbc.query("select backfill_done_at is not null from demand_cutover where id = 1",
                (rs, row) -> rs.getBoolean(1));
        return !rows.isEmpty() && rows.get(0);
    }

    private String write(List<FrozenZone> zones) {
        try {
            return json.writeValueAsString(zones);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not serialize the zone snapshot", e);
        }
    }
}
