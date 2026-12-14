package com.cebp.location.location;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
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
class LocationApiIT extends AbstractPostgresIT {
    private static final Instant T = Instant.parse("2026-11-10T09:00:00Z");

    @Autowired private MockMvc http;
    @Autowired private LocationEvents events;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void seed() {
        jdbc.execute("truncate vehicle_locations, processed_events");
        events.consume("veh_0001", Events.registered("evt_reg01", "veh_0001", T, 45.75, 21.22, T));
        events.consume("veh_0002", Events.registered("evt_reg02", "veh_0002", T, 45.76, 21.23, T));
        // A vehicle that sent a reading but never registered must not show up anywhere.
        events.consume("veh_ghost", Events.telemetryLocation("evt_loc01", "veh_ghost", T, T, 1.0, 1.0));
    }

    @Test
    void listsRegisteredVehiclesOnly() throws Exception {
        http.perform(get("/locations")).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].vehicleId").value("veh_0001"))
                .andExpect(jsonPath("$[1].vehicleId").value("veh_0002"));
    }

    @Test
    void limitIsHonouredAndValidated() throws Exception {
        http.perform(get("/locations").param("limit", "1")).andExpect(jsonPath("$.length()").value(1));
        http.perform(get("/locations").param("limit", "0")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details[0].field").value("limit"));
        http.perform(get("/locations").param("limit", "501")).andExpect(status().isBadRequest());
        http.perform(get("/locations").param("limit", "abc")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void returnsOneVehiclesLocation() throws Exception {
        http.perform(get("/locations/veh_0001")).andExpect(status().isOk())
                .andExpect(jsonPath("$.vehicleId").value("veh_0001"))
                .andExpect(jsonPath("$.latitude").value(45.75))
                .andExpect(jsonPath("$.longitude").value(21.22))
                .andExpect(jsonPath("$.source").value("REGISTRATION"))
                .andExpect(jsonPath("$.measuredAt").exists());
    }

    @Test
    void unknownAndUnregisteredVehiclesAre404WithTheSharedErrorBody() throws Exception {
        http.perform(get("/locations/veh_9999")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        http.perform(get("/locations/veh_ghost")).andExpect(status().isNotFound());
    }

    @Test
    void healthCheckAnswers() throws Exception {
        http.perform(get("/health")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UP"))
                .andExpect(header().exists("X-Correlation-Id"));
    }
}
