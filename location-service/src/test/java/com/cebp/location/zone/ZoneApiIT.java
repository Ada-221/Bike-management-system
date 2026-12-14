package com.cebp.location.zone;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cebp.location.AbstractPostgresIT;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

@AutoConfigureMockMvc
class ZoneApiIT extends AbstractPostgresIT {
    @Autowired private MockMvc http;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void clean() {
        jdbc.execute("truncate zones");
    }

    @Test
    void emptyTableGivesAnEmptyArray() throws Exception {
        http.perform(get("/zones")).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void returnsTheContractShapeOrderedById() throws Exception {
        jdbc.update("""
                insert into zones (id, name, center_latitude, center_longitude, radius_meters)
                values ('zone_002', 'South Station', 48.1858, 16.3758, 800),
                       ('zone_001', 'City Center', 48.2100, 16.3600, 800)
                """);
        http.perform(get("/zones")).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].id").value("zone_001"))
                .andExpect(jsonPath("$[0].name").value("City Center"))
                .andExpect(jsonPath("$[0].centerLatitude").value(48.21))
                .andExpect(jsonPath("$[0].centerLongitude").value(16.36))
                .andExpect(jsonPath("$[0].radiusMeters").value(800))
                .andExpect(jsonPath("$[0].createdAt").doesNotExist())
                .andExpect(jsonPath("$[1].id").value("zone_002"));
    }
}
