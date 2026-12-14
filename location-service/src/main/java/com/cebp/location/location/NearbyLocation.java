package com.cebp.location.location;

import java.time.Instant;

/** A registered vehicle inside a search radius. Status and battery are NOT known here: fleet owns them. */
public record NearbyLocation(
        String vehicleId,
        double latitude,
        double longitude,
        /** Haversine distance from the search point, in meters. */
        double distanceMeters,
        Instant measuredAt) {
}
