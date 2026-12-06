package com.cebp.fleet.location;

import com.cebp.fleet.zone.ZoneRepository;
import com.cebp.fleet.zone.ZoneSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Chooses where the zone list comes from.
 *
 * <ul>
 *   <li>Normal: location-service (fleet.location-service.base-url is set; this is the default).</li>
 *   <li>Integration switched off (base-url empty): the legacy local {@code zones} table, which V5 keeps. This is
 *       a rollback switch and what the Docker-based integration tests use; it is not a second source in normal
 *       operation.</li>
 * </ul>
 */
@Configuration
class ZoneSourceConfig {

    @Bean
    ZoneSource zoneSource(LocationServiceProperties properties, LocationServiceClient client,
                          ZoneRepository legacyZones) {
        return properties.enabled() ? client::zones : legacyZones::findAll;
    }
}
