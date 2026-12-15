package com.cebp.fleet.vehicle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.cebp.fleet.common.IdGenerator;
import com.cebp.fleet.config.FleetProperties;
import com.cebp.fleet.event.EventPublisher;
import com.cebp.fleet.location.LocationServiceClient;
import com.cebp.fleet.location.NearbyCandidate;
import com.cebp.fleet.zone.ZoneAssigner;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** /vehicles/nearby: candidates from location-service, rentability always from fleet's own database. */
@ExtendWith(MockitoExtension.class)
class VehicleServiceNearbyTest {
    private static final Instant NOW = Instant.parse("2026-11-10T09:00:00Z");

    @Mock private VehicleRepository vehicles;
    @Mock private ZoneAssigner zoneAssigner;
    @Mock private IdGenerator ids;
    @Mock private EventPublisher publisher;
    @Mock private MaintenanceService maintenance;
    @Mock private LocationServiceClient location;

    private VehicleService service;

    @BeforeEach
    void setUp() {
        FleetProperties props = new FleetProperties(20, 50, 1000, 5000, 100, 500, 15);
        service = new VehicleService(vehicles, zoneAssigner, ids,
                new FleetState(vehicles, null, props, ids, publisher), maintenance,
                Clock.fixed(NOW, ZoneOffset.UTC), props, location);
    }

    private static Vehicle vehicle(String id, int battery, VehicleStatus status) {
        Vehicle v = Vehicle.register(id, "L-" + id, VehicleType.E_BIKE, battery, 48.21, 16.36, "zone_001", NOW);
        v.changeStatus(status, NOW);
        return v;
    }

    @Test
    void keepsOnlyVehiclesThatAreRentableInFleetsDatabaseAndKeepsTheRemoteOrder() {
        when(location.nearby(48.21, 16.36, 1000, 500)).thenReturn(Optional.of(List.of(
                new NearbyCandidate("veh_rented", 5), new NearbyCandidate("veh_a", 10),
                new NearbyCandidate("veh_lowbat", 20), new NearbyCandidate("veh_maint", 25),
                new NearbyCandidate("veh_unknown", 30), new NearbyCandidate("veh_b", 40))));
        when(vehicles.findAllById(List.of("veh_rented", "veh_a", "veh_lowbat", "veh_maint", "veh_unknown", "veh_b")))
                .thenReturn(List.of(vehicle("veh_b", 80, VehicleStatus.AVAILABLE),
                        vehicle("veh_rented", 90, VehicleStatus.RENTED), vehicle("veh_a", 70, VehicleStatus.AVAILABLE),
                        vehicle("veh_lowbat", 19, VehicleStatus.AVAILABLE),
                        vehicle("veh_maint", 90, VehicleStatus.MAINTENANCE_REQUIRED)));

        List<VehicleService.Nearby> result = service.nearby(48.21, 16.36, null, null, null);

        assertThat(result).extracting(n -> n.vehicle().getId()).containsExactly("veh_a", "veh_b");
        assertThat(result).extracting(VehicleService.Nearby::distanceMeters).containsExactly(10.0, 40.0);
    }

    @Test
    void minBatteryAndLimitAreAppliedAfterTheFleetCheck() {
        when(location.nearby(48.21, 16.36, 1000, 500)).thenReturn(Optional.of(List.of(
                new NearbyCandidate("veh_a", 10), new NearbyCandidate("veh_b", 20), new NearbyCandidate("veh_c", 30))));
        when(vehicles.findAllById(List.of("veh_a", "veh_b", "veh_c"))).thenReturn(List.of(
                vehicle("veh_a", 40, VehicleStatus.AVAILABLE), vehicle("veh_b", 60, VehicleStatus.AVAILABLE),
                vehicle("veh_c", 90, VehicleStatus.AVAILABLE)));

        assertThat(service.nearby(48.21, 16.36, null, 50, 1)).extracting(n -> n.vehicle().getId())
                .containsExactly("veh_b");
    }

    @Test
    void aVehicleLocationServiceHasNotSeenYetIsStillListedOnce() {
        Vehicle known = vehicle("veh_a", 70, VehicleStatus.AVAILABLE);
        Vehicle fresh = vehicle("veh_new", 80, VehicleStatus.AVAILABLE);
        when(location.nearby(48.21, 16.36, 1000, 500))
                .thenReturn(Optional.of(List.of(new NearbyCandidate("veh_a", 10))));
        when(vehicles.findAllById(List.of("veh_a"))).thenReturn(List.of(known));
        when(vehicles.findByStatusAndBatteryPercentGreaterThanEqualAndLatitudeBetweenAndLongitudeBetween(
                org.mockito.ArgumentMatchers.eq(VehicleStatus.AVAILABLE), org.mockito.ArgumentMatchers.eq(20),
                anyDouble(), anyDouble(), anyDouble(), anyDouble())).thenReturn(List.of(known, fresh));

        assertThat(service.nearby(48.21, 16.36, null, null, null)).extracting(n -> n.vehicle().getId())
                .containsExactly("veh_new", "veh_a");
    }

    @Test
    void unavailableLocationServiceFallsBackToTheLocalSearch() {
        when(location.nearby(48.21, 16.36, 1000, 500)).thenReturn(Optional.empty());
        Vehicle close = Vehicle.register("veh_local", "L-local", VehicleType.E_BIKE, 80, 48.2101, 16.3601,
                "zone_001", NOW);
        when(vehicles.findByStatusAndBatteryPercentGreaterThanEqualAndLatitudeBetweenAndLongitudeBetween(
                org.mockito.ArgumentMatchers.eq(VehicleStatus.AVAILABLE), org.mockito.ArgumentMatchers.eq(20),
                anyDouble(), anyDouble(), anyDouble(), anyDouble())).thenReturn(List.of(close));

        List<VehicleService.Nearby> result = service.nearby(48.21, 16.36, null, null, null);

        assertThat(result).extracting(n -> n.vehicle().getId()).containsExactly("veh_local");
        verify(vehicles, never()).findAllById(org.mockito.ArgumentMatchers.any());
    }
}
