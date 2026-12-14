package com.cebp.rider.ui.screens

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.cebp.rider.R
import com.cebp.rider.data.DeviceLocation
import com.cebp.rider.data.RiderLocation
import com.cebp.rider.data.RiderRepository
import com.cebp.rider.data.distanceMetersTo
import com.cebp.rider.model.GeoPoint
import com.cebp.rider.model.Rental
import com.cebp.rider.model.Vehicle
import com.cebp.rider.model.VehicleType
import com.cebp.rider.model.Zone
import com.cebp.rider.ui.components.AUTO_REFRESH_MILLIS
import com.cebp.rider.ui.components.BatteryLevel
import com.cebp.rider.ui.components.Load
import com.cebp.rider.ui.components.LoadContent
import com.cebp.rider.ui.components.LoadState
import com.cebp.rider.ui.components.RiderScaffold
import com.cebp.rider.ui.components.distanceText
import com.cebp.rider.ui.components.labelRes
import com.cebp.rider.ui.components.rememberLoad
import com.cebp.rider.ui.location.LocationChoice
import com.cebp.rider.ui.location.RiderPositionState
import com.cebp.rider.ui.map.VehicleMap

/** Below this height (a phone on its side) the controls move to a panel beside the results. */
private val SIDE_PANEL_BELOW_HEIGHT = 480.dp
private val SIDE_PANEL_WIDTH = 360.dp
private val MIN_RESULTS_WIDTH = 360.dp

/** After the phone moved this far from where the last search was made, search again. */
private const val SEARCH_AGAIN_AFTER_METERS = 100

private data class VehicleListContent(
    /** Null while the rider's position is not known yet. */
    val vehicles: List<Vehicle>?,
    /** Where [vehicles] were searched from. */
    val searchedFrom: GeoPoint?,
    val activeRental: Rental?,
    /** Label of the vehicle in [activeRental], falling back to its ID. */
    val activeVehicleLabel: String?,
)

