package com.cebp.fleet.location;

/** A vehicle the location service believes is within the search radius, with its distance in meters. */
public record NearbyCandidate(String vehicleId, double distanceMeters) {
}
