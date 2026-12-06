package com.cebp.fleet.vehicle;

/**
 * A telemetry event refers to a vehicle that is not registered (yet). Thrown so the Kafka listener
 * retries the record instead of losing a reading that arrived before the registration committed.
 */
class UnknownVehicleException extends RuntimeException {
    UnknownVehicleException(String vehicleId, String eventId) {
        super("Vehicle " + vehicleId + " is not registered yet (telemetry event " + eventId + ")");
    }
}
