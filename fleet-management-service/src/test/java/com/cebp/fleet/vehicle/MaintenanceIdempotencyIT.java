package com.cebp.fleet.vehicle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cebp.fleet.AbstractPostgresIT;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@AutoConfigureMockMvc
class MaintenanceIdempotencyIT extends AbstractPostgresIT {
    @Autowired private MockMvc http;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    @BeforeEach
    void reset() {
        jdbc.execute("truncate fleet_outbox, rentals, maintenance_records, vehicles, processed_events, zones");
    }

    @Test
    void repeatingResolvedReturnsTheSameRecordAndPublishesNothingNew() throws Exception {
        String record = openFault(register("Retry resolved"));
        JsonNode first = send(resolve(record, "RESOLVED"), 200);
        int eventsAfterFirst = eventCount();

        JsonNode retry = send(resolve(record, "RESOLVED"), 200);

        assertThat(retry).isEqualTo(first);
        assertThat(retry.path("resolvedAt").asText()).isEqualTo(first.path("resolvedAt").asText());
        assertThat(eventCount()).isEqualTo(eventsAfterFirst);
    }

    @Test
    void repeatingInProgressIsAlsoANoOp() throws Exception {
        String record = openFault(register("Retry in progress"));
        JsonNode first = send(resolve(record, "IN_PROGRESS"), 200);
        int eventsAfterFirst = eventCount();

        assertThat(send(resolve(record, "IN_PROGRESS"), 200)).isEqualTo(first);
        assertThat(eventCount()).isEqualTo(eventsAfterFirst);
    }

    @Test
    void aRepeatedRequestDoesNotOverwriteTheDescription() throws Exception {
        String record = openFault(register("Retry description"));
        JsonNode first = send(patch("/maintenance/" + record)
                .content("{\"status\":\"RESOLVED\",\"description\":\"fixed\"}"), 200);

        JsonNode retry = send(patch("/maintenance/" + record)
                .content("{\"status\":\"RESOLVED\",\"description\":\"something else\"}"), 200);

        assertThat(retry).isEqualTo(first);
        assertThat(retry.path("description").asText()).isEqualTo("fixed");
    }

    @Test
    void trulyInvalidTransitionsAreStill409() throws Exception {
        String record = openFault(register("Invalid moves"));
        send(resolve(record, "RESOLVED"), 200);

        assertThat(send(resolve(record, "IN_PROGRESS"), 409).path("code").asText()).isEqualTo("INVALID_STATUS_TRANSITION");
        assertThat(send(resolve(record, "OPEN"), 409).path("code").asText()).isEqualTo("INVALID_STATUS_TRANSITION");
    }

    @Test
    void openIsNeverAValidTargetEvenForAnOpenRecord() throws Exception {
        String record = openFault(register("Open to open"));

        assertThat(send(resolve(record, "OPEN"), 409).path("code").asText()).isEqualTo("INVALID_STATUS_TRANSITION");
    }

    @Test
    void firstResolveStillPublishesExactlyOneEvent() throws Exception {
        String record = openFault(register("One event"));
        int before = eventCount();
        send(resolve(record, "RESOLVED"), 200);
        assertThat(eventCount()).isEqualTo(before + 1);
        http.perform(get("/maintenance").param("status", "RESOLVED")).andExpect(jsonPath("$.length()").value(1));
    }

    private int eventCount() {
        return jdbc.queryForObject(
                "select count(*) from fleet_outbox where body->>'eventType' = 'VehicleMaintenanceChanged'", Integer.class);
    }

    private String register(String label) throws Exception {
        return send(post("/vehicles").content(json.writeValueAsString(Map.of("label", label, "type", "E_BIKE",
                "batteryPercent", 90, "latitude", 48.21, "longitude", 16.36))), 201).path("id").asText();
    }

    private String openFault(String vehicle) throws Exception {
        return send(post("/vehicles/" + vehicle + "/maintenance")
                .content("{\"reason\":\"FAULT\",\"faultCode\":\"BRAKE\"}"), 201).path("id").asText();
    }

    private MockHttpServletRequestBuilder resolve(String record, String status) {
        return patch("/maintenance/" + record).content("{\"status\":\"" + status + "\"}");
    }

    private JsonNode send(MockHttpServletRequestBuilder request, int code) throws Exception {
        String response = http.perform(request.contentType("application/json")).andExpect(status().is(code))
                .andReturn().getResponse().getContentAsString();
        return json.readTree(response);
    }
}
