
package com.cebp.telemetry;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "telemetry.simulator.enabled", havingValue = "true")
class TelemetrySimulator implements ApplicationRunner {
    private final TelemetryIngestion ingestion;
    private final String vehicleId;
    private final String scenario;
    private final String fixedStart;
    private final String replayAt;

    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor();

    private static final Logger log = LoggerFactory.getLogger(TelemetrySimulator.class);
    private long published;
    private final Counter successful;
    private final Counter failed;
    private int battery = 100;

    TelemetrySimulator(TelemetryIngestion ingestion,
                       @Value("${telemetry.simulator.vehicle-id:veh_001}") String vehicleId,
                       @Value("${telemetry.simulator.scenario:baseline}") String scenario,
                       @Value("${telemetry.simulator.start-at:}") String fixedStart,
                       @Value("${telemetry.simulator.replay-at:2026-11-05T20:00:00Z}") String replayAt,
                       MeterRegistry registry) {
        this.successful = registry.counter("telemetry.simulator.readings", "scenario", scenario, "result", "success");
        this.failed = registry.counter("telemetry.simulator.readings", "scenario", scenario, "result", "failure");
        this.ingestion = ingestion;
        this.vehicleId = vehicleId;
        this.scenario = scenario;
        this.fixedStart = fixedStart;
        this.replayAt = replayAt;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {

        if ("continuous".equals(scenario) || "route-following".equals(scenario)) {
            runContinuous();
            return;
        }

        if ("replay".equals(scenario)) {
            Instant start = Instant.parse(replayAt);
            for (TelemetryMeasurement reading : TelemetryScenarios.forName(scenario, vehicleId, start)) {
                ingestion.publishReplay(reading, start.plusSeconds(6)).get();
            }
            return;
        }

        Instant start = fixedStart.isBlank() ? Instant.now()
                : Instant.parse(fixedStart);

        if ("fault".equals(scenario)) {
            ingestion.publishFault(vehicleId, start, "BRAKE_SENSOR", "Simulated brake sensor fault").get();
            log.atInfo().addKeyValue("vehicleId", vehicleId).log("fault_published");
            return;
        }

        List<TelemetryMeasurement> readings =
                TelemetryScenarios.forName(scenario, vehicleId, start);

        for (TelemetryMeasurement reading : readings) {
            if ("duplicate-event".equals(scenario)) {
                ingestion.publishExactDuplicateEvents(reading).get();
            } else {
                ingestion.publish(reading).get();
            }

            log.atInfo().addKeyValue("scenario", scenario).addKeyValue("vehicleId", vehicleId)
                    .addKeyValue("measuredAt", reading.measuredAt())
                    .addKeyValue("batteryPercent", reading.batteryPercent()).log("telemetry_published");
        }
    }

    private void runContinuous() {
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                publishContinuousReading();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                scheduler.shutdown();
            } catch (Exception e) {
                log.atWarn().setCause(e).addKeyValue("scenario", scenario).addKeyValue("vehicleId", vehicleId)
                        .addKeyValue("failures", (long) failed.count()).log("telemetry_failed");
            }
        }, 0, 5, TimeUnit.SECONDS);
    }

    void publishContinuousReading() throws Exception {
        Instant now = Instant.now();
        TelemetryMeasurement reading = "route-following".equals(scenario)
                ? TelemetryScenarios.routeReading(vehicleId, now, battery, published)
                : new TelemetryMeasurement(vehicleId, now, battery,
                        new BigDecimal("48.2102"), new BigDecimal("16.3598"));

        // Advance only after both Kafka sends have completed successfully.
        try {
            ingestion.publish(reading).get();
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception error) {
            failed.increment();
            throw error;
        }
        published++;
        successful.increment();
        log.atInfo().addKeyValue("scenario", scenario).addKeyValue("vehicleId", vehicleId)
                .addKeyValue("measuredAt", now).addKeyValue("latitude", reading.latitude())
                .addKeyValue("longitude", reading.longitude()).addKeyValue("batteryPercent", battery)
                .addKeyValue("published", published).addKeyValue("failures", (long) failed.count())
                .log("telemetry_published");
        battery = Math.max(0, battery - 1);
    }

    @PreDestroy
    void shutdown() {
        scheduler.shutdownNow();
    }
}
