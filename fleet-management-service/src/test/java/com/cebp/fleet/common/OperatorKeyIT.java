package com.cebp.fleet.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** The operator key ON: operator writes and the unfiltered rental list need the header. */
@AutoConfigureMockMvc
@TestPropertySource(properties = "fleet.operator-api-key=op-test-key-0001")
class OperatorKeyIT extends AbstractPostgresIT {
    private static final String KEY = "op-test-key-0001";

    @Autowired private MockMvc http;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private ZoneAssigner zoneAssigner;

    @BeforeEach
    void reset() {
        zoneAssigner.invalidate();
        jdbc.execute("truncate fleet_outbox, rentals, maintenance_records, vehicles, processed_events, zones");
        jdbc.update("insert into vehicles (id, label, type, battery_percent, latitude, longitude) "
                + "values ('veh_op1', 'OP-1', 'E_BIKE', 90, 48.21, 16.36)");
    }

    @Test
    void registeringAVehicleWithoutTheKeyIs401AndChangesNothing() throws Exception {
        http.perform(register("OP-NEW")).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        http.perform(register("OP-NEW").header("X-Operator-Key", "wrong-key")).andExpect(status().isUnauthorized());

        assertThat(jdbc.queryForObject("select count(*) from vehicles where label = 'OP-NEW'", Integer.class)).isZero();
    }

    @Test
    void registeringAVehicleWithTheKeyWorks() throws Exception {
        http.perform(register("OP-NEW").header("X-Operator-Key", KEY)).andExpect(status().isCreated());
    }

    @Test
    void renamingAVehicleNeedsTheKey() throws Exception {
        http.perform(patch("/vehicles/veh_op1").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("label", "RENAMED"))))
                .andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForObject("select label from vehicles where id = 'veh_op1'", String.class)).isEqualTo("OP-1");

        http.perform(patch("/vehicles/veh_op1").header("X-Operator-Key", KEY).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("label", "RENAMED"))))
                .andExpect(status().isOk());
    }

    @Test
    void reportingAndResolvingMaintenanceNeedTheKey() throws Exception {
        String body = json.writeValueAsString(Map.of("reason", "MANUAL"));
        http.perform(post("/vehicles/veh_op1/maintenance").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());

        String id = json.readTree(http.perform(post("/vehicles/veh_op1/maintenance")
                        .header("X-Operator-Key", KEY).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).get("id").asText();

        String update = json.writeValueAsString(Map.of("status", "IN_PROGRESS"));
        http.perform(patch("/maintenance/" + id).contentType(MediaType.APPLICATION_JSON).content(update))
                .andExpect(status().isUnauthorized());
        http.perform(patch("/maintenance/" + id).header("X-Operator-Key", KEY)
                        .contentType(MediaType.APPLICATION_JSON).content(update))
                .andExpect(status().isOk());
    }

    @Test
    void theUnfilteredRentalListNeedsTheKeyButARiderFilterDoesNot() throws Exception {
        http.perform(get("/rentals")).andExpect(status().isUnauthorized());
        http.perform(get("/rentals").param("riderId", "rider-a")).andExpect(status().isOk());
        http.perform(get("/rentals").header("X-Operator-Key", KEY)).andExpect(status().isOk());
    }

    @Test
    void theOpenReadsAndRiderRoutesStayOpen() throws Exception {
        http.perform(get("/vehicles")).andExpect(status().isOk());
        http.perform(get("/vehicles/veh_op1")).andExpect(status().isOk());
        http.perform(get("/maintenance")).andExpect(status().isOk());
        http.perform(get("/fleet/status")).andExpect(status().isOk());
    }

    private MockHttpServletRequestBuilder register(String label) throws Exception {
        return post("/vehicles").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of(
                "label", label, "type", "E_BIKE", "latitude", 48.21, "longitude", 16.36, "batteryPercent", 90)));
    }
}
