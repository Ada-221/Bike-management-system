package com.cebp.fleet.location;

import com.cebp.fleet.common.CircuitBreaker;
import com.cebp.fleet.zone.Zone;
import com.cebp.fleet.zone.ZoneSourceException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * HTTP client for location-service (zones and nearby candidates) with a short timeout and a small circuit breaker, so a slow or dead location
 * service costs at most one timeout per failure burst and never blocks fleet operations for long.
 */
@Component
public class LocationServiceClient {
    private final LocationServiceProperties properties;
    private final ObjectMapper json;
    private final HttpClient http;
    private final CircuitBreaker breaker;

    public LocationServiceClient(LocationServiceProperties properties, ObjectMapper json) {
        this.properties = properties;
        this.json = json;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(properties.connectTimeoutMs())).build();
        this.breaker = new CircuitBreaker(properties.breakerFailures(), properties.breakerOpenSeconds() * 1_000L,
                () -> System.nanoTime() / 1_000_000);
    }

    /** The zone list owned by location-service (GET /zones). */
    public List<Zone> zones() {
        JsonNode body = get("/zones");
        if (!body.isArray()) throw new ZoneSourceException("location-service /zones did not return an array");
        List<Zone> zones = new ArrayList<>();
        for (JsonNode z : body) {
            zones.add(new Zone(z.path("id").asText(), z.path("name").asText(), z.path("centerLatitude").asDouble(),
                    z.path("centerLongitude").asDouble(), z.path("radiusMeters").asInt()));
        }
        return zones;
    }

    /**
     * Candidates near a point, closest first, or empty when the integration is disabled or the call failed
     * (the caller then falls back to the local database).
     */
    public Optional<List<NearbyCandidate>> nearby(double lat, double lon, int radiusMeters, int limit) {
        if (!properties.enabled()) return Optional.empty();
        try {
            JsonNode body = get("/locations/nearby?lat=" + lat + "&lon=" + lon + "&radiusMeters=" + radiusMeters
                    + "&limit=" + limit);
            if (!body.isArray()) return Optional.empty();
            List<NearbyCandidate> result = new ArrayList<>();
            for (JsonNode n : body) {
                result.add(new NearbyCandidate(n.path("vehicleId").asText(), n.path("distanceMeters").asDouble()));
            }
            return Optional.of(result);
        } catch (ZoneSourceException e) {
            return Optional.empty();
        }
    }

    private JsonNode get(String path) {
        if (!properties.enabled()) throw new ZoneSourceException("location-service integration is disabled");
        if (!breaker.allowRequest()) throw new ZoneSourceException("location-service circuit breaker is open");
        String base = properties.baseUrl().endsWith("/")
                ? properties.baseUrl().substring(0, properties.baseUrl().length() - 1) : properties.baseUrl();
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(base + path))
                    .timeout(Duration.ofMillis(properties.requestTimeoutMs()))
                    .header("Accept", "application/json").GET().build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                throw new IOException("location-service answered HTTP " + response.statusCode());
            }
            JsonNode body = json.readTree(response.body());
            breaker.onSuccess();
            return body;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            breaker.onFailure();
            throw new ZoneSourceException("Interrupted while calling location-service", e);
        } catch (IOException | RuntimeException e) {
            breaker.onFailure();
            throw new ZoneSourceException("location-service call failed: " + e.getMessage(), e);
        }
    }

}
