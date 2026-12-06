package com.cebp.location.location;

import java.time.Instant;

/** Latest known position of a registered vehicle (the Location schema of the location service). */
public record VehicleLocation(
        String vehicleId,
        double latitude,
        double longitude,
        /** When the position was measured. */
        Instant measuredAt,
        /** REGISTRATION (baseline), TELEMETRY (a location reading) or RETURN (end of a rental). */
        String source,
        /** When this service last changed the row. */
        Instant updatedAt) {
}
