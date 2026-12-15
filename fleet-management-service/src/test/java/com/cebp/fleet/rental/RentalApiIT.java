package com.cebp.fleet.rental;

import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.assertj.core.api.Assertions.assertThat;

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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** The rental REST contract over HTTP, with a real database: lifecycle, replays, refusals and validation. */
@AutoConfigureMockMvc
class RentalApiIT extends AbstractPostgresIT {
    @Autowired private MockMvc http;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private ZoneAssigner zoneAssigner;

    @BeforeEach
    void reset() {
        zoneAssigner.invalidate();
        jdbc.execute("truncate fleet_outbox, rentals, maintenance_records, vehicles, processed_events, zones");
        jdbc.update("insert into zones (id, name, center_latitude, center_longitude, radius_meters) "
                + "values ('zone_001', 'Center', 48.21, 16.36, 800)");
        vehicle("veh_rent1", "R-1", "AVAILABLE", 90);
        vehicle("veh_rent2", "R-2", "AVAILABLE", 90);
        vehicle("veh_low", "R-LOW", "AVAILABLE", 10);
        vehicle("veh_busy", "R-BUSY", "RENTED", 90);
    }

    @Test
    void startCreatesARentalAndAReplayWithTheSameKeyReturnsTheSameRental() throws Exception {
        String id = json.readTree(http.perform(start("api-key-0001", "veh_rent1", "rider-a"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andReturn().getResponse().getContentAsString()).get("id").asText();

        http.perform(start("api-key-0001", "veh_rent1", "rider-a"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id));
    }

    @Test
    void aRentalCanBeReadListedAndReturnedAndReturningAgainChangesNothing() throws Exception {
        String id = json.readTree(http.perform(start("api-key-0002", "veh_rent1", "rider-a"))
                .andReturn().getResponse().getContentAsString()).get("id").asText();

        http.perform(get("/rentals/" + id)).andExpect(status().isOk()).andExpect(jsonPath("$.vehicleId").value("veh_rent1"));
        http.perform(get("/rentals").param("riderId", "rider-a"))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].id").value(id));

        http.perform(returnTo(id, 48.21, 16.36)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("COMPLETED"));
        http.perform(returnTo(id, 48.21, 16.36)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("COMPLETED"));
    }

    @Test
    void aRefusedStartReturns409WithItsStableCodeAndCreatesNoRental() throws Exception {
        http.perform(start("api-key-0003", "veh_busy", "rider-a"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("VEHICLE_NOT_AVAILABLE"));
        http.perform(start("api-key-0004", "veh_low", "rider-a"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("BATTERY_TOO_LOW"));

        assertThat(jdbc.queryForObject("select count(*) from rentals", Integer.class)).isZero();
    }

    @Test
    void aRiderWithAnActiveRentalCannotStartAnother() throws Exception {
        http.perform(start("api-key-0005", "veh_rent1", "rider-b")).andExpect(status().isCreated());

        http.perform(start("api-key-0006", "veh_rent2", "rider-b"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RIDER_HAS_ACTIVE_RENTAL"));
    }

    @Test
    void aMissingOrShortIdempotencyKeyIs400() throws Exception {
        http.perform(post("/rentals").contentType(MediaType.APPLICATION_JSON)
                        .content(body("veh_rent1", "rider-a")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("MISSING_IDEMPOTENCY_KEY"));

        http.perform(start("short", "veh_rent1", "rider-a"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details[*].field", hasItem("Idempotency-Key")));
    }

    @Test
    void aMalformedRiderOrVehicleInTheBodyIs400NamingTheField() throws Exception {
        http.perform(start("api-key-0007", "veh_rent1", "driver-1"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details[*].field", hasItem("riderId")));

        http.perform(start("api-key-0008", "vehicle-1", "rider-a"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details[*].field", hasItem("vehicleId")));
    }

    @Test
    void anUnknownRentalIs404() throws Exception {
        http.perform(get("/rentals/rnt_999")).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    private void vehicle(String id, String label, String status, int battery) {
        jdbc.update("insert into vehicles (id, label, type, status, battery_percent, latitude, longitude) "
                + "values (?, ?, 'E_BIKE', ?, ?, 48.21, 16.36)", id, label, status, battery);
    }

    private MockHttpServletRequestBuilder start(String key, String vehicleId, String riderId) throws Exception {
        return post("/rentals").header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(body(vehicleId, riderId));
    }

    private MockHttpServletRequestBuilder returnTo(String rentalId, double latitude, double longitude) throws Exception {
        return post("/rentals/" + rentalId + "/return").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("latitude", latitude, "longitude", longitude)));
    }

    private String body(String vehicleId, String riderId) throws Exception {
        return json.writeValueAsString(Map.of("vehicleId", vehicleId, "riderId", riderId));
    }
}
