package com.cebp.rider.ui.map

import android.graphics.Color
import android.graphics.RectF
import android.view.Gravity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.cebp.rider.BuildConfig
import com.cebp.rider.R
import com.cebp.rider.model.GeoPoint
import com.cebp.rider.model.Vehicle
import com.cebp.rider.model.VehicleType
import com.cebp.rider.model.Zone
import kotlin.math.min
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point
import org.maplibre.geojson.Polygon

// Layer and source IDs inside the MapLibre style.
private const val ZONES_SOURCE = "rider-zones"
private const val SEARCH_SOURCE = "rider-search-area"
private const val VEHICLES_SOURCE = "rider-vehicles"
private const val RIDER_SOURCE = "rider-position"
private const val VEHICLES_LAYER = "rider-vehicles-dots"

private const val E_BIKE_COLOR = "#2E7D32"
private const val E_SCOOTER_COLOR = "#7B1FA2"
private const val RIDER_COLOR = "#1565C0"
private const val ZONE_COLOR = "#455A64"

/** Labels appear from this zoom on, so a zoomed-out map is not cluttered. */
private const val LABELS_MIN_ZOOM = 14f

/**
 * A zoomable street map (MapLibre, OpenFreeMap tiles) with the [vehicles] as coloured dots, the
 * [zones] and search radius as circles and the rider as a blue dot. Pinch or the +/- buttons
 * zoom; tapping a dot calls [onSelect] with its vehicle ID, tapping elsewhere with null.
 */
