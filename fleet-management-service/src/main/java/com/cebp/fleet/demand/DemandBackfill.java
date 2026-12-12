package com.cebp.fleet.demand;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Records COMPLETED demand for every completed rental requested in the backfill window that has no observation yet.
 * The observation ID comes from the idempotency key, so running this again, or alongside live recording, never
 * publishes a second outcome. It is marked done only after a full pass with zones available.
 */
@Component
@EnableScheduling
@ConditionalOnProperty(name = "fleet.demand.enabled", havingValue = "true")
public class DemandBackfill {
    private static final Logger log = LoggerFactory.getLogger(DemandBackfill.class);
    private static final int BATCH = 200;
    private static final int MAX_BATCHES_PER_RUN = 50;

    private final JdbcTemplate jdbc;
    private final DemandRecorder recorder;
    private final DemandCutover cutover;

    public DemandBackfill(JdbcTemplate jdbc, DemandRecorder recorder, DemandCutover cutover) {
        this.jdbc = jdbc;
        this.recorder = recorder;
        this.cutover = cutover;
    }

    @Scheduled(fixedDelayString = "${fleet.demand.backfill-interval-ms:60000}")
    void run() {
        try {
            backfill();
        } catch (RuntimeException failure) {
            log.warn("Demand backfill stopped and will resume on the next run", failure);
        }
    }

    /** @return true when the backfill is complete */
    public boolean backfill() {
        if (cutover.backfillDone()) return true;
        Optional<Instant> windowStart = cutover.backfillWindowStart();
        // Never mark the backfill done without zones: without them the pickup zones would be wrong.
        if (windowStart.isEmpty() || cutover.frozenZones().isEmpty()) return false;

        for (int batch = 0; batch < MAX_BATCHES_PER_RUN; batch++) {
            List<String> pending = jdbc.queryForList("""
                    select r.id from rentals r
                    where r.status = 'COMPLETED' and r.idempotency_key is not null and r.started_at >= ?
                      and not exists (select 1 from demand_observations o where o.idempotency_key = r.idempotency_key)
                    order by r.started_at, r.id
                    limit ?
                    """, String.class, Timestamp.from(windowStart.get()), BATCH);
            if (pending.isEmpty()) {
                jdbc.update("update demand_cutover set backfill_done_at = now() where id = 1 and backfill_done_at is null");
                return true;
            }
            for (String rentalId : pending) recorder.completed(rentalId);
        }
        return false;   // more work than one run allows: the next run continues
    }
}
