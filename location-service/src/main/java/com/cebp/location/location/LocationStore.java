package com.cebp.location.location;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import com.cebp.location.common.Geo;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * The latest position per vehicle. Every write first tries an insert that does nothing on conflict and
 * otherwise locks the row, so two instances handling events for one vehicle are serialized.
 * Callers run inside a transaction.
 */
@Repository
public class LocationStore {
    private static final RowMapper<VehicleLocation> LOCATION = (rs, row) -> new VehicleLocation(
            rs.getString("vehicle_id"), rs.getDouble("latitude"), rs.getDouble("longitude"),
            rs.getTimestamp("measured_at").toInstant(), rs.getString("source"),
            rs.getTimestamp("updated_at").toInstant());

    private final JdbcTemplate jdbc;

    public LocationStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Applies a position reading (telemetry or the end of a rental).
     * A reading for a vehicle that is not registered yet is kept but stays hidden until it registers.
     *
     * @return true if the stored position changed
     */
    public boolean applyReading(String vehicleId, double latitude, double longitude, MeasurementOrder order,
                                String source, Instant now) {
        Timestamp measured = Timestamp.from(order.measuredAt().truncatedTo(ChronoUnit.MICROS));
        int inserted = jdbc.update("""
                insert into vehicle_locations (vehicle_id, latitude, longitude, measured_at, order_key, source,
                                               registered, updated_at)
                values (?, ?, ?, ?, ?, ?, false, ?)
                on conflict (vehicle_id) do nothing
                """, vehicleId, latitude, longitude, measured, order.encode(), source, Timestamp.from(now));
        if (inserted == 1) return true;

        Stored stored = lock(vehicleId);
        if (!order.wins(stored.orderKey(), stored.measuredAt())) return false;
        jdbc.update("""
                update vehicle_locations set latitude = ?, longitude = ?, measured_at = ?, order_key = ?,
                                             source = ?, updated_at = ?
                where vehicle_id = ?
                """, latitude, longitude, measured, order.encode(), source, Timestamp.from(now), vehicleId);
        return true;
    }

    /**
     * Applies VehicleRegistered: the vehicle becomes visible. The registration position is only a baseline,
     * so a reading that is not older than it wins; an older reading is replaced by the baseline (the fleet
     * service rejects such a reading too).
     *
     * @return true if the stored row changed
     */
    public boolean register(String vehicleId, double latitude, double longitude, Instant baselineAt, Instant now) {
        Instant baseline = baselineAt.truncatedTo(ChronoUnit.MICROS);
        int inserted = jdbc.update("""
                insert into vehicle_locations (vehicle_id, latitude, longitude, measured_at, order_key, source,
                                               registered, updated_at)
                values (?, ?, ?, ?, null, 'REGISTRATION', true, ?)
                on conflict (vehicle_id) do nothing
                """, vehicleId, latitude, longitude, Timestamp.from(baseline), Timestamp.from(now));
        if (inserted == 1) return true;

        Stored stored = lock(vehicleId);
        if (stored.registered()) return false;   // duplicate registration: nothing to do

        // A reading arrived first. Compare at full precision using its ordering evidence.
        Instant readingMeasuredAt = Instant.parse(stored.orderKey().split("\\|", 3)[0]);
        if (!readingMeasuredAt.isBefore(baselineAt)) {
            jdbc.update("update vehicle_locations set registered = true, updated_at = ? where vehicle_id = ?",
                    Timestamp.from(now), vehicleId);
        } else {
            jdbc.update("""
                    update vehicle_locations set latitude = ?, longitude = ?, measured_at = ?, order_key = null,
                                                 source = 'REGISTRATION', registered = true, updated_at = ?
                    where vehicle_id = ?
                    """, latitude, longitude, Timestamp.from(baseline), Timestamp.from(now), vehicleId);
        }
        return true;
    }

    /** A registered vehicle's position, or empty (unknown, or its readings arrived but it never registered). */
    public Optional<VehicleLocation> find(String vehicleId) {
        return jdbc.query("select * from vehicle_locations where vehicle_id = ? and registered",
                LOCATION, vehicleId).stream().findFirst();
    }

    public List<VehicleLocation> list(int limit) {
        return jdbc.query("select * from vehicle_locations where registered order by vehicle_id limit ?",
                LOCATION, limit);
    }

    public List<VehicleLocation> findAll(Collection<String> vehicleIds) {
        if (vehicleIds.isEmpty()) return List.of();
        String marks = String.join(",", vehicleIds.stream().map(id -> "?").toList());
        return jdbc.query("select * from vehicle_locations where registered and vehicle_id in (" + marks + ")",
                LOCATION, vehicleIds.toArray());
    }

    /**
     * Registered vehicles within {@code radiusMeters} of a point, closest first (ties by id). A cheap bounding box
     * (including the antimeridian wrap) narrows the rows in SQL; the exact haversine check happens here.
     */
    public List<NearbyLocation> nearby(double lat, double lon, int radiusMeters, int limit) {
        double minLat = lat - Geo.latitudeDelta(radiusMeters);
        double maxLat = lat + Geo.latitudeDelta(radiusMeters);
        double lonDelta = Geo.longitudeDelta(lat, radiusMeters);
        String sql = "select * from vehicle_locations where registered and latitude between ? and ?";
        List<VehicleLocation> candidates;
        if (lonDelta >= 180) {                       // the circle reaches a pole: longitude cannot narrow it
            candidates = jdbc.query(sql, LOCATION, minLat, maxLat);
        } else if (lon - lonDelta < -180) {          // window spills over the antimeridian to the west
            candidates = jdbc.query(sql + " and (longitude >= ? or longitude <= ?)", LOCATION, minLat, maxLat,
                    lon - lonDelta + 360, lon + lonDelta);
        } else if (lon + lonDelta > 180) {           // ... or to the east
            candidates = jdbc.query(sql + " and (longitude >= ? or longitude <= ?)", LOCATION, minLat, maxLat,
                    lon - lonDelta, lon + lonDelta - 360);
        } else {
            candidates = jdbc.query(sql + " and longitude between ? and ?", LOCATION, minLat, maxLat,
                    lon - lonDelta, lon + lonDelta);
        }
        return candidates.stream()
                .map(v -> new NearbyLocation(v.vehicleId(), v.latitude(), v.longitude(),
                        Geo.distanceMeters(lat, lon, v.latitude(), v.longitude()), v.measuredAt()))
                .filter(n -> n.distanceMeters() <= radiusMeters)
                .sorted(Comparator.comparingDouble(NearbyLocation::distanceMeters)
                        .thenComparing(NearbyLocation::vehicleId))
                .limit(limit).toList();
    }

    private record Stored(boolean registered, String orderKey, Instant measuredAt) {}

    private Stored lock(String vehicleId) {
        return jdbc.queryForObject("""
                select registered, order_key, measured_at from vehicle_locations where vehicle_id = ? for update
                """, (rs, row) -> new Stored(rs.getBoolean(1), rs.getString(2), rs.getTimestamp(3).toInstant()),
                vehicleId);
    }
}
