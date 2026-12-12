package com.cebp.fleet.rental;

import com.cebp.fleet.common.ConflictException;
import com.cebp.fleet.common.ErrorCode;
import com.cebp.fleet.demand.DemandRecorder;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.EnumSet;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Starts a rental and, when the start is refused for a demand reason, records it as UNSERVED. This class is not
 * transactional on purpose: RentalService.start has already rolled back when the refusal reaches here, so the
 * demand row is written in its own transaction. The refusal is rethrown unchanged.
 */
@Service
class RentalStarts {
    private static final Logger log = LoggerFactory.getLogger(RentalStarts.class);
    private static final Set<ErrorCode> UNSERVED_REFUSALS =
            EnumSet.of(ErrorCode.VEHICLE_NOT_AVAILABLE, ErrorCode.BATTERY_TOO_LOW);

    private final RentalService rentals;
    private final DemandRecorder demand;
    private final Clock clock;

    RentalStarts(RentalService rentals, DemandRecorder demand, Clock clock) {
        this.rentals = rentals;
        this.demand = demand;
        this.clock = clock;
    }

    RentalService.Start start(String vehicleId, String riderId, String key) {
        Instant requestedAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
        try {
            return rentals.start(vehicleId, riderId, key);
        } catch (ConflictException refusal) {
            if (UNSERVED_REFUSALS.contains(refusal.getCode())) recordRefusal(key, vehicleId, requestedAt);
            throw refusal;
        }
    }

    private void recordRefusal(String key, String vehicleId, Instant requestedAt) {
        try {
            demand.refused(key, vehicleId, requestedAt);
        } catch (RuntimeException failure) {
            // The client still gets its refusal; the observation is lost and logged.
            log.warn("Demand observation for refused start of {} was not recorded", vehicleId, failure);
        }
    }
}
