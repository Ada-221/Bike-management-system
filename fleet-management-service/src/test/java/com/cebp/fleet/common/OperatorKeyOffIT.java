package com.cebp.fleet.common;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cebp.fleet.AbstractPostgresIT;
import com.cebp.fleet.zone.ZoneAssigner;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** The operator key OFF (blank, the default): nothing needs a key, so the behaviour is exactly as before. */
@AutoConfigureMockMvc
@TestPropertySource(properties = "fleet.operator-api-key=")
class OperatorKeyOffIT extends AbstractPostgresIT {

    @Autowired private MockMvc http;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private ZoneAssigner zoneAssigner;

    @BeforeEach
    void reset() {
        zoneAssigner.invalidate();
        jdbc.execute("truncate fleet_outbox, rentals, maintenance_records, vehicles, processed_events, zones");
    }

    @Test
    void writesAndTheUnfilteredRentalListWorkWithoutAnyKey() throws Exception {
        http.perform(post("/vehicles").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of(
                        "label", "OFF-1", "type", "E_BIKE", "latitude", 48.21, "longitude", 16.36, "batteryPercent", 90))))
                .andExpect(status().isCreated());
        http.perform(get("/rentals")).andExpect(status().isOk());
    }
}
