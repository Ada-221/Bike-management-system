package com.cebp.fleet.vehicle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cebp.fleet.AbstractPostgresIT;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** A lock wait is bounded: it fails fast with a lock error (GlobalExceptionHandler turns that into 503 SERVICE_BUSY). */
@TestPropertySource(properties = "fleet.lock-timeout-ms=300")
class LockTimeoutIT extends AbstractPostgresIT {
    private static final String VEHICLE = "veh_lock0001";

    @Autowired private FleetState fleet;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;

    @BeforeEach
    void vehicle() {
        jdbc.execute("truncate fleet_outbox, rentals, maintenance_records, vehicles, processed_events, zones");
        jdbc.update("""
                insert into vehicles (id, label, type, battery_percent, latitude, longitude)
                values (?, 'Lock', 'E_BIKE', 90, 48.21, 16.36)
                """, VEHICLE);
    }

    @Test
    void waitingForALockedVehicleFailsAfterTheConfiguredTimeout() throws Exception {
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> holder = CompletableFuture.runAsync(() ->
                new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                    jdbc.queryForList("select id from vehicles where id = ? for update", VEHICLE);
                    holding.countDown();
                    try {
                        release.await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }));
        try {
            assertThat(holding.await(10, TimeUnit.SECONDS)).isTrue();
            long start = System.nanoTime();

            assertThatThrownBy(() -> new TransactionTemplate(transactions)
                    .executeWithoutResult(tx -> fleet.lockVehicle(VEHICLE)))
                    .isInstanceOf(PessimisticLockingFailureException.class);

            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(10));
        } finally {
            release.countDown();
            holder.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void anUncontendedLockIsStillTaken() {
        new TransactionTemplate(transactions).executeWithoutResult(tx ->
                assertThat(fleet.lockVehicle(VEHICLE).getId()).isEqualTo(VEHICLE));
    }
}