@Composable
fun VehicleMap(
    vehicles: List<Vehicle>,
    zones: List<Zone>,
    searchCenter: GeoPoint,
    radiusMeters: Int,
    riderPosition: GeoPoint?,
    selectedVehicleId: String?,
    onSelect: (vehicleId: String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val mapView = remember {
        MapLibre.getInstance(context)
        // Texture mode draws inside the normal view hierarchy, so Compose overlays and screen
        // transitions show correctly on top of the map.
        MapView(context, MapLibreMapOptions.createFromAttributes(context).textureMode(true))
            .apply { onCreate(null) }
    }
    MapLifecycle(mapView)

    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    var style by remember { mutableStateOf<Style?>(null) }
    var failed by remember { mutableStateOf(false) }
    var attempts by remember { mutableIntStateOf(0) }
    val latestOnSelect by rememberUpdatedState(onSelect)
    val tapRadiusPx = with(LocalDensity.current) { 24.dp.toPx() }

    DisposableEffect(mapView) {
        val listener = MapView.OnDidFailLoadingMapListener { failed = true }
        mapView.addOnDidFailLoadingMapListener(listener)
        onDispose { mapView.removeOnDidFailLoadingMapListener(listener) }
    }

    LaunchedEffect(mapView, attempts) {
        failed = false
        style = null
        mapView.getMapAsync { loaded ->
            map = loaded
            // Top right, so the vehicle card at the bottom never hides the map data attribution.
            loaded.uiSettings.attributionGravity = Gravity.TOP or Gravity.END
            loaded.uiSettings.isRotateGesturesEnabled = false
            loaded.uiSettings.isTiltGesturesEnabled = false
            loaded.setMinZoomPreference(MIN_ZOOM)
            loaded.setMaxZoomPreference(MAX_ZOOM)
            loaded.addOnMapClickListener { tapped ->
                val point = loaded.projection.toScreenLocation(tapped)
                val area = RectF(
                    point.x - tapRadiusPx, point.y - tapRadiusPx,
                    point.x + tapRadiusPx, point.y + tapRadiusPx,
                )
                val hit = loaded.queryRenderedFeatures(area, VEHICLES_LAYER).firstOrNull()
                latestOnSelect(hit?.getStringProperty("id"))
                true
            }
            loaded.setStyle(Style.Builder().fromUri(BuildConfig.MAP_STYLE_URL)) { ready ->
                addRiderLayers(ready)
                style = ready
            }
        }
    }

    // Data changes only update the GeoJSON sources; the map and camera stay where the rider put them.
    LaunchedEffect(style, vehicles, selectedVehicleId) {
        style?.getSourceAs<GeoJsonSource>(VEHICLES_SOURCE)?.setGeoJson(vehicleFeatures(vehicles, selectedVehicleId))
    }
    LaunchedEffect(style, zones) {
        style?.getSourceAs<GeoJsonSource>(ZONES_SOURCE)?.setGeoJson(
            FeatureCollection.fromFeatures(zones.map { circleFeature(it.center, it.radiusMeters) }),
        )
    }
    LaunchedEffect(style, searchCenter, radiusMeters) {
        style?.getSourceAs<GeoJsonSource>(SEARCH_SOURCE)?.setGeoJson(circleFeature(searchCenter, radiusMeters))
    }
    LaunchedEffect(style, riderPosition) {
        style?.getSourceAs<GeoJsonSource>(RIDER_SOURCE)?.setGeoJson(
            FeatureCollection.fromFeatures(listOfNotNull(riderPosition?.let { Feature.fromGeometry(it.toPoint()) })),
        )
    }

    BoxWithConstraints(modifier = modifier) {
        val viewportDp = min(maxWidth.value, maxHeight.value).toDouble()
        val description = pluralStringResource(R.plurals.map_description, vehicles.size, vehicles.size)

        // Move the camera when the search area changes, not when vehicles refresh.
        LaunchedEffect(map, searchCenter, radiusMeters, viewportDp) {
            map?.cameraPosition = CameraPosition.Builder()
                .target(searchCenter.toLatLng())
                .zoom(zoomToFit(radiusMeters, searchCenter.latitude, viewportDp))
                .build()
        }

        AndroidView(
            factory = { mapView },
            // MapLibre draws the map itself; describe it for screen readers and tests.
            modifier = Modifier
                .fillMaxSize()
                .semantics { contentDescription = description },
        )

        MapLegend(modifier = Modifier.align(Alignment.TopStart).padding(8.dp))

        Column(
            modifier = Modifier.align(Alignment.CenterEnd).padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val zoomIn = stringResource(R.string.map_zoom_in)
            val zoomOut = stringResource(R.string.map_zoom_out)
            SmallFloatingActionButton(
                onClick = { map?.animateCamera(CameraUpdateFactory.zoomIn()) },
                modifier = Modifier.semantics { contentDescription = zoomIn },
            ) {
                Text("+", style = MaterialTheme.typography.titleLarge)
            }
            SmallFloatingActionButton(
                onClick = { map?.animateCamera(CameraUpdateFactory.zoomOut()) },
                modifier = Modifier.semantics { contentDescription = zoomOut },
            ) {
                Text("−", style = MaterialTheme.typography.titleLarge)
            }
            SmallFloatingActionButton(
                onClick = {
                    map?.animateCamera(
                        CameraUpdateFactory.newLatLngZoom(
                            (riderPosition ?: searchCenter).toLatLng(),
                            zoomToFit(radiusMeters, searchCenter.latitude, viewportDp),
                        ),
                    )
                },
            ) {
                Icon(Icons.Filled.LocationOn, contentDescription = stringResource(R.string.map_recenter))
            }
        }
        if (failed) {
            Surface(
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 4.dp,
                shadowElevation = 4.dp,
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(stringResource(R.string.map_failed))
                    Button(onClick = { attempts++ }) { Text(stringResource(R.string.action_retry)) }
                }
            }
        }
    }
}

@Composable
private fun MapLegend(modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.small,
        tonalElevation = 2.dp,
        shadowElevation = 2.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LegendDot(E_BIKE_COLOR)
            Text(stringResource(R.string.vehicle_type_e_bike), style = MaterialTheme.typography.labelMedium)
            Spacer(Modifier.size(4.dp))
            LegendDot(E_SCOOTER_COLOR)
            Text(stringResource(R.string.vehicle_type_e_scooter), style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun LegendDot(color: String) {
    Box(
        Modifier
            .size(10.dp)
            .clip(CircleShape)
            .background(ComposeColor(Color.parseColor(color))),
    )
}

/** Forwards the screen's lifecycle to the [MapView], and destroys it when it leaves the screen. */
@Composable
private fun MapLifecycle(mapView: MapView) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, mapView) {
        var started = false
        var resumed = false
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> { mapView.onStart(); started = true }
                Lifecycle.Event.ON_RESUME -> { mapView.onResume(); resumed = true }
                Lifecycle.Event.ON_PAUSE -> { mapView.onPause(); resumed = false }
                Lifecycle.Event.ON_STOP -> { mapView.onStop(); started = false }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (resumed) mapView.onPause()
            if (started) mapView.onStop()
            mapView.onDestroy()
        }
    }
}

