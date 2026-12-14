package com.cebp.rider

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.cebp.rider.data.DeviceLocation
import com.cebp.rider.data.DeviceLocationSource
import com.cebp.rider.data.FakeRiderRepository
import com.cebp.rider.data.RiderException
import com.cebp.rider.data.RiderLocation
import com.cebp.rider.data.RiderRepository
import com.cebp.rider.model.GeoPoint
import com.cebp.rider.model.Vehicle
import com.cebp.rider.model.Zone
import com.cebp.rider.navigation.RiderApp
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Week 4: GPS position, area selection and the vehicle map. */
@RunWith(AndroidJUnit4::class)
class LocationAndMapTest {

    @get:Rule
    val compose = createComposeRule()

    private val southStation = FakeRiderRepository.ZONES.single { it.id == "zone_002" }

    private fun launch(
        location: DeviceLocationSource,
        repository: RiderRepository = FakeRiderRepository(),
        size: DpSize? = null,
    ) {
        compose.setContent {
            MaterialTheme {
                Box(if (size != null) Modifier.size(size) else Modifier.fillMaxSize()) {
                    RiderApp(repository = repository, locationSource = location)
                }
            }
        }
        compose.waitForIdle()
    }

    private fun gps(state: DeviceLocation) = DeviceLocationSource { MutableStateFlow(state) }

