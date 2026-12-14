package com.cebp.rider.data

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import androidx.core.content.ContextCompat
import com.cebp.rider.model.GeoPoint
import java.time.Duration
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf

/** What the app knows about the phone's own position. */
sealed interface DeviceLocation {
    /** The rider has not allowed location access (yet). */
    data object PermissionNeeded : DeviceLocation

    /** Location is switched off in the phone's settings. */
    data object Off : DeviceLocation

    /** Allowed and on, waiting for the first position. */
    data object Searching : DeviceLocation

    data class Known(val position: GeoPoint) : DeviceLocation
}

/** Source of [DeviceLocation] updates. Collect it while the app is visible. */
fun interface DeviceLocationSource {
    fun updates(): Flow<DeviceLocation>

    companion object {
        /** Always at [position]. For tests and the emulator demo. */
        fun fixed(position: GeoPoint) = DeviceLocationSource { flowOf(DeviceLocation.Known(position)) }
    }
}

/**
 * The phone's position from Android's own [LocationManager]: no Google Play services needed, so
 * it also works on emulators without them. Uses GPS when precise location is allowed, and the
 * network provider otherwise. Checks permission and settings again each time it is collected.
 */
class AndroidDeviceLocationSource(context: Context) : DeviceLocationSource {
    private val context = context.applicationContext
    private val manager = context.getSystemService(LocationManager::class.java)

    override fun updates(): Flow<DeviceLocation> = callbackFlow {
        val providers = allowedProviders()
        if (providers.isEmpty() || manager == null) {
            send(DeviceLocation.PermissionNeeded)
            awaitClose()
            return@callbackFlow
        }

        fun anyEnabled() = providers.any { manager.isProviderEnabled(it) }
        var hasFix = false

        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                hasFix = true
                trySend(location.toKnown())
            }

            override fun onProviderEnabled(provider: String) {
                if (!hasFix) trySend(DeviceLocation.Searching)
            }

            override fun onProviderDisabled(provider: String) {
                if (!anyEnabled()) {
                    hasFix = false
                    trySend(DeviceLocation.Off)
                }
            }

            // Still abstract before API 30, so it must exist for older phones.
            @Deprecated("Deprecated in Android")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        }

        val recent = lastKnown(providers)
        when {
            !anyEnabled() -> send(DeviceLocation.Off)
            recent != null -> {
                hasFix = true
                send(recent.toKnown())
            }
            else -> send(DeviceLocation.Searching)
        }

        try {
            providers.forEach { provider ->
                requestUpdates(provider, listener)
            }
        } catch (e: SecurityException) {
            // Permission was withdrawn between the check and the request.
            send(DeviceLocation.PermissionNeeded)
        }
        awaitClose { manager.removeUpdates(listener) }
    }.distinctUntilChanged()

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    /** GPS needs precise location; the network provider works with approximate location too. */
    private fun allowedProviders(): List<String> {
        val available = manager?.allProviders.orEmpty()
        return buildList {
            if (granted(Manifest.permission.ACCESS_FINE_LOCATION)) add(LocationManager.GPS_PROVIDER)
            if (granted(Manifest.permission.ACCESS_FINE_LOCATION) ||
                granted(Manifest.permission.ACCESS_COARSE_LOCATION)
            ) {
                add(LocationManager.NETWORK_PROVIDER)
            }
        }.filter { it in available }
    }

    @SuppressLint("MissingPermission") // Checked in allowedProviders().
    private fun lastKnown(providers: List<String>): Location? = try {
        providers
            .mapNotNull { manager?.getLastKnownLocation(it) }
            .filter { Duration.ofMillis(System.currentTimeMillis() - it.time) <= MAX_LAST_KNOWN_AGE }
            .maxByOrNull { it.time }
    } catch (e: SecurityException) {
        null
    }

    @SuppressLint("MissingPermission") // Checked in allowedProviders().
    private fun requestUpdates(provider: String, listener: LocationListener) {
        manager?.requestLocationUpdates(
            provider,
            UPDATE_INTERVAL_MILLIS,
            UPDATE_MIN_DISTANCE_METERS,
            listener,
            Looper.getMainLooper(),
        )
    }

    private fun Location.toKnown() = DeviceLocation.Known(GeoPoint(latitude, longitude))

    private companion object {
        /** An older last-known position is not shown: the rider may have moved far since. */
        val MAX_LAST_KNOWN_AGE: Duration = Duration.ofMinutes(2)
        const val UPDATE_INTERVAL_MILLIS = 5_000L
        const val UPDATE_MIN_DISTANCE_METERS = 10f
    }
}