private fun addRiderLayers(style: Style) {
    style.addSource(GeoJsonSource(ZONES_SOURCE))
    style.addSource(GeoJsonSource(SEARCH_SOURCE))
    style.addSource(GeoJsonSource(VEHICLES_SOURCE))
    style.addSource(GeoJsonSource(RIDER_SOURCE))

    style.addLayer(
        FillLayer("rider-zones-fill", ZONES_SOURCE).withProperties(
            PropertyFactory.fillColor(ZONE_COLOR),
            PropertyFactory.fillOpacity(0.05f),
        ),
    )
    style.addLayer(
        LineLayer("rider-zones-line", ZONES_SOURCE).withProperties(
            PropertyFactory.lineColor(ZONE_COLOR),
            PropertyFactory.lineWidth(1.5f),
            PropertyFactory.lineOpacity(0.6f),
        ),
    )
    style.addLayer(
        LineLayer("rider-search-line", SEARCH_SOURCE).withProperties(
            PropertyFactory.lineColor(RIDER_COLOR),
            PropertyFactory.lineWidth(2f),
            PropertyFactory.lineDasharray(arrayOf(2f, 2f)),
        ),
    )
    // Below the vehicles, so a vehicle right next to the rider can still be seen and tapped.
    style.addLayer(
        CircleLayer("rider-position-dot", RIDER_SOURCE).withProperties(
            PropertyFactory.circleRadius(8f),
            PropertyFactory.circleColor(RIDER_COLOR),
            PropertyFactory.circleStrokeColor("#FFFFFF"),
            PropertyFactory.circleStrokeWidth(3f),
        ),
    )
    style.addLayer(
        CircleLayer(VEHICLES_LAYER, VEHICLES_SOURCE).withProperties(
            PropertyFactory.circleRadius(
                Expression.switchCase(Expression.get("selected"), Expression.literal(12f), Expression.literal(9f)),
            ),
            PropertyFactory.circleColor(
                Expression.match(
                    Expression.get("type"),
                    Expression.literal(E_SCOOTER_COLOR),
                    Expression.stop(VehicleType.E_BIKE.name, E_BIKE_COLOR),
                ),
            ),
            PropertyFactory.circleStrokeColor("#FFFFFF"),
            PropertyFactory.circleStrokeWidth(
                Expression.switchCase(Expression.get("selected"), Expression.literal(4f), Expression.literal(2f)),
            ),
        ),
    )
    style.addLayer(
        SymbolLayer("rider-vehicles-labels", VEHICLES_SOURCE).withProperties(
            PropertyFactory.textField(Expression.get("label")),
            // A font every OpenFreeMap style provides.
            PropertyFactory.textFont(arrayOf("Noto Sans Regular")),
            PropertyFactory.textSize(12f),
            PropertyFactory.textOffset(arrayOf(0f, 1.4f)),
            PropertyFactory.textColor("#212121"),
            PropertyFactory.textHaloColor("#FFFFFF"),
            PropertyFactory.textHaloWidth(1.5f),
            PropertyFactory.textAllowOverlap(false),
        ).also { it.minZoom = LABELS_MIN_ZOOM },
    )
}

private fun vehicleFeatures(vehicles: List<Vehicle>, selectedId: String?): FeatureCollection =
    FeatureCollection.fromFeatures(
        vehicles.map { vehicle ->
            Feature.fromGeometry(Point.fromLngLat(vehicle.longitude, vehicle.latitude)).apply {
                addStringProperty("id", vehicle.id)
                addStringProperty("label", vehicle.label)
                addStringProperty("type", vehicle.type.name)
                addBooleanProperty("selected", vehicle.id == selectedId)
            }
        },
    )

private fun circleFeature(center: GeoPoint, radiusMeters: Int): Feature =
    Feature.fromGeometry(
        Polygon.fromLngLats(listOf(circleRing(center, radiusMeters.toDouble()).map { it.toPoint() })),
    )

private fun GeoPoint.toPoint(): Point = Point.fromLngLat(longitude, latitude)

private fun GeoPoint.toLatLng(): LatLng = LatLng(latitude, longitude)