    /** Waits for [text] to appear (the screen may still be loading), then taps it. */
    private fun click(text: String) {
        runCatching {
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
            }
        }
        compose.onNodeWithText(text).performClick()
        compose.waitForIdle()
    }

    private fun assertShown(text: String) {
        runCatching {
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
            }
        }
        compose.onNodeWithText(text).assertIsDisplayed()
    }

    private fun assertGone(text: String) {
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isEmpty()
        }
    }

    private fun assertMapShows(description: String) {
        runCatching {
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodesWithContentDescription(description).fetchSemanticsNodes().isNotEmpty()
            }
        }
        compose.onNodeWithContentDescription(description).assertIsDisplayed()
    }

    // ---------------------------------------------------------------- GPS

    @Test
    fun withoutPermissionTheAppAsksAndAnAreaCanBeChosenInstead() {
        launch(gps(DeviceLocation.PermissionNeeded))

        assertShown("Allow location access to see vehicles around you, or choose an area above.")
        assertShown("Allow location")
        click("City Center")

        assertShown("EB-001")
    }

    @Test
    fun locationTurnedOffIsExplained() {
        launch(gps(DeviceLocation.Off))

        assertShown("Location is turned off on this phone. Turn it on, or choose an area above.")
        assertShown("Turn on location")
    }

    @Test
    fun vehiclesAppearOnceTheFirstGpsPositionArrives() {
        val phone = MutableStateFlow<DeviceLocation>(DeviceLocation.Searching)
        launch(DeviceLocationSource { phone })
        assertShown("Finding your location…")

        phone.value = DeviceLocation.Known(RiderLocation.DEMO_POSITION)

        assertShown("EB-001")
    }

    @Test
    fun walkingFarAwaySearchesAgainFromTheNewPosition() {
        val phone = MutableStateFlow<DeviceLocation>(DeviceLocation.Known(RiderLocation.DEMO_POSITION))
        launch(DeviceLocationSource { phone })
        assertShown("EB-001")

        phone.value = DeviceLocation.Known(southStation.center)

        assertShown("ES-004")
        assertGone("EB-001")
    }

    // ---------------------------------------------------------------- Areas

    @Test
    fun choosingAnAreaShowsTheVehiclesThereAndMyLocationGoesBack() {
        launch(DeviceLocationSource.fixed(RiderLocation.DEMO_POSITION))
        assertShown("EB-001")

        click("South Station")
        assertShown("ES-004")
        assertGone("EB-001")

        click("My location")
        assertShown("EB-001")
        assertGone("ES-004")
    }

    @Test
    fun areasThatFailToLoadCanBeLoadedAgain() {
        val repository = FakeRiderRepository()
        var failuresLeft = 1
        launch(
            location = DeviceLocationSource.fixed(RiderLocation.DEMO_POSITION),
            repository = object : RiderRepository by repository {
                override suspend fun getZones(): List<Zone> {
                    if (failuresLeft-- > 0) throw RiderException.Unreachable(IOException("offline"))
                    return repository.getZones()
                }
            },
        )
        // The vehicles near the rider still load.
        assertShown("EB-001")
        assertShown("Couldn't load the areas.")

        click("Try again")

        assertShown("South Station")
    }

    @Test
    fun whenNothingLoadsOneTryAgainBringsBackVehiclesAndAreas() {
        val repository = FakeRiderRepository()
        var offline = true
        launch(
            location = DeviceLocationSource.fixed(RiderLocation.DEMO_POSITION),
            repository = object : RiderRepository by repository {
                override suspend fun getZones(): List<Zone> {
                    if (offline) throw RiderException.Unreachable(IOException("offline"))
                    return repository.getZones()
                }

                override suspend fun getNearbyVehicles(position: GeoPoint, radiusMeters: Int): List<Vehicle> {
                    if (offline) throw RiderException.Unreachable(IOException("offline"))
                    return repository.getNearbyVehicles(position, radiusMeters)
                }
            },
        )
        assertShown("Can't reach the server. Check your connection and try again.")
        // One problem, one button: the areas row does not add a second "Try again".
        assertEquals(1, compose.onAllNodesWithText("Try again").fetchSemanticsNodes().size)

        offline = false
        click("Try again")

        assertShown("EB-001")
        assertShown("South Station")
    }

    @Test
    fun anEmptyResultOffersAWiderSearchUntilSomethingIsFound() {
        launch(DeviceLocationSource.fixed(RiderLocation.DEMO_POSITION))
        click("500 m")
        click("E-bikes")
        click("E-scooters")
        assertShown("ES-001")

        // With ES-001 rented, the nearest scooter left is ES-004 at South Station, ~2.8 km away.
        click("ES-001")
        click("Start rental")
        assertShown("Active ride")
        Espresso.pressBack()
        compose.waitForIdle()

        assertShown("No matching vehicles within 500 m. Try a larger radius or another vehicle type.")
        click("Search within 1 km")
        click("Search within 2 km")
        click("Search within 5 km")

        assertShown("ES-004")
    }

    // ---------------------------------------------------------------- Map

    @Test
    fun theMapShowsTheSameVehiclesAsTheList() {
        launch(DeviceLocationSource.fixed(RiderLocation.DEMO_POSITION))
        assertShown("EB-001")

        click("Map")
        // EB-001, ES-001 and EB-002 are within 1 km.
        assertMapShows("Map with 3 vehicles")
        compose.onNodeWithContentDescription("Zoom in").assertIsDisplayed()
        compose.onNodeWithContentDescription("Zoom out").assertIsDisplayed()
        compose.onNodeWithContentDescription("Show where I am").assertIsDisplayed()

        click("E-scooters")
        assertMapShows("Map with 1 vehicle")
        click("2 km")
        click("All")
        assertMapShows("Map with 4 vehicles")

        click("List")
        assertShown("EB-003")
    }

    @Test
    fun theMapFollowsTheChosenArea() {
        launch(DeviceLocationSource.fixed(RiderLocation.DEMO_POSITION))
        click("Map")
        assertMapShows("Map with 3 vehicles")

        click("South Station")

        assertMapShows("Map with 1 vehicle")
    }

    @Test
    fun inSplitScreenTheListAndMapStillWork() {
        // Half a phone screen: short, but too narrow for the side-by-side layout.
        launch(DeviceLocationSource.fixed(RiderLocation.DEMO_POSITION), size = DpSize(400.dp, 380.dp))
        assertShown("EB-001")

        click("Map")
        assertMapShows("Map with 3 vehicles")
    }

    @Test
    fun theZoomButtonsCanBeUsed() {
        launch(DeviceLocationSource.fixed(RiderLocation.DEMO_POSITION))
        click("Map")
        assertMapShows("Map with 3 vehicles")

        compose.onNodeWithContentDescription("Zoom in").performClick()
        compose.onNodeWithContentDescription("Zoom out").performClick()
        compose.onNodeWithContentDescription("Show where I am").performClick()
        compose.waitForIdle()

        assertMapShows("Map with 3 vehicles")
    }
}
