package com.cebp.fleet.stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.cebp.fleet.AbstractPostgresIT;
import com.cebp.fleet.vehicle.FleetTelemetry;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** The trigger + LISTEN/NOTIFY transport against a real PostgreSQL (needs Docker). */
class PostgresFleetChangeNotifierIT extends AbstractPostgresIT {
    private static final String VEHICLE = "veh_notify01";

    @Value("${spring.datasource.url}") private String url;
    @Value("${spring.datasource.username}") private String user;
    @Value("${spring.datasource.password}") private String password;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private FleetTelemetry telemetry;
    @Autowired private ObjectMapper json;

    private final List<String> signals = new CopyOnWriteArrayList<>();
    private final AtomicInteger resyncs = new AtomicInteger();
    private PostgresFleetChangeNotifier notifier;

    @BeforeEach
    void listen() {
        jdbc.execute("truncate fleet_outbox, rentals, maintenance_records, vehicles, processed_events, zones");
        notifier = new PostgresFleetChangeNotifier(url, user, password);
        notifier.start(new FleetChangeNotifier.Listener() {
            @Override
            public void vehicleChanged(String vehicleId) {
                signals.add(vehicleId);
            }

            @Override
            public void resyncNeeded() {
                resyncs.incrementAndGet();
            }
        });
        await().atMost(Duration.ofSeconds(10)).until(() -> resyncs.get() >= 1);   // listening
    }

    @AfterEach
    void stop() {
        notifier.stop();
    }

    @Test
    void aCommittedInsertSendsOnlyTheVehicleId() {
        insert(VEHICLE);

        await().atMost(Duration.ofSeconds(10)).until(() -> signals.contains(VEHICLE));
        assertThat(signals).containsOnly(VEHICLE);
    }

    @Test
    void aRolledBackChangeSendsNothing() {
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            insert("veh_rolled01");
            tx.setRollbackOnly();
        });
        insert("veh_marker01");   // a later committed change proves the listener is alive and nothing came before it

        await().atMost(Duration.ofSeconds(10)).until(() -> signals.contains("veh_marker01"));
        assertThat(signals).doesNotContain("veh_rolled01");
    }

    @Test
    void manyUpdatesInOneTransactionSendOneSignal() {
        insert(VEHICLE);
        await().atMost(Duration.ofSeconds(10)).until(() -> signals.contains(VEHICLE));
        signals.clear();

        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.update("update vehicles set battery_percent = 70 where id = ?", VEHICLE);
            jdbc.update("update vehicles set battery_percent = 60 where id = ?", VEHICLE);
            jdbc.update("update vehicles set battery_percent = 50 where id = ?", VEHICLE);
        });
        insert("veh_marker02");

        await().atMost(Duration.ofSeconds(10)).until(() -> signals.contains("veh_marker02"));
        assertThat(signals.stream().filter(VEHICLE::equals).count()).isEqualTo(1);
    }

    @Test
    void anAppliedReadingSignalsButDuplicateAndStaleReadingsStaySilent() throws Exception {
        insert(VEHICLE);
        await().atMost(Duration.ofSeconds(10)).until(() -> signals.contains(VEHICLE));
        signals.clear();
        Instant now = Instant.now();

        String fresh = battery("evt_notify_1", now.plusSeconds(10), now, 77);
        telemetry.consume(VEHICLE, fresh);
        await().atMost(Duration.ofSeconds(10)).until(() -> signals.contains(VEHICLE));
        signals.clear();

        telemetry.consume(VEHICLE, fresh);                                           // true duplicate
        telemetry.consume(VEHICLE, battery("evt_notify_2", now.plusSeconds(5), now, 33));   // older than applied: stale
        insert("veh_marker03");

        await().atMost(Duration.ofSeconds(10)).until(() -> signals.contains("veh_marker03"));
        assertThat(signals).doesNotContain(VEHICLE);
    }

    @Test
    void aKilledConnectionIsReestablishedAndTheListenerIsToldToResynchronise() {
        int before = resyncs.get();
        jdbc.queryForList("""
                select pg_terminate_backend(pid) from pg_stat_activity
                where application_name = ? and pid <> pg_backend_pid()
                """, PostgresFleetChangeNotifier.APPLICATION_NAME);

        await().atMost(Duration.ofSeconds(20)).until(() -> resyncs.get() > before);
        insert("veh_after01");
        await().atMost(Duration.ofSeconds(10)).until(() -> signals.contains("veh_after01"));
    }

    private void insert(String id) {
        jdbc.update("""
                insert into vehicles (id, label, type, battery_percent, latitude, longitude)
                values (?, ?, 'E_BIKE', 90, 48.21, 16.36)
                """, id, "L-" + id);
    }

    private String battery(String id, Instant measured, Instant published, int percent) throws Exception {
        return json.writeValueAsString(Map.of("eventType", "VehicleBatteryUpdated", "eventId", id,
                "schemaVersion", "1.0", "vehicleId", VEHICLE, "correlationId", "corr_test",
                "producer", "telemetry-ingestion-service", "measuredAt", measured, "publishedAt", published,
                "payload", Map.of("batteryPercent", percent)));
    }
}
