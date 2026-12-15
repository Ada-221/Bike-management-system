package com.cebp.fleet.rental;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cebp.fleet.AbstractPostgresIT;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Over HTTP, with demand on: a refused start must look exactly as it does with demand off (same status, same code),
 * while the refusal is still recorded as UNSERVED in the outbox.
 */
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "fleet.demand.enabled=true",
        "fleet.demand.backfill-interval-ms=3600000",
        "fleet.demand.snapshot-retry-ms=3600000"})
class RentalDemandApiIT extends AbstractPostgresIT {
    private static final String SNAPSHOT = "[{\"id\":\"zone_001\",\"name\":\"Centre\",\"centerLatitude\":48.21,"
            + "\"centerLongitude\":16.36,\"radiusMeters\":300}]";

    @Autowired private MockMvc http;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    @BeforeEach
    void reset() {
        jdbc.execute("truncate fleet_outbox, rentals, maintenance_records, vehicles, processed_events, zones, demand_observations");
        jdbc.update("insert into vehicles (id, label, type, battery_percent, latitude, longitude) "
                + "values ('veh_api1', 'API-1', 'E_BIKE', 10, 48.21, 16.36)");
        jdbc.update("""
                insert into demand_cutover (id, cutover_at, zone_snapshot) values (1, ?, cast(? as jsonb))
                on conflict (id) do update set cutover_at = excluded.cutover_at,
                                               zone_snapshot = excluded.zone_snapshot, backfill_done_at = null
                """, Timestamp.from(Instant.now().minusSeconds(3600)), SNAPSHOT);
    }

    @Test
    void aRefusedStartKeepsItsResponseAndIsRecordedAsUnserved() throws Exception {
        http.perform(post("/rentals").header("Idempotency-Key", "api-demand-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("vehicleId", "veh_api1", "riderId", "rider-a"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("BATTERY_TOO_LOW"))
                .andExpect(jsonPath("$.message").exists());

        assertThat(jdbc.queryForObject("select outcome from demand_observations where idempotency_key = 'api-demand-1'",
                String.class)).isEqualTo("UNSERVED");
        assertThat(jdbc.queryForObject("select count(*) from fleet_outbox where topic = 'fleet.demand'", Integer.class))
                .isEqualTo(1);
    }
}
