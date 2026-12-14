package com.cebp.fleet.zone;

import com.cebp.fleet.common.ApiException;
import com.cebp.fleet.common.ErrorCode;
import java.util.Comparator;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * GET /zones (Zone schema in fleet-api.yaml). The zones themselves are owned by location-service; this endpoint
 * serves the cached copy so clients keep using the fleet URL.
 */
@RestController
class ZoneController {
    record ZoneResponse(String id, String name, double centerLatitude, double centerLongitude, int radiusMeters) {}

    private final ZoneCatalog catalog;

    ZoneController(ZoneCatalog catalog) {
        this.catalog = catalog;
    }

    @GetMapping("/zones")
    List<ZoneResponse> list() {
        List<Zone> zones;
        try {
            zones = catalog.requireZones();
        } catch (ZoneSourceException e) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, ErrorCode.SERVICE_BUSY,
                    "The zone list is temporarily unavailable.");
        }
        return zones.stream().sorted(Comparator.comparing(Zone::getId))
                .map(z -> new ZoneResponse(z.getId(), z.getName(), z.getCenterLatitude(), z.getCenterLongitude(),
                        z.getRadiusMeters()))
                .toList();
    }
}
