package com.cebp.rider.ui.map

import com.cebp.rider.model.GeoPoint
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin

private const val EARTH_RADIUS_METERS = 6_371_000.0
private const val EARTH_CIRCUMFERENCE_METERS = 40_075_016.686

/** MapLibre draws the whole world 512 dp wide at zoom 0. */
private const val WORLD_SIZE_AT_ZOOM_0_DP = 512.0

/**
 * A circle of [radiusMeters] around [center] as a closed ring of points (first point repeated at
 * the end), for drawing zones and the search radius. Accurate enough for a few kilometres.
 */
internal fun circleRing(center: GeoPoint, radiusMeters: Double, points: Int = 64): List<GeoPoint> {
    val angularDistance = radiusMeters / EARTH_RADIUS_METERS
    val lat1 = Math.toRadians(center.latitude)
    val lon1 = Math.toRadians(center.longitude)
    val ring = (0 until points).map { i ->
        val bearing = 2 * PI * i / points
        val lat2 = asin(sin(lat1) * cos(angularDistance) + cos(lat1) * sin(angularDistance) * cos(bearing))
        val lon2 = lon1 + atan2(
            sin(bearing) * sin(angularDistance) * cos(lat1),
            cos(angularDistance) - sin(lat1) * sin(lat2),
        )
        GeoPoint(Math.toDegrees(lat2), Math.toDegrees(lon2))
    }
    return ring + ring.first()
}

/**
 * The zoom level at which a circle of [radiusMeters] around [latitude] fits in [viewportDp]
 * (the map's smaller side), with a small margin.
 */
internal fun zoomToFit(radiusMeters: Int, latitude: Double, viewportDp: Double): Double {
    val metersAcross = 2.4 * radiusMeters
    val metersPerDpAtZoom0 = EARTH_CIRCUMFERENCE_METERS * cos(Math.toRadians(latitude)) / WORLD_SIZE_AT_ZOOM_0_DP
    val zoom = ln(metersPerDpAtZoom0 * viewportDp / metersAcross) / ln(2.0)
    return zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
}

internal const val MIN_ZOOM = 3.0
internal const val MAX_ZOOM = 19.0
