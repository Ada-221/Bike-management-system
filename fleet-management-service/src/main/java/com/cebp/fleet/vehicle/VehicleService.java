package com.cebp.fleet.vehicle;

import com.cebp.fleet.common.BadRequestException;
import com.cebp.fleet.common.ConflictException;
import com.cebp.fleet.common.ErrorCode;
import com.cebp.fleet.common.Geo;
import com.cebp.fleet.common.IdGenerator;
import com.cebp.fleet.common.NotFoundException;
import com.cebp.fleet.config.FleetProperties;
import com.cebp.fleet.event.Topics;
import com.cebp.fleet.location.LocationServiceClient;
import com.cebp.fleet.location.NearbyCandidate;
import com.cebp.fleet.vehicle.dto.VehicleCreateRequest;
import com.cebp.fleet.zone.ZoneAssigner;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Vehicle registration, lookup, listing and renaming. */
@Service
public class VehicleService {

    private final VehicleRepository vehicles;
    private final ZoneAssigner zoneAssigner;
    private final IdGenerator ids;
    private final FleetState fleet;
    private final MaintenanceService maintenance;
    private final Clock clock;
    private final FleetProperties props;
    private final LocationServiceClient location;

    /** Without location-service: /vehicles/nearby always answers from fleet's own database. */
    public VehicleService(VehicleRepository vehicles, ZoneAssigner zoneAssigner, IdGenerator ids,
                          FleetState fleet, MaintenanceService maintenance, Clock clock, FleetProperties props) {
        this(vehicles, zoneAssigner, ids, fleet, maintenance, clock, props, null);
    }

    @Autowired
    public VehicleService(VehicleRepository vehicles, ZoneAssigner zoneAssigner, IdGenerator ids,
                          FleetState fleet, MaintenanceService maintenance, Clock clock, FleetProperties props,
                          LocationServiceClient location) {
        this.location = location;
        this.vehicles = vehicles;
        this.zoneAssigner = zoneAssigner;
        this.ids = ids;
        this.fleet = fleet;
        this.maintenance = maintenance;
        this.clock = clock;
        this.props = props;
    }

