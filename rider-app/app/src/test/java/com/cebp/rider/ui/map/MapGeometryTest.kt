package com.cebp.rider.ui.map

import com.cebp.rider.data.distanceMetersTo
import com.cebp.rider.model.GeoPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MapGeometryTest {

    private val cityCenter = GeoPoint(48.21, 16.36)

    @Test
    fun `a circle is a closed ring with every point at the radius`() {
        val ring = circleRing(cityCenter, 800.0, points = 32)

        assertEquals(33, ring.size)
        assertEquals(ring.first(), ring.last())
        ring.forEach { point ->
            val distance = cityCenter.distanceMetersTo(point)
            assertTrue("$point is $distance m away", distance in 795..805)
        }
    }

    @Test
    fun `a smaller search radius zooms in further`() {
        val zooms = listOf(500, 1000, 2000, 5000).map { zoomToFit(it, cityCenter.latitude, viewportDp = 360.0) }

        assertEquals(zooms.sortedDescending(), zooms)
        // About street level for 1 km, as a rider would expect.
        assertTrue(zooms[1] in 12.5..13.5)
    }

    @Test
    fun `the 1 km circle fits inside the map`() {
        val viewportDp = 360.0
        val zoom = zoomToFit(1000, cityCenter.latitude, viewportDp)
        val metersPerDp = 40_075_016.686 * Math.cos(Math.toRadians(cityCenter.latitude)) / (512 * Math.pow(2.0, zoom))

        assertTrue(2000 / metersPerDp < viewportDp)
    }

    @Test
    fun `zoom stays within the map's limits`() {
        assertEquals(MAX_ZOOM, zoomToFit(1, cityCenter.latitude, 360.0), 0.0)
        assertEquals(MIN_ZOOM, zoomToFit(50_000_000, cityCenter.latitude, 360.0), 0.0)
    }
}
