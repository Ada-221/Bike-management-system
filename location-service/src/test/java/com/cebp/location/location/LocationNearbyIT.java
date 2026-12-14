package com.cebp.location.location;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cebp.location.AbstractPostgresIT;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

@AutoConfigureMockMvc
class LocationNearbyIT extends AbstractPostgresIT {
    private static final Instant T = Instant.parse("2026-11-10T09:00:00Z");

    @Autowired private MockMvc http;
    @Autowired private LocationEvents events;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void clean() {
        jdbc.execute("truncate vehicle_locations, processed_events");
    }

    private void register(String n, double lat, double lon) {
        String id = "veh_" + n;
        events.consume(id, Events.registered("evt_reg" + n, id, T, lat, lon, T));
    }

    @Test
    void returnsRegisteredVehiclesInsideTheRadiusClosestFirst() throws Exception {
        register("0001", 48.2100, 16.3600);     // distance 0
        register("0002", 48.2140, 16.3600);     // about 445 m north
        register("0003", 48.2200, 16.3600);     // about 1.1 km: outside the default 1000 m radius
        events.consume("veh_ghost", Events.telemetryLocation("evt_ghost", "veh_ghost", T, T, 48.2100, 16.3600));

        http.perform(get("/locations/nearby").param("lat", "48.21").param("lon", "16.36"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].vehicleId").value("veh_0001"))
                .andExpect(jsonPath("$[0].distanceMeters").value(0.0))
                .andExpect(jsonPath("$[1].vehicleId").value("veh_0002"))
                .andExpect(jsonPath("$[1].distanceMeters").value(org.hamcrest.Matchers.closeTo(445, 5)));
    }

    @Test
    void radiusAndLimitApply() throws Exception {
        register("0001", 48.2100, 16.3600);
        register("0002", 48.2140, 16.3600);
        http.perform(get("/locations/nearby").param("lat", "48.21").param("lon", "16.36").param("radiusMeters", "100"))
                .andExpect(jsonPath("$.length()").value(1));
        http.perform(get("/locations/nearby").param("lat", "48.21").param("lon", "16.36").param("limit", "1"))
                .andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].vehicleId").value("veh_0001"));
    }

    @Test
    void followsTheLatestPositionAfterAReading() throws Exception {
        register("0001", 48.2100, 16.3600);
        Instant later = T.plusSeconds(30);
        events.consume("veh_0001", Events.telemetryLocation("evt_move1", "veh_0001", later, later, 48.3000, 16.5000));
        http.perform(get("/locations/nearby").param("lat", "48.21").param("lon", "16.36"))
                .andExpect(jsonPath("$.length()").value(0));
        http.perform(get("/locations/nearby").param("lat", "48.30").param("lon", "16.50"))
                .andExpect(jsonPath("$[0].vehicleId").value("veh_0001"));
    }

    @Test
    void worksAcrossTheAntimeridian() throws Exception {
        register("0001", 0.0, 179.9995);        // east of the line
        register("0002", 0.0, -179.9995);       // west of the line
        register("0003", 0.0, 170.0);           // far away
        http.perform(get("/locations/nearby").param("lat", "0").param("lon", "179.9999").param("radiusMeters", "1000"))
                .andExpect(jsonPath("$.length()").value(2)).andExpect(jsonPath("$[0].vehicleId").value("veh_0001"))
                .andExpect(jsonPath("$[1].vehicleId").value("veh_0002"));
        http.perform(get("/locations/nearby").param("lat", "0").param("lon", "-179.9999").param("radiusMeters", "1000"))
                .andExpect(jsonPath("$.length()").value(2)).andExpect(jsonPath("$[0].vehicleId").value("veh_0002"));
    }

    @Test
    void invalidInputIs400() throws Exception {
        http.perform(get("/locations/nearby").param("lat", "95").param("lon", "16"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }
}
