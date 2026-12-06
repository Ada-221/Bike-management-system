package com.cebp.location.location;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Business constants (prefix "location"). */
@ConfigurationProperties(prefix = "location")
public record LocationProperties(
        @DefaultValue("100") int listDefaultLimit,
        @DefaultValue("500") int listMaxLimit,
        @DefaultValue("15") int sseHeartbeatSeconds,
        @DefaultValue("1000") int nearbyDefaultRadiusMeters,
        @DefaultValue("5000") int nearbyMaxRadiusMeters,
        @DefaultValue("100") int nearbyDefaultLimit,
        @DefaultValue("500") int nearbyMaxLimit) {
}
