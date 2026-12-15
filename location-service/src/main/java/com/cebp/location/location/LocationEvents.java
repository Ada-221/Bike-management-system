package com.cebp.location.location;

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
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Turns fleet.vehicle / fleet.rental events into the latest-position table.
 * Handles VehicleRegistered, VehicleLocationUpdated and RentalEnded; every other event type is ignored.
 * Safe for duplicate delivery: an event id is applied once, and the same id with different content is rejected.
 */
@Service
public class LocationEvents {
    private static final Logger log = LoggerFactory.getLogger(LocationEvents.class);
    /** A telemetry reading stamped further ahead of the clock than this is skipped (see FleetTelemetry). */
    private static final Duration MAX_FUTURE_SKEW = Duration.ofMinutes(5);
    private static final String REGISTERED = "VehicleRegistered";
    private static final String LOCATION = "VehicleLocationUpdated";
    private static final String RENTAL_ENDED = "RentalEnded";
    private static final Set<String> SUPPORTED = Set.of(REGISTERED, LOCATION, RENTAL_ENDED);
    private static final String TELEMETRY_PRODUCER = "telemetry-ingestion-service";
    private static final String FLEET_PRODUCER = "fleet-management-service";

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final LocationStore store;
    private final Clock clock;

    public LocationEvents(JdbcTemplate jdbc, ObjectMapper json, LocationStore store, Clock clock) {
        this.jdbc = jdbc;
        this.json = json;
        this.store = store;
        this.clock = clock;
    }

    /**
     * @throws IllegalArgumentException for a malformed or contradictory record. The Kafka listener retries it
     *         like the fleet service does (retry/dead-letter policy is still an open team decision).
     */
    @Transactional
    public void consume(String key, String value) {
        JsonNode event = parse(value);
        String type = requiredText(event, "eventType");
        if (!SUPPORTED.contains(type)) return;

        String id = requiredText(event, "eventId");
        String vehicleId = requiredText(event, "vehicleId");
        requiredText(event, "correlationId");
        String expectedProducer = LOCATION.equals(type) ? TELEMETRY_PRODUCER : FLEET_PRODUCER;
        if (event.size() != 9 || !id.matches("^evt_[A-Za-z0-9_-]+$")
                || !vehicleId.matches("^veh_[A-Za-z0-9_-]+$") || !vehicleId.equals(key)
                || !expectedProducer.equals(event.path("producer").textValue())
                || !"1.0".equals(event.path("schemaVersion").textValue())) {
            throw new IllegalArgumentException("Invalid event envelope or vehicle key for " + id);
        }

        Instant publishedAt = timestamp(event, "publishedAt");
        JsonNode payload = event.path("payload");
        if (!payload.isObject()) throw new IllegalArgumentException("Invalid payload for " + id);

        // Work out what to apply before touching the database, so a malformed record changes nothing.
        Reading reading = switch (type) {
            case LOCATION -> new Reading(coordinate(payload, "latitude", 90), coordinate(payload, "longitude", 180),
                    new MeasurementOrder(timestamp(event, "measuredAt"), publishedAt, id), "TELEMETRY");
            case RENTAL_ENDED -> rentalEnd(payload, publishedAt, id);
            default -> registration(payload, id);
        };

        // Telemetry stamped too far ahead is skipped, not thrown, so one bad clock cannot block the partition.
        if (LOCATION.equals(type)) {
            Instant limit = clock.instant().plus(MAX_FUTURE_SKEW);
            if (publishedAt.isAfter(limit) || reading.order().measuredAt().isAfter(limit)) {
                log.warn("Skipped location event {} for {}: timestamp is more than {} ahead of the clock",
                        id, vehicleId, MAX_FUTURE_SKEW);
                return;
            }
        }

        String fingerprint = fingerprint(value);
        if (isDuplicate(id, fingerprint)) return;
        if (jdbc.update("""
                insert into processed_events (event_id, fingerprint) values (?, ?)
                on conflict (event_id) do nothing
                """, id, fingerprint) == 0) {
            isDuplicate(id, fingerprint);   // concurrent delivery of the same event: the other one applies it
            return;
        }

        Instant now = clock.instant();
        if (reading == null) return;   // e.g. a return that did not replace the stored location
        if (REGISTERED.equals(type)) {
            store.register(vehicleId, reading.latitude(), reading.longitude(), reading.order().measuredAt(), now);
        } else {
            store.applyReading(vehicleId, reading.latitude(), reading.longitude(), reading.order(), reading.source(), now);
        }
    }

    private record Reading(double latitude, double longitude, MeasurementOrder order, String source) {}

    /** The fleet only publishes locationMeasuredAt when the return replaced its stored location. */
    private Reading rentalEnd(JsonNode payload, Instant publishedAt, String eventId) {
        double lat = coordinate(payload, "endLatitude", 90);
        double lon = coordinate(payload, "endLongitude", 180);
        if (payload.path("locationMeasuredAt").isMissingNode()) return null;
        return new Reading(lat, lon, new MeasurementOrder(timestamp(payload, "locationMeasuredAt"), publishedAt, eventId),
                "RETURN");
    }

    /** The registration position is a baseline: it is ordered by locationMeasuredAt and loses ties. */
    private Reading registration(JsonNode payload, String eventId) {
        Instant baseline = timestamp(payload, "locationMeasuredAt");
        return new Reading(coordinate(payload, "latitude", 90), coordinate(payload, "longitude", 180),
                new MeasurementOrder(baseline, baseline, eventId), "REGISTRATION");
    }

    /** True if already processed. The same id with different content is a poison record. */
    private boolean isDuplicate(String id, String fingerprint) {
        String previous = jdbc.query("select fingerprint from processed_events where event_id = ?",
                (rs, row) -> rs.getString(1), id).stream().findFirst().orElse(null);
        if (previous == null) return false;
        if (!previous.equals(fingerprint)) {
            throw new IllegalArgumentException("Conflicting content for event " + id);
        }
        return true;
    }

    private JsonNode parse(String value) {
        try {
            JsonNode event = value == null ? null : json.readTree(value);
            if (event != null && event.isObject()) return event;
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Record must contain a JSON object", e);
        }
        throw new IllegalArgumentException("Record must contain a JSON object");
    }

    private static String requiredText(JsonNode node, String field) {
        String result = node.path(field).textValue();
        if (result == null || result.isBlank()) throw new IllegalArgumentException("Missing " + field);
        return result;
    }

    private static double coordinate(JsonNode payload, String field, int max) {
        JsonNode value = payload.path(field);
        if (!value.isNumber() || !Double.isFinite(value.doubleValue()) || Math.abs(value.doubleValue()) > max) {
            throw new IllegalArgumentException("Invalid " + field);
        }
        return value.doubleValue();
    }

    private static Instant timestamp(JsonNode node, String field) {
        String value = requiredText(node, field);
        if (!value.matches("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,9})?Z$")) {
            throw new IllegalArgumentException(field + " must be a UTC timestamp");
        }
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Invalid " + field, e);
        }
    }

    private static String fingerprint(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
