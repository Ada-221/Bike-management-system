package com.cebp.fleet.common;

import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

import com.cebp.fleet.AbstractPostgresIT;
import com.cebp.fleet.zone.ZoneAssigner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Malformed IDs and filters are a 400 that names the field (batch 1). Well-formed IDs that match nothing still
 * behave as before: an empty list or a 404, never a 400.
 */
@AutoConfigureMockMvc
class IdValidationIT extends AbstractPostgresIT {
    private static final String RIDER_UUID = "rider-3f2a9c1e-7b4d-4e8a-9f0a-1c2d3e4f5a6b";

    @Autowired private MockMvc http;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ZoneAssigner zoneAssigner;

    @BeforeEach
    void reset() {
        zoneAssigner.invalidate();
        jdbc.execute("truncate fleet_outbox, rentals, maintenance_records, vehicles, processed_events, zones");
    }

    @Test
    void aMalformedVehicleIdInThePathIs400() throws Exception {
        http.perform(get("/vehicles/vehicle-1")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details[*].field", hasItem("vehicleId")));
    }

    @Test
    void aMalformedZoneFilterOnVehiclesIs400() throws Exception {
        http.perform(get("/vehicles").param("zoneId", "not_a_zone")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.details[*].field", hasItem("zoneId")));
    }

    @Test
    void malformedRentalFiltersAndIdsAre400() throws Exception {
        http.perform(get("/rentals").param("riderId", "driver-1")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.details[*].field", hasItem("riderId")));
        http.perform(get("/rentals").param("vehicleId", "bike")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.details[*].field", hasItem("vehicleId")));
        http.perform(get("/rentals/rent-1")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.details[*].field", hasItem("id")));
    }

    @Test
    void malformedMaintenanceFiltersAndIdsAre400() throws Exception {
        http.perform(get("/maintenance").param("vehicleId", "x")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.details[*].field", hasItem("vehicleId")));
        http.perform(patch("/maintenance/record-1").contentType("application/json")
                        .content("{\"status\":\"RESOLVED\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.details[*].field", hasItem("id")));
    }

    @Test
    void wellFormedIdsThatMatchNothingStillBehaveAsBefore() throws Exception {
        http.perform(get("/vehicles").param("zoneId", "zone_001")).andExpect(status().isOk())
                .andExpect(jsonPath("$", org.hamcrest.Matchers.hasSize(0)));
        http.perform(get("/rentals").param("riderId", RIDER_UUID)).andExpect(status().isOk())
                .andExpect(jsonPath("$", org.hamcrest.Matchers.hasSize(0)));
        http.perform(get("/rentals/rnt_999")).andExpect(status().isNotFound());
    }

    @Test
    void aBlankZoneFilterIsIgnoredNotRejected() throws Exception {
        http.perform(get("/vehicles").param("zoneId", " ")).andExpect(status().isOk());
    }
}
