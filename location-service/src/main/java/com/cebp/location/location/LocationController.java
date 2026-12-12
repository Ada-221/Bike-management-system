package com.cebp.location.location;

import com.cebp.location.common.ApiError;
import com.cebp.location.common.ApiException;
import com.cebp.location.common.ErrorCode;
import com.cebp.location.common.NotFoundException;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** /api/v1/locations (the base path comes from server.servlet.context-path). */
@RestController
@RequestMapping("/locations")
class LocationController {
    private final LocationStore store;
    private final LocationProperties properties;

    LocationController(LocationStore store, LocationProperties properties) {
        this.store = store;
        this.properties = properties;
    }

    @GetMapping
    List<VehicleLocation> list(@RequestParam(required = false) Integer limit) {
        int effective = limit == null ? properties.listDefaultLimit() : limit;
        if (effective < 1 || effective > properties.listMaxLimit()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, "Request validation failed.",
                    List.of(new ApiError.Detail("limit", "must be between 1 and " + properties.listMaxLimit())));
        }
        return store.list(effective);
    }

    /**
     * Candidates for fleet's GET /vehicles/nearby. Positions are eventually consistent and carry no status or
     * battery: fleet re-checks rentability in its own database.
     */
    @GetMapping("/nearby")
    List<NearbyLocation> nearby(@RequestParam double lat, @RequestParam double lon,
                                @RequestParam(required = false) Integer radiusMeters,
                                @RequestParam(required = false) Integer limit) {
        if (!Double.isFinite(lat) || Math.abs(lat) > 90) throw invalid("lat", "must be between -90 and 90");
        if (!Double.isFinite(lon) || Math.abs(lon) > 180) throw invalid("lon", "must be between -180 and 180");
        int radius = radiusMeters == null ? properties.nearbyDefaultRadiusMeters() : radiusMeters;
        if (radius < 1 || radius > properties.nearbyMaxRadiusMeters()) {
            throw invalid("radiusMeters", "must be between 1 and " + properties.nearbyMaxRadiusMeters());
        }
        int effective = limit == null ? properties.nearbyDefaultLimit() : limit;
        if (effective < 1 || effective > properties.nearbyMaxLimit()) {
            throw invalid("limit", "must be between 1 and " + properties.nearbyMaxLimit());
        }
        return store.nearby(lat, lon, radius, effective);
    }

    private static ApiException invalid(String field, String issue) {
        return new ApiException(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, "Request validation failed.",
                List.of(new ApiError.Detail(field, issue)));
    }

    /** Vehicle IDs as in api/fleet-api.yaml (VehicleId). A malformed one is a 400, never a 404. */
    private static final Pattern VEHICLE_ID = Pattern.compile("^veh_[A-Za-z0-9_-]+$");

    private static String requireVehicleId(String vehicleId) {
        if (!VEHICLE_ID.matcher(vehicleId).matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, "Request validation failed.",
                    List.of(new ApiError.Detail("vehicleId", "has an invalid format")));
        }
        return vehicleId;
    }

    @GetMapping("/{vehicleId}")
    VehicleLocation get(@PathVariable String vehicleId) {
        requireVehicleId(vehicleId);
        return store.find(vehicleId).orElseThrow(() -> new NotFoundException("Location of " + vehicleId + " not found."));
    }
}
