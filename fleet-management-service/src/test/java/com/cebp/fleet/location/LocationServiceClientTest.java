package com.cebp.fleet.location;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cebp.fleet.zone.Zone;
import com.cebp.fleet.zone.ZoneSourceException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Talks to a throwaway local HTTP server that plays location-service. No Docker needed. */
class LocationServiceClientTest {
    private HttpServer server;
    private final AtomicInteger hits = new AtomicInteger();
    private final AtomicReference<String> lastQuery = new AtomicReference<>();
    private volatile int status = 200;
    private volatile long delayMs;
    private volatile String body = "[]";

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1", exchange -> {
            hits.incrementAndGet();
            lastQuery.set(exchange.getRequestURI().toString());
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            try {
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch (IOException ignored) {
                // the client gave up (timeout test)
            } finally {
                exchange.close();
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private LocationServiceClient client(int breakerFailures, long timeoutMs) {
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1";
        return new LocationServiceClient(new LocationServiceProperties(url, 300, timeoutMs, breakerFailures, 60),
                new ObjectMapper());
    }

    @Test
    void readsTheZoneList() {
        body = "[{\"id\":\"zone_001\",\"name\":\"City Center\",\"centerLatitude\":48.21,"
                + "\"centerLongitude\":16.36,\"radiusMeters\":800}]";
        List<Zone> zones = client(3, 1000).zones();
        assertThat(zones).hasSize(1);
        assertThat(zones.get(0).getId()).isEqualTo("zone_001");
        assertThat(zones.get(0).getName()).isEqualTo("City Center");
        assertThat(zones.get(0).getRadiusMeters()).isEqualTo(800);
        assertThat(lastQuery.get()).isEqualTo("/api/v1/zones");
    }

    @Test
    void readsNearbyCandidatesAndSendsTheSearchParameters() {
        body = "[{\"vehicleId\":\"veh_001\",\"latitude\":48.2,\"longitude\":16.3,\"distanceMeters\":12.5,"
                + "\"measuredAt\":\"2026-11-10T09:00:00Z\"},{\"vehicleId\":\"veh_002\",\"distanceMeters\":40}]";
        Optional<List<NearbyCandidate>> result = client(3, 1000).nearby(48.21, 16.36, 750, 500);
        assertThat(result).isPresent();
        assertThat(result.get()).containsExactly(new NearbyCandidate("veh_001", 12.5),
                new NearbyCandidate("veh_002", 40.0));
        assertThat(lastQuery.get()).isEqualTo("/api/v1/locations/nearby?lat=48.21&lon=16.36&radiusMeters=750&limit=500");
    }

    @Test
    void emptyBaseUrlDisablesTheIntegration() {
        LocationServiceClient disabled = new LocationServiceClient(
                new LocationServiceProperties("", 300, 1000, 3, 60), new ObjectMapper());
        assertThat(disabled.nearby(1, 1, 100, 10)).isEmpty();
        assertThatThrownBy(disabled::zones).isInstanceOf(ZoneSourceException.class);
        assertThat(hits).hasValue(0);
    }

    @Test
    void serverErrorMeansNoCandidatesSoFleetFallsBackToItsOwnDatabase() {
        status = 500;
        assertThat(client(3, 1000).nearby(1, 1, 100, 10)).isEmpty();
        assertThatThrownBy(() -> client(3, 1000).zones()).isInstanceOf(ZoneSourceException.class);
    }

    @Test
    void slowServerIsCutOffByTheRequestTimeout() {
        delayMs = 1500;
        long started = System.nanoTime();
        assertThat(client(3, 200).nearby(1, 1, 100, 10)).isEmpty();
        assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(1200);
    }

    @Test
    void breakerStopsCallingAFailingServiceAndLetsOneTrialThroughLater() {
        status = 500;
        LocationServiceClient client = client(2, 1000);
        client.nearby(1, 1, 100, 10);
        client.nearby(1, 1, 100, 10);
        assertThat(hits).hasValue(2);

        for (int i = 0; i < 5; i++) assertThat(client.nearby(1, 1, 100, 10)).isEmpty();
        assertThat(hits).hasValue(2);                      // open: nothing reaches the server
        assertThatThrownBy(client::zones).isInstanceOf(ZoneSourceException.class)
                .hasMessageContaining("circuit breaker");
    }
}
