package com.cebp.rider.ui.location

import com.cebp.rider.data.DeviceLocation
import com.cebp.rider.data.FakeRiderRepository
import com.cebp.rider.model.GeoPoint
import com.cebp.rider.model.Rental
import com.cebp.rider.model.RentalStatus
import com.cebp.rider.model.Vehicle
import com.cebp.rider.model.VehicleStatus
import com.cebp.rider.model.VehicleType
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RiderPositionStateTest {

    private val southStation = FakeRiderRepository.ZONES.single { it.id == "zone_002" }
    private val gps = GeoPoint(48.2001, 16.3702)

    private val rental = Rental(
        id = "rnt_001", vehicleId = "veh_001", riderId = "rider-1", status = RentalStatus.ACTIVE,
        startedAt = Instant.parse("2026-12-12T10:00:00Z"), startLatitude = 48.2102, startLongitude = 16.3598,
        startBatteryPercent = 92,
    )
    private val vehicle = Vehicle(
        id = "veh_001", label = "EB-001", type = VehicleType.E_BIKE, status = VehicleStatus.RENTED,
        batteryPercent = 88, latitude = 48.2050, longitude = 16.3650, rentable = false,
    )

    @Test
    fun `my location has no search point until GPS knows the position`() {
        val state = RiderPositionState(LocationChoice.MyLocation)

        listOf(DeviceLocation.Searching, DeviceLocation.PermissionNeeded, DeviceLocation.Off).forEach {
            state.device = it
            assertNull(state.searchPoint)
        }
        state.device = DeviceLocation.Known(gps)
        assertEquals(gps, state.searchPoint)
        assertEquals(gps, state.gpsPoint)
    }

    @Test
    fun `a chosen area searches from its centre and hides the GPS dot`() {
        val state = RiderPositionState(LocationChoice.Area(southStation))
        state.device = DeviceLocation.Known(gps)

        assertEquals(southStation.center, state.searchPoint)
        assertNull(state.gpsPoint)
    }

    @Test
    fun `a return uses GPS, then the vehicle's position, then where the ride started`() {
        val state = RiderPositionState(LocationChoice.MyLocation)
        state.device = DeviceLocation.Known(gps)
        assertEquals(gps, state.returnPoint(rental, vehicle))

        state.device = DeviceLocation.PermissionNeeded
        assertEquals(GeoPoint(48.2050, 16.3650), state.returnPoint(rental, vehicle))

        assertEquals(GeoPoint(48.2102, 16.3598), state.returnPoint(rental, vehicle = null))
    }

    @Test
    fun `with an area chosen the return does not use an old GPS position`() {
        val state = RiderPositionState(LocationChoice.Area(southStation))
        state.device = DeviceLocation.Known(gps)

        assertEquals(GeoPoint(48.2050, 16.3650), state.returnPoint(rental, vehicle))
    }
}