@Composable
fun VehicleListRoute(
    repository: RiderRepository,
    position: RiderPositionState,
    onVehicleClick: (vehicleId: String) -> Unit,
    onResumeRental: (rentalId: String) -> Unit,
) {
    // The type filter is applied in the app; the position and radius are sent to the backend.
    var typeFilter by rememberSaveable { mutableStateOf<VehicleType?>(null) }
    var radiusMeters by rememberSaveable { mutableIntStateOf(RiderLocation.DEFAULT_RADIUS_METERS) }
    var showMap by rememberSaveable { mutableStateOf(false) }
    var selectedVehicleId by rememberSaveable { mutableStateOf<String?>(null) }

    // Refreshed like the vehicles, so areas that failed to load come back on their own.
    val zonesLoad = rememberLoad(Unit, autoRefreshMillis = AUTO_REFRESH_MILLIS) { repository.getZones() }
    val zones = (zonesLoad.state as? LoadState.Ready)?.value.orEmpty()

    val searchPoint = position.searchPoint
    val latestSearchPoint by rememberUpdatedState(searchPoint)
    // Reloads from scratch when the rider picks another area or radius, or when the first GPS
    // position arrives; GPS movement afterwards refreshes in place (below).
    val vehiclesLoadState = rememberLoad(
        key = Triple(position.choice, searchPoint != null, radiusMeters),
        autoRefreshMillis = AUTO_REFRESH_MILLIS,
    ) {
        val point = latestSearchPoint
        val activeRental = repository.getActiveRental()
        VehicleListContent(
            vehicles = point?.let { repository.getNearbyVehicles(it, radiusMeters) },
            searchedFrom = point,
            activeRental = activeRental,
            activeVehicleLabel = activeRental?.let {
                repository.getVehicle(it.vehicleId)?.label ?: it.vehicleId
            },
        )
    }
    val vehiclesLoad = vehiclesLoadState
    // "Try again" and pull-to-refresh also retry the areas if they failed, so the rider never
    // needs two buttons for one problem.
    val load = Load(
        state = vehiclesLoad.state,
        isRefreshing = vehiclesLoad.isRefreshing,
        refreshError = vehiclesLoad.refreshError,
        reload = {
            vehiclesLoad.reload()
            if (zonesLoad.state is LoadState.Failed) zonesLoad.reload()
        },
        refreshQuietly = vehiclesLoad.refreshQuietly,
    )
    val searchedFrom = (load.state as? LoadState.Ready)?.value?.searchedFrom
    LaunchedEffect(searchPoint) {
        if (searchPoint != null && searchedFrom != null &&
            searchedFrom.distanceMetersTo(searchPoint) > SEARCH_AGAIN_AFTER_METERS
        ) {
            load.refreshQuietly()
        }
    }

    val controls = @Composable {
        ViewSwitch(showMap = showMap, onShowMapChange = { showMap = it })
        LocationChoices(
            choice = position.choice,
            zones = zones,
            // When nothing loads, the main error and its "Try again" cover the areas too.
            zonesFailed = zonesLoad.state is LoadState.Failed && load.state !is LoadState.Failed,
            onChoose = {
                position.choice = it
                selectedVehicleId = null
            },
            onRetryZones = zonesLoad.reload,
        )
    }
    val filterChips = @Composable {
        Filters(typeFilter, radiusMeters, { typeFilter = it }, { radiusMeters = it })
    }

    RiderScaffold(title = stringResource(R.string.vehicle_list_title)) { padding ->
        BoxWithConstraints(modifier = Modifier.fillMaxSize().padding(padding)) {
            // A phone on its side: controls in a scrolling panel on the left, so the map or list
            // keeps the full height instead of a thin strip under the chips. Only when there is
            // room for both: a short but narrow window (split screen) keeps the stacked layout.
            val sidePanel = maxHeight < SIDE_PANEL_BELOW_HEIGHT &&
                maxWidth >= SIDE_PANEL_WIDTH + MIN_RESULTS_WIDTH
            val results = @Composable { modifier: Modifier ->
                Box(modifier) {
                    VehicleResults(
                        load = load,
                        position = position,
                        zones = zones,
                        showMap = showMap,
                        typeFilter = typeFilter,
                        radiusMeters = radiusMeters,
                        selectedVehicleId = selectedVehicleId,
                        onSelect = { selectedVehicleId = it },
                        // With a side panel the filters are already there.
                        filters = if (sidePanel) ({}) else filterChips,
                        onSearchWider = { radiusMeters = it },
                        onVehicleClick = onVehicleClick,
                        onResumeRental = onResumeRental,
                    )
                }
            }
            if (sidePanel) {
                Row(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier
                            .width(SIDE_PANEL_WIDTH)
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState()),
                    ) {
                        controls()
                        filterChips()
                    }
                    results(Modifier.weight(1f).fillMaxHeight())
                }
            } else {
                Column(modifier = Modifier.fillMaxSize()) {
                    controls()
                    results(Modifier.weight(1f).fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun VehicleResults(
    load: Load<VehicleListContent>,
    position: RiderPositionState,
    zones: List<Zone>,
    showMap: Boolean,
    typeFilter: VehicleType?,
    radiusMeters: Int,
    selectedVehicleId: String?,
    onSelect: (String?) -> Unit,
    filters: @Composable () -> Unit,
    onSearchWider: (radiusMeters: Int) -> Unit,
    onVehicleClick: (vehicleId: String) -> Unit,
    onResumeRental: (rentalId: String) -> Unit,
) {
    LoadContent(load, PaddingValues()) { content ->
        val vehicles = content.vehicles
        val shown = vehicles?.filter { typeFilter == null || it.type == typeFilter }
        when {
            shown == null || content.searchedFrom == null -> LocationNeeded(
                content = content,
                position = position,
                onResumeRental = onResumeRental,
            )
            showMap -> VehicleMapContent(
                content = content,
                shown = shown,
                zones = zones,
                searchCenter = content.searchedFrom,
                radiusMeters = radiusMeters,
                riderPosition = position.gpsPoint,
                selectedVehicleId = selectedVehicleId,
                onSelect = onSelect,
                filters = filters,
                onVehicleClick = onVehicleClick,
                onResumeRental = onResumeRental,
            )
            else -> VehicleList(
                content = content,
                shown = shown,
                radiusMeters = radiusMeters,
                filters = filters,
                onSearchWider = onSearchWider,
                onVehicleClick = onVehicleClick,
                onResumeRental = onResumeRental,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ViewSwitch(showMap: Boolean, onShowMapChange: (Boolean) -> Unit) {
    SingleChoiceSegmentedButtonRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        listOf(false to R.string.view_list, true to R.string.view_map).forEachIndexed { index, (map, label) ->
            SegmentedButton(
                selected = showMap == map,
                onClick = { onShowMapChange(map) },
                shape = SegmentedButtonDefaults.itemShape(index = index, count = 2),
            ) {
                Text(stringResource(label))
            }
        }
    }
}

/** "Near: [My location] [City Center] [South Station]". */
@Composable
private fun LocationChoices(
    choice: LocationChoice,
    zones: List<Zone>,
    zonesFailed: Boolean,
    onChoose: (LocationChoice) -> Unit,
    onRetryZones: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.location_near))
        FilterChip(
            selected = choice == LocationChoice.MyLocation,
            onClick = { onChoose(LocationChoice.MyLocation) },
            label = { Text(stringResource(R.string.location_mine)) },
        )
        zones.forEach { zone ->
            FilterChip(
                selected = (choice as? LocationChoice.Area)?.zone?.id == zone.id,
                onClick = { onChoose(LocationChoice.Area(zone)) },
                label = { Text(zone.name) },
            )
        }
        if (zonesFailed) {
            Text(
                text = stringResource(R.string.areas_failed),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            TextButton(onClick = onRetryZones) { Text(stringResource(R.string.action_retry)) }
        }
    }
}

/** Shown instead of vehicles while "My location" is chosen and the phone's position is unknown. */
@Composable
private fun LocationNeeded(
    content: VehicleListContent,
    position: RiderPositionState,
    onResumeRental: (rentalId: String) -> Unit,
) {
    val context = LocalContext.current
    var denied by rememberSaveable { mutableStateOf(false) }
    val askPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        denied = granted.values.none { it }
        position.recheckDevice()
    }

    // Scrollable, so pull-to-refresh also works here.
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        content.activeRental?.let { rental ->
            ActiveRentalBanner(
                vehicleLabel = content.activeVehicleLabel ?: rental.vehicleId,
                onResume = { onResumeRental(rental.id) },
            )
        }
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (position.device) {
                DeviceLocation.PermissionNeeded -> {
                    Text(
                        stringResource(
                            if (denied) R.string.location_permission_denied else R.string.location_permission_needed,
                        ),
                    )
                    Button(
                        onClick = {
                            askPermission.launch(
                                arrayOf(
                                    Manifest.permission.ACCESS_FINE_LOCATION,
                                    Manifest.permission.ACCESS_COARSE_LOCATION,
                                ),
                            )
                        },
                    ) { Text(stringResource(R.string.location_allow)) }
                    if (denied) {
                        OutlinedButton(
                            onClick = {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.fromParts("package", context.packageName, null),
                                    ),
                                )
                            },
                        ) { Text(stringResource(R.string.location_open_settings)) }
                    }
                }
                DeviceLocation.Off -> {
                    Text(stringResource(R.string.location_off))
                    Button(
                        onClick = { context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) },
                    ) { Text(stringResource(R.string.location_turn_on)) }
                }
                DeviceLocation.Searching, is DeviceLocation.Known -> Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp))
                    Text(stringResource(R.string.location_searching))
                }
            }
        }
    }
}

