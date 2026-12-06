package com.cebp.fleet.vehicle;

import com.cebp.fleet.config.FleetProperties;
import com.cebp.fleet.zone.Zone;
import com.cebp.fleet.zone.ZoneCatalog;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class FleetStatusController {
    record ZoneStatus(String zoneId, String zoneName, long available, long rented, long maintenanceRequired) {}
    record FleetStatus(Instant generatedAt, long totalVehicles, Map<VehicleStatus, Long> countByStatus,
                       long activeRentals, long lowBatteryCount, double averageBatteryPercent, List<ZoneStatus> zones) {}

    private final JdbcTemplate jdbc;
    private final FleetProperties properties;
    private final Clock clock;
    private final ZoneCatalog zoneCatalog;

    @Autowired
    FleetStatusController(JdbcTemplate jdbc, FleetProperties properties, Clock clock, ZoneCatalog zoneCatalog) {
        this.jdbc = jdbc;
        this.properties = properties;
        this.clock = clock;
        this.zoneCatalog = zoneCatalog;
    }

    /** Without a zone catalog every zone is shown with its id as the name. */
    FleetStatusController(JdbcTemplate jdbc, FleetProperties properties, Clock clock) {
        this(jdbc, properties, clock, null);
    }

    private record Counts(long available, long rented, long maintenance) {}

    @GetMapping("/fleet/status")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public FleetStatus status() {
        // Counters come from fleet's own vehicles table. Zone NAMES come from the zone list owned by location-service
        // (cached copy). A zone id missing from that list (or an unreachable location-service with no cached copy)
        // is shown with its id as the name, so the response shape never changes.
        Map<String, Counts> counts = new HashMap<>();
        jdbc.query("""
                select zone_id, count(*) filter (where status = 'AVAILABLE'),
                    count(*) filter (where status = 'RENTED'),
                    count(*) filter (where status = 'MAINTENANCE_REQUIRED')
                from vehicles where zone_id is not null group by zone_id
                """, rs -> {
            counts.put(rs.getString(1), new Counts(rs.getLong(2), rs.getLong(3), rs.getLong(4)));
        });
        Map<String, String> names = new HashMap<>();
        if (zoneCatalog != null) for (Zone zone : zoneCatalog.zones()) names.put(zone.getId(), zone.getName());
        for (String zoneId : counts.keySet()) names.putIfAbsent(zoneId, zoneId);
        List<ZoneStatus> zones = new ArrayList<>();
        names.keySet().stream().sorted().forEach(zoneId -> {
            Counts c = counts.getOrDefault(zoneId, new Counts(0, 0, 0));
            zones.add(new ZoneStatus(zoneId, names.get(zoneId), c.available(), c.rented(), c.maintenance()));
        });
        return jdbc.queryForObject("""
                select count(*) as total, count(*) filter (where status = 'AVAILABLE') as available,
                    count(*) filter (where status = 'RENTED') as rented,
                    count(*) filter (where status = 'MAINTENANCE_REQUIRED') as maintenance,
                    (select count(*) from rentals where status = 'ACTIVE') as active_rentals,
                    count(*) filter (where battery_percent < ?) as low_battery,
                    coalesce(avg(battery_percent), 0) as average
                from vehicles
                """, (rs, row) -> new FleetStatus(clock.instant(), rs.getLong("total"), Map.of(
                    VehicleStatus.AVAILABLE, rs.getLong("available"), VehicleStatus.RENTED, rs.getLong("rented"),
                    VehicleStatus.MAINTENANCE_REQUIRED, rs.getLong("maintenance")), rs.getLong("active_rentals"),
                    rs.getLong("low_battery"), rs.getDouble("average"), zones), properties.minRentableBatteryPercent());
    }
}
