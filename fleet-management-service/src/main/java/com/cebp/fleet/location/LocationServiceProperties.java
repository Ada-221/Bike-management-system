package com.cebp.fleet.location;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * How fleet-management-service talks to location-service (prefix fleet.location-service). An empty
 * {@code baseUrl} disables the integration: zones are then unknown and /vehicles/nearby uses the local database.
 */
@ConfigurationProperties(prefix = "fleet.location-service")
public record LocationServiceProperties(
        @DefaultValue("http://localhost:8084/api/v1") String baseUrl,
        @DefaultValue("500") long connectTimeoutMs,
        @DefaultValue("1000") long requestTimeoutMs,
        /** Consecutive failures before calls are skipped for {@code breakerOpenSeconds}. */
        @DefaultValue("3") int breakerFailures,
        @DefaultValue("15") long breakerOpenSeconds) {

    public boolean enabled() {
        return baseUrl != null && !baseUrl.isBlank();
    }
}
