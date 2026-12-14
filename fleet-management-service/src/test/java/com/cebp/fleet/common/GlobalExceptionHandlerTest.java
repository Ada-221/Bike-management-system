package com.cebp.fleet.common;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.SQLException;
import java.time.Clock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** Plain unit test (no Docker): each failure type maps to the right status and stable error code. */
class GlobalExceptionHandlerTest {

    @RestController
    static class Boom {
        @GetMapping("/boom/{kind}")
        String boom(@PathVariable String kind) {
            switch (kind) {
                case "optimistic" -> throw new ObjectOptimisticLockingFailureException("Vehicle", "veh_001");
                case "dup-label" -> throw unique("duplicate key value violates unique constraint \"vehicles_label_key\"");
                case "dup-vehicle-rental" -> throw unique("duplicate key value violates unique constraint \"uq_rentals_one_active_per_vehicle\"");
                case "dup-rider-rental" -> throw unique("duplicate key value violates unique constraint \"uq_rentals_one_active_per_rider\"");
                case "dup-other" -> throw unique("duplicate key value violates unique constraint \"something_else\"");
                case "not-null" -> throw new DataIntegrityViolationException("x", new SQLException("null value", "23502"));
                case "lock-timeout" -> throw new CannotAcquireLockException("lock timeout", new SQLException("canceling statement", "55P03"));
                case "no-tx" -> throw new CannotCreateTransactionException("could not open transaction");
                case "no-connection" -> throw new CannotGetJdbcConnectionException("pool exhausted");
                case "query-timeout" -> throw new QueryTimeoutException("statement timeout");
                default -> throw new IllegalStateException("bug");
            }
        }

        private static DuplicateKeyException unique(String message) {
            return new DuplicateKeyException("insert failed", new SQLException(message, "23505"));
        }
    }

    private MockMvc http;

    @BeforeEach
    void setUp() {
        http = MockMvcBuilders.standaloneSetup(new Boom())
                .setControllerAdvice(new GlobalExceptionHandler(Clock.systemUTC())).build();
    }

    @Test
    void optimisticLockFailureIs409ConcurrentModification() throws Exception {
        http.perform(get("/boom/optimistic")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONCURRENT_MODIFICATION"));
    }

    @Test
    void uniqueViolationsAreConflictsWithTheMostSpecificCode() throws Exception {
        http.perform(get("/boom/dup-label")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DUPLICATE_VEHICLE_LABEL"));
        http.perform(get("/boom/dup-vehicle-rental")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("VEHICLE_NOT_AVAILABLE"));
        http.perform(get("/boom/dup-rider-rental")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RIDER_HAS_ACTIVE_RENTAL"));
        http.perform(get("/boom/dup-other")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));
    }

    @Test
    void otherIntegrityViolationsStayInternalErrors() throws Exception {
        http.perform(get("/boom/not-null")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));
    }

    @Test
    void temporaryFailuresAre503WithRetryAfter() throws Exception {
        for (String kind : new String[] {"lock-timeout", "no-tx", "no-connection", "query-timeout"}) {
            http.perform(get("/boom/" + kind)).andExpect(status().isServiceUnavailable())
                    .andExpect(header().string("Retry-After", "1"))
                    .andExpect(jsonPath("$.code").value("SERVICE_BUSY"));
        }
    }

    @Test
    void unknownFailuresAreStill500() throws Exception {
        http.perform(get("/boom/other")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));
    }
}
