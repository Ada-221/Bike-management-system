package com.cebp.location.location;

import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cebp.location.common.GlobalExceptionHandler;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Web layer only (no Docker): validation and response shape of GET /locations/nearby. */
class LocationControllerTest {
    private static final Instant T = Instant.parse("2026-11-10T09:00:00Z");

    private final LocationStore store = mock(LocationStore.class);
    private MockMvc http;

    @BeforeEach
    void setUp() {
        LocationProperties properties = new LocationProperties(100, 500, 15, 1000, 5000, 100, 500);
        http = MockMvcBuilders.standaloneSetup(new LocationController(store, properties))
                .setControllerAdvice(new GlobalExceptionHandler(Clock.fixed(T, ZoneOffset.UTC))).build();
    }

    @Test
    void returnsCandidatesWithDistanceAndDefaults() throws Exception {
        when(store.nearby(48.21, 16.36, 1000, 100))
                .thenReturn(List.of(new NearbyLocation("veh_0001", 48.2101, 16.3601, 14.2, T)));

        http.perform(get("/locations/nearby").param("lat", "48.21").param("lon", "16.36"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].vehicleId").value("veh_0001"))
                .andExpect(jsonPath("$[0].distanceMeters").value(14.2))
                .andExpect(jsonPath("$[0].latitude").value(48.2101));
    }

    @Test
    void passesExplicitRadiusAndLimitThrough() throws Exception {
        http.perform(get("/locations/nearby").param("lat", "0").param("lon", "179.9999")
                .param("radiusMeters", "250").param("limit", "7")).andExpect(status().isOk());
        verify(store).nearby(0.0, 179.9999, 250, 7);
    }

    @Test
    void rejectsBadInputWithTheSharedErrorBodyAndNeverQueries() throws Exception {
        String[][] bad = {
                {"lat", "91", "lat"}, {"lat", "-90.5", "lat"}, {"lon", "181", "lon"}, {"lat", "NaN", "lat"},
                {"radiusMeters", "0", "radiusMeters"}, {"radiusMeters", "5001", "radiusMeters"},
                {"limit", "0", "limit"}, {"limit", "501", "limit"}};
        for (String[] b : bad) {
            java.util.Map<String, String> params = new java.util.LinkedHashMap<>();
            params.put("lat", "10");
            params.put("lon", "10");
            params.put(b[0], b[1]);   // overrides the default of the same name
            var request = get("/locations/nearby");
            params.forEach(request::param);
            http.perform(request).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.details[0].field").value(b[2]));
        }
        http.perform(get("/locations/nearby").param("lat", "10")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        http.perform(get("/locations/nearby").param("lat", "x").param("lon", "1")).andExpect(status().isBadRequest());
        verify(store, never()).nearby(anyDouble(), anyDouble(), anyInt(), anyInt());
    }

    @Test
    void aMalformedVehicleIdIs400AndNeverReachesTheStore() throws Exception {
        http.perform(get("/locations/vehicle-1")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details[0].field").value("vehicleId"));
        http.perform(get("/locations/veh_")).andExpect(status().isBadRequest());
        verify(store, never()).find(anyString());
    }

    @Test
    void aWellFormedVehicleIdThatIsUnknownIsStill404() throws Exception {
        when(store.find("veh_0001")).thenReturn(Optional.empty());
        http.perform(get("/locations/veh_0001")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }
}
