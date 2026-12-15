package com.cebp.fleet.demand;

import com.cebp.fleet.common.CorrelationIdFilter;
import com.cebp.fleet.common.IdGenerator;
import com.cebp.fleet.event.EventPublisher;
import com.cebp.fleet.event.Topics;
import com.cebp.fleet.zone.Zone;
import com.cebp.fleet.zone.ZoneAssigner;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Publishes REAL demand observations on fleet.demand. Each idempotency key yields at most one terminal outcome:
 * the first one recorded wins. Pickup zones come from the frozen cutover snapshot, never from the live zone list.
 * Off unless fleet.demand.enabled is true.
 */
@Service
public class DemandRecorder {
    static final String AREA_OUTSIDE = "area_outside";
    private static final String PRODUCER = "fleet-management-service";

    private final JdbcTemplate jdbc;
    private final EventPublisher events;
    private final IdGenerator ids;
    private final DemandCutover cutover;
    private final Clock clock;
    private final boolean enabled;

    public DemandRecorder(JdbcTemplate jdbc, EventPublisher events, IdGenerator ids, DemandCutover cutover,
                          Clock clock, @Value("${fleet.demand.enabled:false}") boolean enabled) {
        this.jdbc = jdbc;
        this.events = events;
        this.ids = ids;
        this.cutover = cutover;
        this.clock = clock;
        this.enabled = enabled;
    }

    /**
     * A rental was returned: COMPLETED, with the start request's time and pickup location.
     * Skipped, and left to the backfill, when the zones are not frozen yet or the request is before the window.
     */
    @Transactional
    public void completed(String rentalId) {
        if (!enabled) return;
        Map<String, Object> rental = jdbc.queryForMap(
                "select idempotency_key, started_at, start_latitude, start_longitude from rentals where id = ?", rentalId);
        String key = (String) rental.get("idempotency_key");
        if (key == null) return;   // rentals made before idempotency keys existed cannot be keyed
        Instant requestedAt = ((Timestamp) rental.get("started_at")).toInstant();

        Optional<Instant> windowStart = cutover.backfillWindowStart();
        Optional<List<Zone>> zones = cutover.frozenZones();
        if (windowStart.isEmpty() || zones.isEmpty() || requestedAt.isBefore(windowStart.get())) return;

        record(key, requestedAt, zoneIn(zones.get(),
                ((Number) rental.get("start_latitude")).doubleValue(),
                ((Number) rental.get("start_longitude")).doubleValue()), "COMPLETED");
    }

    /**
     * A start was refused because the vehicle was unavailable or its battery was too low: UNSERVED.
     * Fails when the zones are not frozen yet; the caller logs that and the client still gets the refusal.
     */
    @Transactional
    public void refused(String key, String vehicleId, Instant requestedAt) {
        if (!enabled) return;
        List<Zone> zones = cutover.frozenZones()
                .orElseThrow(() -> new IllegalStateException("Demand zones are not frozen yet"));
        Map<String, Object> vehicle = jdbc.queryForMap("select latitude, longitude from vehicles where id = ?", vehicleId);
        Number latitude = (Number) vehicle.get("latitude");
        Number longitude = (Number) vehicle.get("longitude");
        // A vehicle without a position has no zone: it is reported as outside every zone.
        String zone = latitude == null || longitude == null
                ? AREA_OUTSIDE : zoneIn(zones, latitude.doubleValue(), longitude.doubleValue());
        record(key, requestedAt, zone, "UNSERVED");
    }

    private void record(String key, Instant requestedAt, String pickupZoneId, String outcome) {
        String observationId = DemandEvent.observationIdFor(key);
        String eventId = ids.nextEventId();
        int inserted = jdbc.update("""
                insert into demand_observations (idempotency_key, observation_id, pickup_zone_id, requested_at,
                                                 outcome, event_id)
                values (?, ?, ?, ?, ?, ?)
                on conflict (idempotency_key) do nothing
                """, key, observationId, pickupZoneId, Timestamp.from(requestedAt), outcome, eventId);
        if (inserted == 0) return;   // this key already has its one terminal outcome

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        String correlation = MDC.get(CorrelationIdFilter.MDC_KEY);
        events.publish(Topics.FLEET_DEMAND, pickupZoneId, new DemandEvent("1.0", "DemandRecorded", eventId,
                correlation == null || correlation.isBlank() ? eventId : correlation, PRODUCER, now,
                new DemandEvent.Payload(observationId, "REAL", pickupZoneId, requestedAt, outcome)));
    }

    private static String zoneIn(List<Zone> zones, double latitude, double longitude) {
        String zone = ZoneAssigner.nearestContaining(zones, latitude, longitude);
        return zone == null ? AREA_OUTSIDE : zone;
    }
}
