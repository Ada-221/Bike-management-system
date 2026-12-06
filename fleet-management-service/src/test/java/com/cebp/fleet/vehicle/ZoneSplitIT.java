package com.cebp.fleet.vehicle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cebp.fleet.AbstractPostgresIT;
import com.cebp.fleet.zone.ZoneCatalog;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Zones moved to location-service. These tests run with the integration switched off (see
 * src/test/resources/application.properties), so zone names come from the local zones table.
 */
@AutoConfigureMockMvc
class ZoneSplitIT extends AbstractPostgresIT {
    @Autowired private MockMvc http;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ZoneCatalog zoneCatalog;
    @Autowired private javax.sql.DataSource datasource;

    @BeforeEach
    void reset() {
        jdbc.execute("truncate fleet_outbox, rentals, maintenance_records, vehicles, processed_events, zones");
        zoneCatalog.invalidate();
    }

    private void vehicle(String id, String zone, String status) {
        jdbc.update("""
                insert into vehicles (id, label, type, status, battery_percent, latitude, longitude, zone_id)
                values (?, ?, 'E_BIKE', ?, 80, 48.21, 16.36, ?)
                """, id, "L-" + id, status, zone);
    }

    @Test
    void fleetStatusShowsZoneNamesFromTheZoneListAndKeepsItsShape() throws Exception {
        jdbc.update("""
                insert into zones (id, name, center_latitude, center_longitude, radius_meters)
                values ('zone_001', 'City Center', 48.21, 16.36, 800), ('zone_002', 'South Station', 48.18, 16.37, 800)
                """);
        vehicle("veh_001", "zone_001", "AVAILABLE");
        vehicle("veh_002", "zone_001", "MAINTENANCE_REQUIRED");

        http.perform(get("/fleet/status")).andExpect(status().isOk())
                .andExpect(jsonPath("$.zones.length()").value(2))
                .andExpect(jsonPath("$.zones[0].zoneId").value("zone_001"))
                .andExpect(jsonPath("$.zones[0].zoneName").value("City Center"))
                .andExpect(jsonPath("$.zones[0].available").value(1))
                .andExpect(jsonPath("$.zones[0].rented").value(0))
                .andExpect(jsonPath("$.zones[0].maintenanceRequired").value(1))
                .andExpect(jsonPath("$.zones[1].zoneName").value("South Station"))
                .andExpect(jsonPath("$.zones[1].available").value(0))
                .andExpect(jsonPath("$.totalVehicles").value(2));
    }

    @Test
    void aVehicleInAZoneThatIsNotInTheZoneListStillShowsUpWithTheIdAsName() throws Exception {
        vehicle("veh_001", "zone_gone", "AVAILABLE");
        http.perform(get("/fleet/status")).andExpect(status().isOk())
                .andExpect(jsonPath("$.zones.length()").value(1))
                .andExpect(jsonPath("$.zones[0].zoneId").value("zone_gone"))
                .andExpect(jsonPath("$.zones[0].zoneName").value("zone_gone"))
                .andExpect(jsonPath("$.zones[0].available").value(1));
    }

    @Test
    void zoneIdIsNoLongerAForeignKey() {
        vehicle("veh_001", "zone_that_does_not_exist_locally", "AVAILABLE");
        assertThat(jdbc.queryForObject("select zone_id from vehicles where id = 'veh_001'", String.class))
                .isEqualTo("zone_that_does_not_exist_locally");
    }

    @Test
    void migrationV5DropsTheForeignKeyWithoutLosingData() {
        String schema = "zone_split";
        Flyway.configure().dataSource(datasource).schemas(schema).target("3").load().migrate();   // V4 does not exist; the FK is still there at V3
        jdbc.update("""
                insert into zone_split.zones (id, name, center_latitude, center_longitude, radius_meters)
                values ('zone_001', 'City Center', 48.21, 16.36, 800)
                """);
        jdbc.update("""
                insert into zone_split.vehicles (id, label, type, battery_percent, latitude, longitude, zone_id)
                values ('veh_001', 'Old', 'E_BIKE', 80, 48.21, 16.36, 'zone_001')
                """);
        // The foreign key exists before V5 ...
        assertThat(foreignKeys(schema)).isEqualTo(1);

        Flyway.configure().dataSource(datasource).schemas(schema).load().migrate();

        // ... and is gone afterwards, while the vehicle, its zone id and the zones table are untouched.
        assertThat(foreignKeys(schema)).isZero();
        assertThat(jdbc.queryForObject("select zone_id from zone_split.vehicles where id = 'veh_001'", String.class))
                .isEqualTo("zone_001");
        assertThat(jdbc.queryForObject("select count(*) from zone_split.zones", Integer.class)).isEqualTo(1);
        jdbc.update("""
                insert into zone_split.vehicles (id, label, type, battery_percent, latitude, longitude, zone_id)
                values ('veh_002', 'New', 'E_BIKE', 80, 48.21, 16.36, 'zone_unknown')
                """);
    }

    private int foreignKeys(String schema) {
        return jdbc.queryForObject("""
                select count(*) from information_schema.table_constraints
                where table_schema = ? and table_name = 'vehicles' and constraint_type = 'FOREIGN KEY'
                """, Integer.class, schema);
    }
}
