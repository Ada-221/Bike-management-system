package com.cebp.telemetry;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
@ConditionalOnProperty(name = "telemetry.synthetic-demand.enabled", havingValue = "true")
class SyntheticDemandPublisher implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(SyntheticDemandPublisher.class);
    private final KafkaTemplate<String, String> kafka;
    private final ObjectMapper json;
    private final String center;
    private final String target;
    private final boolean seedPriorHour;
    private Instant nextMinute;

    SyntheticDemandPublisher(KafkaTemplate<String, String> kafka, ObjectMapper json,
                             @Value("${telemetry.synthetic-demand.center-zone:zone_001}") String center,
                             @Value("${telemetry.synthetic-demand.target-zone:zone_002}") String target,
                             @Value("${telemetry.synthetic-demand.seed-prior-hour:false}") boolean seedPriorHour) {
        if (center.equals(target) || !center.matches("zone_[A-Za-z0-9][A-Za-z0-9_-]{2,63}")
                || !target.matches("zone_[A-Za-z0-9][A-Za-z0-9_-]{2,63}")) {
            throw new IllegalArgumentException("Synthetic demand requires distinct backend zone IDs");
        }
        this.kafka = kafka;
        this.json = json;
        this.center = center;
        this.target = target;
        this.seedPriorHour = seedPriorHour;
    }

    @Override
    public synchronized void run(ApplicationArguments args) {
        Instant now = Instant.now();
        nextMinute = seedPriorHour ? now.truncatedTo(ChronoUnit.HOURS).minus(1, ChronoUnit.HOURS)
                : now.truncatedTo(ChronoUnit.MINUTES);
        tick();
    }

    @Scheduled(cron = "0 * * * * *", zone = "UTC")
    synchronized void tick() {
        Instant through = Instant.now().truncatedTo(ChronoUnit.MINUTES);
        while (nextMinute != null && !nextMinute.isAfter(through)) {
            try {
                publish(nextMinute, target, "UNSERVED");
                publish(nextMinute, target, "COMPLETED");
                if (nextMinute.equals(nextMinute.truncatedTo(ChronoUnit.HOURS))) {
                    publish(nextMinute, center, "COMPLETED");
                    publish(nextMinute, "area_outside", "UNSERVED");
                }
                nextMinute = nextMinute.plus(1, ChronoUnit.MINUTES);
            } catch (Exception error) {
                if (error instanceof InterruptedException) Thread.currentThread().interrupt();
                LOG.warn("Synthetic demand pending for {}", nextMinute, error);
                return;
            }
        }
    }

    private void publish(Instant minute, String zone, String outcome) throws Exception {
        // Synthetic observations have a logical publication time and reproducible retry identities.
        String identity = UUID.nameUUIDFromBytes(("synthetic-demand-v1:" + minute + ":" + zone + ":" + outcome)
                .getBytes(StandardCharsets.UTF_8)).toString();
        String event = json.writeValueAsString(Map.of(
                "schemaVersion", "1.0", "eventType", "DemandRecorded", "eventId", "evt_" + identity,
                "correlationId", "corr_" + identity, "producer", "telemetry-ingestion-service",
                "publishedAt", minute.toString(), "payload", Map.of(
                        "observationId", "obs_" + identity, "source", "SYNTHETIC", "pickupZoneId", zone,
                        "requestedAt", minute.toString(), "outcome", outcome)));
        kafka.send("fleet.demand", zone, event).get(10, TimeUnit.SECONDS);
    }
}
