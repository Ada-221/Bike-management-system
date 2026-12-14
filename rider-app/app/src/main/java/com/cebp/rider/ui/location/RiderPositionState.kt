package com.cebp.rider.ui.location

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.cebp.rider.data.DeviceLocation
import com.cebp.rider.data.DeviceLocationSource
import com.cebp.rider.model.GeoPoint
import com.cebp.rider.model.Rental
import com.cebp.rider.model.Vehicle
import com.cebp.rider.model.Zone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Where the rider wants to look for vehicles from. */
sealed interface LocationChoice {
    /** The phone's GPS position. The default. */
    data object MyLocation : LocationChoice

    /** A named area from `GET /zones`, for riders without GPS or planning ahead. */
    data class Area(val zone: Zone) : LocationChoice
}

/**
 * The rider's chosen [LocationChoice] and the phone's latest [DeviceLocation]. Shared by the
 * vehicle list, the map and the return step, so all of them use the same position.
 */
@Stable
class RiderPositionState(initialChoice: LocationChoice) {
    var choice: LocationChoice by mutableStateOf(initialChoice)

    var device: DeviceLocation by mutableStateOf(DeviceLocation.Searching)
        internal set

    /** Changed to read permission and settings again, for example after the rider answered the permission dialog. */
    internal var recheck by mutableIntStateOf(0)
        private set

    /** The point to search around, or null while the GPS position is not known. */
    val searchPoint: GeoPoint?
        get() = when (val current = choice) {
            is LocationChoice.Area -> current.zone.center
            LocationChoice.MyLocation -> (device as? DeviceLocation.Known)?.position
        }

    /** The phone's own position, shown as the rider's dot on the map. Null when an area is chosen. */
    val gpsPoint: GeoPoint?
        get() = if (choice == LocationChoice.MyLocation) (device as? DeviceLocation.Known)?.position else null

    /**
     * Where the vehicle is being left. The phone's GPS position is the best guess; without it, the
     * vehicle's own last reported position, and as a last resort where the ride started.
     */
    fun returnPoint(rental: Rental, vehicle: Vehicle?): GeoPoint =
        gpsPoint
            ?: vehicle?.let { GeoPoint(it.latitude, it.longitude) }
            ?: GeoPoint(rental.startLatitude, rental.startLongitude)

    /** Reads permission and location settings again. */
    fun recheckDevice() {
        recheck++
    }

    companion object {
        /** Keeps the choice across rotation and process death. The GPS position is read again. */
        val Saver: Saver<RiderPositionState, Any> = Saver(
            save = { state ->
                when (val choice = state.choice) {
                    LocationChoice.MyLocation -> arrayListOf<Any>()
                    is LocationChoice.Area -> with(choice.zone) {
                        arrayListOf<Any>(id, name, centerLatitude, centerLongitude, radiusMeters)
                    }
                }
            },
            restore = { saved ->
                val fields = saved as List<*>
                RiderPositionState(
                    if (fields.isEmpty()) {
                        LocationChoice.MyLocation
                    } else {
                        LocationChoice.Area(
                            Zone(
                                id = fields[0] as String,
                                name = fields[1] as String,
                                centerLatitude = fields[2] as Double,
                                centerLongitude = fields[3] as Double,
                                radiusMeters = fields[4] as Int,
                            ),
                        )
                    },
                )
            },
        )
    }
}

/**
 * Remembers the rider's position. GPS is only listened to while "My location" is chosen and the
 * app is visible, so it does not drain the battery in the background.
 */
@Composable
fun rememberRiderPositionState(source: DeviceLocationSource): RiderPositionState {
    val state = rememberSaveable(saver = RiderPositionState.Saver) {
        RiderPositionState(LocationChoice.MyLocation)
    }
    val usesGps = state.choice == LocationChoice.MyLocation
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(source, usesGps, state.recheck, lifecycle) {
        if (!usesGps) return@LaunchedEffect
        withContext(Dispatchers.Main) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                source.updates().collect { state.device = it }
            }
        }
    }
    return state
}