@Composable
private fun VehicleList(
    content: VehicleListContent,
    shown: List<Vehicle>,
    radiusMeters: Int,
    filters: @Composable () -> Unit,
    onSearchWider: (radiusMeters: Int) -> Unit,
    onVehicleClick: (vehicleId: String) -> Unit,
    onResumeRental: (rentalId: String) -> Unit,
) {
    // One scrolling list, so pull-to-refresh also works when it is empty.
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        content.activeRental?.let { rental ->
            item(key = "banner") {
                ActiveRentalBanner(
                    vehicleLabel = content.activeVehicleLabel ?: rental.vehicleId,
                    onResume = { onResumeRental(rental.id) },
                )
            }
        }
        item(key = "filters") { filters() }
        if (shown.isEmpty()) {
            item(key = "empty") {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(stringResource(R.string.vehicle_list_empty, distanceText(radiusMeters)))
                    RiderLocation.radiusOptionsMeters.firstOrNull { it > radiusMeters }?.let { wider ->
                        OutlinedButton(onClick = { onSearchWider(wider) }) {
                            Text(stringResource(R.string.vehicle_list_search_wider, distanceText(wider)))
                        }
                    }
                }
            }
        } else {
            items(shown, key = { it.id }) { vehicle ->
                VehicleRow(vehicle = vehicle, onClick = { onVehicleClick(vehicle.id) })
            }
        }
    }
}

