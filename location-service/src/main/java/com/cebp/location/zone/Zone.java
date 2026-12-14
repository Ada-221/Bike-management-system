package com.cebp.location.zone;

/** A named circular area (the Zone schema of fleet-api.yaml; field names are part of the contract). */
public record Zone(String id, String name, double centerLatitude, double centerLongitude, int radiusMeters) {
}
