package com.cebp.fleet.vehicle;

import com.cebp.fleet.common.CorrelationIdFilter;
import com.cebp.fleet.event.Topics;
import com.cebp.fleet.zone.ZoneAssigner;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class FleetTelemetry {
    private static final Logger log = LoggerFactory.getLogger(FleetTelemetry.class);
    private static final String BATTERY = "VehicleBatteryUpdated";
    private static final String LOCATION = "VehicleLocationUpdated";
    private static final String FAULT = "VehicleFaultReported";
    private static final Set<String> SUPPORTED = Set.of(BATTERY, LOCATION, FAULT);
    /** A reading stamped further ahead of the clock than this is skipped: its timestamp is wrong. */
    private static final Duration MAX_FUTURE_SKEW = Duration.ofMinutes(5);

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final VehicleRepository vehicles;
    private final FleetState fleet;
    private final MaintenanceService maintenance;
    private final ZoneAssigner zones;
    private final Clock clock;

    /** How long a reading for a not-yet-registered vehicle is retried before it is dropped. */
    @Value("${fleet.telemetry.unknown-vehicle-grace-seconds:60}")
    private long unknownVehicleGraceSeconds = 60;

    public FleetTelemetry(JdbcTemplate jdbc, ObjectMapper json, VehicleRepository vehicles, FleetState fleet,
                          MaintenanceService maintenance, ZoneAssigner zones, Clock clock) {
        this.jdbc = jdbc;
        this.json = json;
        this.vehicles = vehicles;
        this.fleet = fleet;
        this.maintenance = maintenance;
        this.zones = zones;
        this.clock = clock;
    }

    @Transactional
    public void consume(String key, String value) {
        JsonNode event = parse(value);
        String type = requiredText(event, "eventType");
        if (!SUPPORTED.contains(type)) return;

        String id = requiredText(event, "eventId");
        String vehicleId = requiredText(event, "vehicleId");
        String correlationId = requiredText(event, "correlationId");
        if (!id.matches("^evt_[A-Za-z0-9_-]+$")
                || !vehicleId.matches("^veh_[A-Za-z0-9_-]+$") || !vehicleId.equals(key)
                || !"telemetry-ingestion-service".equals(event.path("producer").textValue())
                || !"1.0".equals(event.path("schemaVersion").textValue())) {
            throw new IllegalArgumentException("Invalid telemetry envelope or vehicle key for " + id);
        }

        MeasurementOrder order = new MeasurementOrder(timestamp(event, "measuredAt"), timestamp(event, "publishedAt"), id);
        JsonNode payload = event.path("payload");
        validatePayload(type, payload);
        // Skipped, not thrown: a throw would block the partition, and a far-future timestamp would make every later
        // real reading look stale. Not recorded in processed_events, so a corrected re-send is still applied.
        Instant limit = clock.instant().plus(MAX_FUTURE_SKEW);
        if (order.measuredAt().isAfter(limit) || order.publishedAt().isAfter(limit)) {
            log.warn("Skipped telemetry {} for {}: timestamp is more than {} ahead of the clock",
                    id, vehicleId, MAX_FUTURE_SKEW);
            return;
        }

        String fingerprint = fingerprint(value);
        // Cheap replay check first: an already-applied event never needs the vehicle row.
        if (isDuplicate(id, fingerprint)) return;

        fleet.limitLockWait();
        Vehicle v = vehicles.findForUpdate(vehicleId).orElse(null);
        if (v == null) {
            // The reading can overtake the registration transaction. Do NOT mark it processed:
            // fail so the listener retries it (and rolls this transaction back), until the grace
            // window passes. After that it is dropped, so a never-registered vehicle cannot block the partition.
            if (order.publishedAt().plusSeconds(unknownVehicleGraceSeconds).isAfter(clock.instant())) {
                throw new UnknownVehicleException(vehicleId, id);
            }
            log.warn("Discarded telemetry {} for unregistered vehicle {} after {}s", id, vehicleId, unknownVehicleGraceSeconds);
            return;
        }

        // The vehicle row lock is held, so concurrent deliveries of the same event are serialized here.
        if (jdbc.update("""
                insert into processed_events (event_id, fingerprint) values (?, ?)
                on conflict (event_id) do nothing
                """, id, fingerprint) == 0) {
            isDuplicate(id, fingerprint);
            return;
        }

        try (MDC.MDCCloseable ignored = MDC.putCloseable(CorrelationIdFilter.MDC_KEY, correlationId)) {
            apply(v, type, order, payload);
        }
    }

    /**
     * True if the event was already processed. The same id with different content is a poison record.
     * Rows written before V3 have no fingerprint (stored as ''): they count as processed.
     */
    private boolean isDuplicate(String id, String fingerprint) {
        String previous = jdbc.query("select coalesce(fingerprint, '') from processed_events where event_id = ?",
                (rs, row) -> rs.getString(1), id).stream().findFirst().orElse(null);
        if (previous == null) return false;
        if (!previous.isEmpty() && !previous.equals(fingerprint)) {
            throw new IllegalArgumentException("Conflicting content for telemetry event " + id);
        }
        return true;
    }

    private void apply(Vehicle v, String type, MeasurementOrder order, JsonNode payload) {
        Instant now = clock.instant();
        boolean applied;
        switch (type) {
            case BATTERY -> {
                applied = v.updateBattery(payload.path("batteryPercent").intValue(), order, now);
                if (applied) maintenance.applyBattery(v, now);
            }
            case LOCATION -> {
                double lat = payload.path("latitude").doubleValue();
                double lon = payload.path("longitude").doubleValue();
                String oldZone = v.getZoneId();
                applied = v.updateLocation(lat, lon, zones.zoneIdFor(lat, lon), order, now);
                if (applied && !Objects.equals(oldZone, v.getZoneId())) {
                    fleet.emit(Topics.FLEET_VEHICLE, "VehicleStateUpdated", v, now, Map.of());
                }
            }
            case FAULT -> {
                applied = v.acceptFault(order);
                if (applied) maintenance.open(v, MaintenanceService.Reason.FAULT, payload.path("faultCode").textValue(),
                        payload.path("description").textValue(), now);
            }
            default -> throw new IllegalArgumentException("Unsupported telemetry event " + type);
        }
        if (applied) v.noteTelemetry(order.measuredAt(), now);
    }

    private JsonNode parse(String value) {
        try {
            JsonNode event = value == null ? null : json.readTree(value);
            if (event != null && event.isObject()) return event;
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Telemetry record must contain a JSON object", e);
        }
        throw new IllegalArgumentException("Telemetry record must contain a JSON object");
    }

    private static String requiredText(JsonNode node, String field) {
        String result = node.path(field).textValue();
        if (result == null || result.isBlank()) throw new IllegalArgumentException("Missing telemetry " + field);
        return result;
    }

    private static Instant timestamp(JsonNode event, String field) {
        String value = requiredText(event, field);
        if (!value.matches("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,9})?Z$")) {
            throw new IllegalArgumentException(field + " must be a UTC timestamp");
        }
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Invalid telemetry " + field, e);
        }
    }

    // Required fields and their types are checked strictly. Unknown envelope or payload fields are ignored,
    // so the producer can add optional fields without breaking this consumer (backward-compatible v1 rule).
    private static void validatePayload(String type, JsonNode payload) {
        if (!payload.isObject()) throw new IllegalArgumentException("Invalid telemetry payload");
        if (BATTERY.equals(type)) {
            JsonNode battery = payload.path("batteryPercent");
            if (!battery.isIntegralNumber() || !battery.canConvertToInt()
                    || battery.intValue() < 0 || battery.intValue() > 100) {
                throw new IllegalArgumentException("Invalid telemetry battery percentage");
            }
        } else if (LOCATION.equals(type)) {
            if (!coordinate(payload.path("latitude"), 90) || !coordinate(payload.path("longitude"), 180)) {
                throw new IllegalArgumentException("Invalid telemetry location");
            }
        } else {
            String fault = requiredText(payload, "faultCode");
            JsonNode description = payload.path("description");
            if (fault.length() > 50
                    || (!description.isMissingNode() && (!description.isTextual() || description.textValue().isBlank()
                    || description.textValue().length() > 500))) {
                throw new IllegalArgumentException("Invalid telemetry fault");
            }
        }
    }

    private static boolean coordinate(JsonNode value, int max) {
        return value.isNumber() && Double.isFinite(value.doubleValue()) && Math.abs(value.doubleValue()) <= max;
    }

    private static String fingerprint(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