@Composable
private fun VehicleMapContent(
    content: VehicleListContent,
    shown: List<Vehicle>,
    zones: List<Zone>,
    searchCenter: GeoPoint,
    radiusMeters: Int,
    riderPosition: GeoPoint?,
    selectedVehicleId: String?,
    onSelect: (String?) -> Unit,
    filters: @Composable () -> Unit,
    onVehicleClick: (vehicleId: String) -> Unit,
    onResumeRental: (rentalId: String) -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        content.activeRental?.let { rental ->
            ActiveRentalBanner(
                vehicleLabel = content.activeVehicleLabel ?: rental.vehicleId,
                onResume = { onResumeRental(rental.id) },
            )
        }
        filters()
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            VehicleMap(
                vehicles = shown,
                zones = zones,
                searchCenter = searchCenter,
                radiusMeters = radiusMeters,
                riderPosition = riderPosition,
                selectedVehicleId = selectedVehicleId,
                onSelect = onSelect,
                modifier = Modifier.fillMaxSize(),
            )
            if (shown.isEmpty()) {
                Surface(
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 48.dp, start = 16.dp, end = 16.dp),
                    shape = MaterialTheme.shapes.medium,
                    tonalElevation = 2.dp,
                    shadowElevation = 2.dp,
                ) {
                    Text(
                        text = stringResource(R.string.vehicle_list_empty, distanceText(radiusMeters)),
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
            shown.firstOrNull { it.id == selectedVehicleId }?.let { vehicle ->
                SelectedVehicleCard(
                    vehicle = vehicle,
                    onDetails = { onVehicleClick(vehicle.id) },
                    onClose = { onSelect(null) },
                    modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp),
                )
            }
        }
    }
}

/** The vehicle tapped on the map, with a way to its details. */
@Composable
private fun SelectedVehicleCard(
    vehicle: Vehicle,
    onDetails: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(vehicle.label, style = MaterialTheme.typography.titleMedium)
            VehicleSummary(vehicle)
            BatteryLevel(vehicle.batteryPercent)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onDetails) { Text(stringResource(R.string.map_view_details)) }
                TextButton(onClick = onClose) { Text(stringResource(R.string.map_close_card)) }
            }
        }
    }
}

@Composable
private fun Filters(
    typeFilter: VehicleType?,
    radiusMeters: Int,
    onTypeFilterChange: (VehicleType?) -> Unit,
    onRadiusChange: (Int) -> Unit,
) {
    Column(modifier = Modifier.padding(horizontal = 16.dp)) {
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf(
                null to R.string.filter_all,
                VehicleType.E_BIKE to R.string.filter_e_bikes,
                VehicleType.E_SCOOTER to R.string.filter_e_scooters,
            ).forEach { (type, label) ->
                FilterChip(
                    selected = typeFilter == type,
                    onClick = { onTypeFilterChange(type) },
                    label = { Text(stringResource(label)) },
                )
            }
        }
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.filter_within))
            RiderLocation.radiusOptionsMeters.forEach { option ->
                FilterChip(
                    selected = radiusMeters == option,
                    onClick = { onRadiusChange(option) },
                    label = { Text(distanceText(option)) },
                )
            }
        }
    }
}

@Composable
private fun ActiveRentalBanner(vehicleLabel: String, onResume: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.rental_in_progress, vehicleLabel),
                style = MaterialTheme.typography.titleMedium,
            )
            Button(onClick = onResume) {
                Text(stringResource(R.string.rental_resume))
            }
        }
    }
}

/** "E-bike · 120 m away", or just the type when the distance is unknown. */
@Composable
private fun VehicleSummary(vehicle: Vehicle) {
    val type = stringResource(vehicle.type.labelRes)
    Text(
        vehicle.distanceMeters
            ?.let { stringResource(R.string.vehicle_list_row, type, distanceText(it)) }
            ?: type,
    )
}

@Composable
private fun VehicleRow(vehicle: Vehicle, onClick: () -> Unit) {
    ListItem(
        modifier = Modifier.clickable(onClick = onClick),
        headlineContent = { Text(vehicle.label) },
        supportingContent = { VehicleSummary(vehicle) },
        trailingContent = { BatteryLevel(vehicle.batteryPercent) },
    )
}