    @Transactional
    public Vehicle register(VehicleCreateRequest request) {
        String label = request.label().trim();
        if (vehicles.existsByLabel(label)) {
            throw duplicateLabel(label);
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        String zoneId = zoneAssigner.zoneIdFor(request.latitude(), request.longitude());
        Vehicle vehicle = Vehicle.register(ids.nextVehicleId(), label, request.type(),
                request.batteryPercent(), request.latitude(), request.longitude(), zoneId, now);

        try {
            vehicles.saveAndFlush(vehicle);
        } catch (DataIntegrityViolationException e) {
            // Two requests with the same label raced past the check above; the database caught it.
            if (isLabelViolation(e)) {
                throw duplicateLabel(label);
            }
            throw e;
        }

        // Reserve the registration event id (and so its stateRevision) before any maintenance event is
        // created, so consumers never see maintenance for a vehicle whose registration has a later revision.
        // The event is emitted last so its payload carries the final status.
        String registeredEventId = ids.nextEventId();
        maintenance.applyBattery(vehicle, now);
        fleet.emit(registeredEventId, Topics.FLEET_VEHICLE, "VehicleRegistered", vehicle, now, Map.of(
                "batteryPercent", vehicle.getBatteryPercent(), "latitude", vehicle.getLatitude(),
                "longitude", vehicle.getLongitude(), "batteryMeasuredAt", vehicle.getLastBatteryAt(),
                "locationMeasuredAt", vehicle.getLastLocationAt()));
        return vehicle;
    }

    @Transactional(readOnly = true)
    public Vehicle get(String id) {
        return vehicles.findById(id)
                .orElseThrow(() -> new NotFoundException("Vehicle " + id + " not found."));
    }

    @Transactional(readOnly = true)
    public List<Vehicle> list(VehicleStatus status, String zoneId, Integer maxBattery, Integer limit) {
        int effectiveLimit = fleet.limit(limit);
        if (maxBattery != null && (maxBattery < 0 || maxBattery > 100)) {
            throw new BadRequestException("maxBattery", "must be between 0 and 100");
        }

        // Only the filters that were actually supplied are applied.
        Specification<Vehicle> spec = (root, query, cb) -> cb.conjunction();
        if (status != null) {
            spec = spec.and((root, query, cb) -> cb.equal(root.get("status"), status));
        }
        if (zoneId != null && !zoneId.isBlank()) {
            spec = spec.and((root, query, cb) -> cb.equal(root.get("zoneId"), zoneId));
        }
        if (maxBattery != null) {
            spec = spec.and((root, query, cb) -> cb.lessThanOrEqualTo(root.get("batteryPercent"), maxBattery));
        }
        return vehicles.findAll(spec, PageRequest.of(0, effectiveLimit, Sort.by("id"))).getContent();
    }

    record Nearby(Vehicle vehicle, double distanceMeters) {}

    @Transactional(readOnly = true)
    public List<Nearby> nearby(double lat, double lon, Integer radiusMeters, Integer minBattery, Integer limit) {
        if (!Double.isFinite(lat) || Math.abs(lat) > 90) throw new BadRequestException("lat", "must be between -90 and 90");
        if (!Double.isFinite(lon) || Math.abs(lon) > 180) throw new BadRequestException("lon", "must be between -180 and 180");
        int radius = radiusMeters == null ? props.nearbyDefaultRadiusMeters() : radiusMeters;
        if (radius < 1 || radius > props.nearbyMaxRadiusMeters()) {
            throw new BadRequestException("radiusMeters", "must be between 1 and " + props.nearbyMaxRadiusMeters());
        }
        if (minBattery != null && (minBattery < 0 || minBattery > 100)) {
            throw new BadRequestException("minBattery", "must be between 0 and 100");
        }
        int effectiveLimit = fleet.limit(limit);
        int threshold = minBattery == null ? props.minRentableBatteryPercent()
                : Math.max(minBattery, props.minRentableBatteryPercent());
        // location-service finds candidates (positions are eventually consistent). Fleet then
        // re-reads every candidate from ITS OWN database and keeps only vehicles that are rentable right now, so a
        // vehicle that was just rented, sent to maintenance or drained is never returned; only its position may lag.
        // The local bounding-box search adds anything it has missed, and answers alone if it is unavailable.
        Optional<List<NearbyCandidate>> remote = location == null ? Optional.empty()
                : location.nearby(lat, lon, radius, props.listMaxLimit());
        double latitudeDelta = Geo.latitudeDelta(radius);
        List<Nearby> local = candidates(lat, lon, radius, threshold, latitudeDelta).stream()
                .map(v -> new Nearby(v, Geo.distanceMeters(lat, lon, v.getLatitude(), v.getLongitude())))
                .filter(candidate -> candidate.distanceMeters() <= radius)
                .toList();
        if (remote.isEmpty()) return nearest(local.stream(), effectiveLimit);

        // location-service follows Kafka, so it may not have heard of a vehicle that was just registered or
        // returned. Fleet's own search fills that gap: a change made through this API is visible at once.
        List<Nearby> found = rentable(remote.get(), threshold);
        Set<String> known = found.stream().map(n -> n.vehicle().getId()).collect(Collectors.toSet());
        return nearest(Stream.concat(found.stream(), local.stream().filter(n -> !known.contains(n.vehicle().getId()))),
                effectiveLimit);
    }

    private static List<Nearby> nearest(Stream<Nearby> found, int limit) {
        return found.sorted(Comparator.comparingDouble(Nearby::distanceMeters)
                        .thenComparing(candidate -> candidate.vehicle().getId()))
                .limit(limit).toList();
    }

    private List<Nearby> rentable(List<NearbyCandidate> candidates, int threshold) {
        Map<String, Vehicle> byId = vehicles.findAllById(candidates.stream().map(NearbyCandidate::vehicleId).toList())
                .stream().collect(Collectors.toMap(Vehicle::getId, Function.identity()));
        return candidates.stream()
                .filter(c -> byId.containsKey(c.vehicleId()))
                .filter(c -> byId.get(c.vehicleId()).getStatus() == VehicleStatus.AVAILABLE
                        && byId.get(c.vehicleId()).getBatteryPercent() >= threshold)
                .map(c -> new Nearby(byId.get(c.vehicleId()), c.distanceMeters()))
                .toList();
    }

    /** Cheap bounding-box pre-filter in the database; the exact haversine check happens afterwards. */
    private List<Vehicle> candidates(double lat, double lon, int radius, int threshold, double latitudeDelta) {
        double minLat = lat - latitudeDelta;
        double maxLat = lat + latitudeDelta;
        double longitudeDelta = Geo.longitudeDelta(lat, radius);
        if (longitudeDelta >= 180) {   // the circle reaches a pole: longitude cannot narrow the search
            return vehicles.findByStatusAndBatteryPercentGreaterThanEqualAndLatitudeBetween(
                    VehicleStatus.AVAILABLE, threshold, minLat, maxLat);
        }
        double minLon = lon - longitudeDelta;
        double maxLon = lon + longitudeDelta;
        if (minLon < -180) {           // window spills over the antimeridian to the west
            return vehicles.findInWrappedLongitudeWindow(VehicleStatus.AVAILABLE, threshold, minLat, maxLat,
                    minLon + 360, maxLon);
        }
        if (maxLon > 180) {            // ... or to the east
            return vehicles.findInWrappedLongitudeWindow(VehicleStatus.AVAILABLE, threshold, minLat, maxLat,
                    minLon, maxLon - 360);
        }
        return vehicles.findByStatusAndBatteryPercentGreaterThanEqualAndLatitudeBetweenAndLongitudeBetween(
                VehicleStatus.AVAILABLE, threshold, minLat, maxLat, minLon, maxLon);
    }

    /** Only the label can be changed; status, battery and location are system-controlled. */
    @Transactional
    public Vehicle rename(String id, String newLabel) {
        Vehicle vehicle = fleet.lockVehicle(id);
        String label = newLabel.trim();
        if (label.equals(vehicle.getLabel())) {
            return vehicle;
        }
        if (vehicles.existsByLabel(label)) {
            throw duplicateLabel(label);
        }
        vehicle.rename(label, clock.instant());
        try {
            return vehicles.saveAndFlush(vehicle);
        } catch (DataIntegrityViolationException e) {
            if (isLabelViolation(e)) {
                throw duplicateLabel(label);
            }
            throw e;
        }
    }

    private static ConflictException duplicateLabel(String label) {
        return new ConflictException(ErrorCode.DUPLICATE_VEHICLE_LABEL,
                "A vehicle with label '" + label + "' already exists.");
    }

    // PostgreSQL names the unique constraint on vehicles.label "vehicles_label_key".
    private static boolean isLabelViolation(DataIntegrityViolationException e) {
        String message = e.getMostSpecificCause().getMessage();
        return message != null && message.contains("vehicles_label_key");
    }
}
