package com.cebp.rider.data

import com.cebp.rider.model.GeoPoint
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Search settings shared by the list and the map. */
object RiderLocation {
    /**
     * Centre of the demo zone "City Center" (zone_001), where the demo vehicles are. Used by tests
     * and by the in-memory demo data; the app itself searches from GPS or a chosen area.
     */
    val DEMO_POSITION = GeoPoint(latitude = 48.2100, longitude = 16.3600)

    /** The Week 2-3 name of [DEMO_POSITION], still used by the integration test LiveFleetFaultTest on main. */
    @Deprecated("The app now uses GPS or a chosen area.", ReplaceWith("DEMO_POSITION"))
    val current: GeoPoint get() = DEMO_POSITION

    /** Search radius choices offered to the rider. The contract allows up to 5000 m. */
    val radiusOptionsMeters = listOf(500, 1000, 2000, 5000)

    /** The contract's default radius for `GET /vehicles/nearby`. */
    const val DEFAULT_RADIUS_METERS = 1000
}

/** Straight-line (Haversine) distance in meters, as the backend computes `distanceMeters`. */
internal fun GeoPoint.distanceMetersTo(other: GeoPoint): Int {
    val earthRadiusMeters = 6_371_000.0
    val dLat = Math.toRadians(other.latitude - latitude)
    val dLon = Math.toRadians(other.longitude - longitude)
    val a = sin(dLat / 2).pow(2) +
        cos(Math.toRadians(latitude)) * cos(Math.toRadians(other.latitude)) * sin(dLon / 2).pow(2)
    return (2 * earthRadiusMeters * asin(sqrt(a))).toInt()
}
