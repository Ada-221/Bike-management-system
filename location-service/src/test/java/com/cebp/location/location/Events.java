package com.cebp.location.location;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** Builds event JSON exactly as the producers publish it (9 top-level fields). */
final class Events {
    private static final ObjectMapper JSON = new ObjectMapper();

    private Events() {
    }

    static String telemetryLocation(String eventId, String vehicleId, Instant measuredAt, Instant publishedAt,
                                    double lat, double lon) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("eventId", eventId);
        event.put("eventType", "VehicleLocationUpdated");
        event.put("schemaVersion", "1.0");
        event.put("vehicleId", vehicleId);
        event.put("measuredAt", measuredAt.toString());
        event.put("publishedAt", publishedAt.toString());
        event.put("correlationId", "corr_test");
        event.put("producer", "telemetry-ingestion-service");
        event.put("payload", Map.of("latitude", lat, "longitude", lon));
        return write(event);
    }

    static String registered(String eventId, String vehicleId, Instant publishedAt, double lat, double lon,
                             Instant locationMeasuredAt) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", "AVAILABLE");
        payload.put("zoneId", null);
        payload.put("batteryPercent", 90);
        payload.put("latitude", lat);
        payload.put("longitude", lon);
        payload.put("batteryMeasuredAt", locationMeasuredAt.toString());
        payload.put("locationMeasuredAt", locationMeasuredAt.toString());
        return write(fleetEvent(eventId, "VehicleRegistered", vehicleId, publishedAt, payload));
    }

    /** locationMeasuredAt == null models a return that did not replace the stored location. */
    static String rentalEnded(String eventId, String vehicleId, Instant publishedAt, double lat, double lon,
                              Instant locationMeasuredAt) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", "AVAILABLE");
        payload.put("zoneId", null);
        payload.put("rentalId", "rnt_0001");
        payload.put("riderId", "rider_1");
        payload.put("startedAt", publishedAt.minusSeconds(600).toString());
        payload.put("endedAt", publishedAt.toString());
        payload.put("durationSeconds", 600);
        payload.put("endLatitude", lat);
        payload.put("endLongitude", lon);
        payload.put("endBatteryPercent", 70);
        if (locationMeasuredAt != null) payload.put("locationMeasuredAt", locationMeasuredAt.toString());
        return write(fleetEvent(eventId, "RentalEnded", vehicleId, publishedAt, payload));
    }

    static String stateUpdated(String eventId, String vehicleId, Instant publishedAt) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", "RENTED");
        payload.put("zoneId", null);
        return write(fleetEvent(eventId, "VehicleStateUpdated", vehicleId, publishedAt, payload));
    }

    static Map<String, Object> fleetEvent(String eventId, String type, String vehicleId, Instant publishedAt,
                                          Map<String, Object> payload) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("eventId", eventId);
        event.put("eventType", type);
        event.put("schemaVersion", "1.0");
        event.put("vehicleId", vehicleId);
        event.put("publishedAt", publishedAt.toString());
        event.put("correlationId", "corr_test");
        event.put("producer", "fleet-management-service");
        event.put("stateRevision", 1);
        event.put("payload", payload);
        return event;
    }

    static String write(Map<String, Object> event) {
        try {
            return JSON.writeValueAsString(event);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
