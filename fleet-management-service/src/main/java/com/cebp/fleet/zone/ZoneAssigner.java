package com.cebp.fleet.zone;

import com.cebp.fleet.common.Geo;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Works out which zone a point is in (decision D8): among the zones whose circle
 * contains the point, the one with the nearest center wins. No match means null.
 *
 * <p>Zones are owned by location-service. The list comes from {@link ZoneCatalog}, which caches it and keeps
 * serving the last known copy when location-service is unavailable. If no copy was ever obtained the point gets
 * no zone (null) and is zoned again by its next location fix: a location-service outage never blocks rentals or
 * telemetry.
 */
@Component
public class ZoneAssigner {

    private final ZoneCatalog catalog;

    @Autowired
    public ZoneAssigner(ZoneCatalog catalog) {
        this.catalog = catalog;
    }

    /** @return the zone id, or null when the point is outside every zone (or zones are not known) */
    public String zoneIdFor(double latitude, double longitude) {
        return nearestContaining(catalog.zones(), latitude, longitude);
    }

    /** Drops the cached zone list; the next lookup asks the zone source again. */
    public void invalidate() {
        catalog.invalidate();
    }

    public static String nearestContaining(List<Zone> candidates, double latitude, double longitude) {
        Zone best = null;
        double bestDistance = Double.MAX_VALUE;
        for (Zone zone : candidates) {
            double distance = Geo.distanceMeters(
                    latitude, longitude, zone.getCenterLatitude(), zone.getCenterLongitude());
            if (distance <= zone.getRadiusMeters() && distance < bestDistance) {
                best = zone;
                bestDistance = distance;
            }
        }
        return best == null ? null : best.getId();
    }
}
