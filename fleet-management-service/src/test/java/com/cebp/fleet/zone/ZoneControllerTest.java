package com.cebp.fleet.zone;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cebp.fleet.common.GlobalExceptionHandler;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** GET /zones on the fleet URL (served from the cached copy of location-service's zones). No Docker. */
class ZoneControllerTest {
    private static final Zone A = new Zone("zone_001", "City Center", 48.21, 16.36, 800);
    private static final Zone B = new Zone("zone_002", "South Station", 48.1858, 16.3758, 800);

    private MockMvc http(ZoneSource source) {
        ZoneCatalog catalog = new ZoneCatalog(source, 60, System::nanoTime, Runnable::run);
        return MockMvcBuilders.standaloneSetup(new ZoneController(catalog))
                .setControllerAdvice(new GlobalExceptionHandler(
                        Clock.fixed(Instant.parse("2026-11-10T09:00:00Z"), ZoneOffset.UTC))).build();
    }

    @Test
    void returnsTheContractShapeOrderedById() throws Exception {
        http(() -> List.of(B, A)).perform(get("/zones")).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].id").value("zone_001"))
                .andExpect(jsonPath("$[0].name").value("City Center"))
                .andExpect(jsonPath("$[0].centerLatitude").value(48.21))
                .andExpect(jsonPath("$[0].centerLongitude").value(16.36))
                .andExpect(jsonPath("$[0].radiusMeters").value(800))
                .andExpect(jsonPath("$[0].createdAt").doesNotExist())
                .andExpect(jsonPath("$[1].id").value("zone_002"));
    }

    @Test
    void noZonesIsAnEmptyArray() throws Exception {
        http(List::of).perform(get("/zones")).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void unavailableLocationServiceWithoutACachedCopyIs503ServiceBusy() throws Exception {
        http(() -> {
            throw new ZoneSourceException("down");
        }).perform(get("/zones")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("SERVICE_BUSY"));
    }
}
