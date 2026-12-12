package com.cebp.rider

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.cebp.rider.data.ErrorCodes
import com.cebp.rider.data.RiderException
import com.cebp.rider.data.remote.HttpRiderRepository
import com.cebp.rider.model.GeoPoint
import com.cebp.rider.model.Rental
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Week 4: rental conflicts and unavailable vehicles against the real fleet backend, through the
 * app's own HTTP client. Runs only when the build points at a backend (`rider.backendUrl`) and it
 * is reachable; otherwise every test is skipped. Each test registers its own vehicles away from
 * the demo areas, and takes them out of service at the end, so the demo list stays clean.
 */
@RunWith(AndroidJUnit4::class)
class LiveRentalConflictTest {

    private val baseUrl = BuildConfig.BACKEND_URL
    private val ridersToReturn = mutableListOf<Pair<HttpRiderRepository, Rental>>()
    private val registered = mutableListOf<String>()

    /**
     * A spot about 10 km from the demo zones, different for each run so runs do not mix. The
     * vehicles there are outside every zone and never show up near City Center or South Station.
     */
    private val spot = GeoPoint(48.3000 + Math.random() * 0.01, 16.5000 + Math.random() * 0.01)

    @Before
    fun backendIsReachable() {
        assumeTrue("Needs rider.backendUrl", baseUrl.isNotBlank())
        val reachable = runCatching {
            (URL(baseUrl.trimEnd('/') + "/health").openConnection() as HttpURLConnection).run {
                connectTimeout = 3_000
                readTimeout = 3_000
                responseCode == 200
            }
        }.getOrDefault(false)
        assumeTrue("Backend at $baseUrl is not running", reachable)
    }

    @After
    fun cleanUp() = runBlocking {
        ridersToReturn.forEach { (rider, rental) -> runCatching { rider.endRental(rental.id, spot) } }
        // There is no delete endpoint; a maintenance record keeps the test vehicles out of every list.
        registered.forEach { id ->
            runCatching { post("vehicles/$id/maintenance", JSONObject().put("reason", "MANUAL").put("description", "Rider app test vehicle")) }
        }
    }

    private fun newRider() = HttpRiderRepository.create(baseUrl, "rider-live-" + UUID.randomUUID())

    private fun registerVehicle(battery: Int = 80): String {
        val label = "LIVE-" + UUID.randomUUID().toString().take(8)
        val body = JSONObject().put("label", label).put("type", "E_SCOOTER").put("batteryPercent", battery)
            .put("latitude", spot.latitude).put("longitude", spot.longitude)
        return post("vehicles", body).getString("id").also { registered += it }
    }

    private fun post(path: String, body: JSONObject): JSONObject {
        val connection = URL(baseUrl.trimEnd('/') + "/" + path).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(body.toString().toByteArray()) }
            assertEquals(201, connection.responseCode)
            return JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun codeOf(block: suspend () -> Unit): String? =
        (runCatching { block() }.exceptionOrNull() as? RiderException.Rejected)?.code

    @Test
    fun tenRidersTappingAtOnceGetOneRideAndNineClearRefusals() = runBlocking {
        val vehicleId = registerVehicle()
        val riders = List(10) { newRider() }

        val results = riders.map { rider ->
            async(Dispatchers.IO) {
                rider to runCatching { rider.startRental(vehicleId, UUID.randomUUID().toString()) }
            }
        }.awaitAll()

        val winners = results.filter { it.second.isSuccess }
        assertEquals("exactly one rider gets the vehicle", 1, winners.size)
        winners.forEach { (rider, result) -> ridersToReturn += rider to result.getOrThrow() }
        val refusals = results.mapNotNull { (it.second.exceptionOrNull() as? RiderException.Rejected)?.code }
        assertEquals("every other rider gets a business refusal, not an error", 9, refusals.size)
        assertTrue(refusals.toString(), refusals.all { it == ErrorCodes.VEHICLE_NOT_AVAILABLE })
    }

    @Test
    fun aDoubleSubmitWithTheSameKeyCreatesOneRental() = runBlocking {
        val vehicleId = registerVehicle()
        val rider = newRider()
        val key = UUID.randomUUID().toString()

        val rentals = List(2) { async(Dispatchers.IO) { rider.startRental(vehicleId, key) } }.awaitAll()

        ridersToReturn += rider to rentals[0]
        assertEquals(rentals[0].id, rentals[1].id)
        assertEquals(rentals[0].id, rider.getActiveRental()?.id)
    }

    @Test
    fun aRentedVehicleIsRefusedAndLeavesNearby() = runBlocking {
        val vehicleId = registerVehicle()
        val first = newRider()
        assertTrue(first.getNearbyVehicles(spot, 500).any { it.id == vehicleId })
        ridersToReturn += first to first.startRental(vehicleId, UUID.randomUUID().toString())

        val second = newRider()
        assertEquals(
            ErrorCodes.VEHICLE_NOT_AVAILABLE,
            codeOf { second.startRental(vehicleId, UUID.randomUUID().toString()) },
        )
        assertTrue(second.getNearbyVehicles(spot, 500).none { it.id == vehicleId })
    }

    @Test
    fun aLowBatteryVehicleIsNeverListedAndCannotBeRented() = runBlocking {
        val vehicleId = registerVehicle(battery = 10)
        val rider = newRider()

        assertTrue(rider.getNearbyVehicles(spot, 500).none { it.id == vehicleId })
        // The backend parks it in maintenance, so the status check refuses it first.
        assertEquals(
            ErrorCodes.VEHICLE_NOT_AVAILABLE,
            codeOf { rider.startRental(vehicleId, UUID.randomUUID().toString()) },
        )
    }

    @Test
    fun anUnknownVehicleIsNotFound() = runBlocking {
        val rider = newRider()

        assertEquals(ErrorCodes.NOT_FOUND, codeOf { rider.startRental("veh_does_not_exist", UUID.randomUUID().toString()) })
        assertEquals(null, rider.getVehicle("veh_does_not_exist"))
    }

    @Test
    fun aRiderWithARideCannotStartASecond() = runBlocking {
        val first = registerVehicle()
        val second = registerVehicle()
        val rider = newRider()
        ridersToReturn += rider to rider.startRental(first, UUID.randomUUID().toString())

        assertEquals(
            ErrorCodes.RIDER_HAS_ACTIVE_RENTAL,
            codeOf { rider.startRental(second, UUID.randomUUID().toString()) },
        )
    }

    @Test
    fun theBackendServesTheDemoZones() = runBlocking {
        val zones = newRider().getZones()

        assertTrue(zones.map { it.id }.containsAll(listOf("zone_001", "zone_002")))
    }
}
