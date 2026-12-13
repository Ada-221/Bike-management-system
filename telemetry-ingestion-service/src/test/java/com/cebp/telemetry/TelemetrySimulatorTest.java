
package com.cebp.telemetry;

import java.time.Instant;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class TelemetrySimulatorTest {
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @Test
    void simulatorUsesConfiguredVehicleAndReplaysOldMeasurementLast() throws Exception {
        TelemetryIngestion ingestion = mock(TelemetryIngestion.class);

        when(ingestion.publish(any(TelemetryMeasurement.class)))
                .thenReturn(CompletableFuture.completedFuture(null));

        var simulator = new TelemetrySimulator(
                ingestion, "veh_123", "out-of-order",
                "2026-11-22T10:00:00Z", "", registry);

        simulator.run(null);

        ArgumentCaptor<TelemetryMeasurement> readings =
                ArgumentCaptor.forClass(TelemetryMeasurement.class);

        verify(ingestion, times(3)).publish(readings.capture());

        var sent = readings.getAllValues();

        assertTrue(sent.stream().allMatch(r -> "veh_123".equals(r.vehicleId())));
        assertTrue(sent.get(2).measuredAt().isBefore(sent.get(1).measuredAt()));
        assertEquals(Instant.parse("2026-11-22T10:00:00Z"),
                sent.get(1).measuredAt());
    }

    @Test
    void duplicateScenarioUsesExactEventReplayPath() throws Exception {
        TelemetryIngestion ingestion = mock(TelemetryIngestion.class);

        when(ingestion.publishExactDuplicateEvents(any(TelemetryMeasurement.class)))
                .thenReturn(CompletableFuture.completedFuture(null));

        new TelemetrySimulator(
                ingestion, "veh_001", "duplicate-event",
                "2026-11-22T10:00:00Z", "", registry).run(null);

        verify(ingestion).publishExactDuplicateEvents(any(TelemetryMeasurement.class));
        verify(ingestion, never()).publish(any(TelemetryMeasurement.class));
    }

    // Week 4: Continuous telemetry test

    @Test
    void continuousTelemetryPublishesDecreasingBatteryLevels() throws Exception {
        TelemetryIngestion ingestion = mock(TelemetryIngestion.class);

        when(ingestion.publish(any(TelemetryMeasurement.class)))
                .thenReturn(CompletableFuture.completedFuture(null));

        var simulator = new TelemetrySimulator(
                ingestion, "veh_001", "continuous", "", "", registry);

        try {
            simulator.publishContinuousReading();
            simulator.publishContinuousReading();
            simulator.publishContinuousReading();

            ArgumentCaptor<TelemetryMeasurement> readings =
                    ArgumentCaptor.forClass(TelemetryMeasurement.class);

            verify(ingestion, times(3)).publish(readings.capture());

            var sent = readings.getAllValues();

            assertEquals(100, sent.get(0).batteryPercent());
            assertEquals(99, sent.get(1).batteryPercent());
            assertEquals(98, sent.get(2).batteryPercent());

            assertTrue(sent.stream()
                    .allMatch(r -> "veh_001".equals(r.vehicleId())));

        } finally {
            simulator.shutdown();
        }
    }

    @Test
    void routeMovesThroughEightPointsAndLoops() throws Exception {
        var ingestion = mock(TelemetryIngestion.class);
        when(ingestion.publish(any())).thenReturn(CompletableFuture.completedFuture(null));
        var simulator = new TelemetrySimulator(ingestion, "veh_123", "route-following", "", "", registry);
        for (int i = 0; i < 9; i++) simulator.publishContinuousReading();

        var captor = ArgumentCaptor.forClass(TelemetryMeasurement.class);
        verify(ingestion, times(9)).publish(captor.capture());
        var sent = captor.getAllValues();
        var positions = new java.util.HashSet<String>();
        for (int i = 0; i < 8; i++) {
            var reading = sent.get(i);
            TelemetryValidator.validate(reading);
            assertEquals("veh_123", reading.vehicleId());
            assertEquals(100 - i, reading.batteryPercent());
            assertTrue(positions.add(reading.latitude() + "," + reading.longitude()));
        }
        assertEquals(sent.get(0).latitude(), sent.get(8).latitude());
        assertEquals(sent.get(0).longitude(), sent.get(8).longitude());
        assertEquals(92, sent.get(8).batteryPercent());
    }

    @Test
    void failedPublishDoesNotSkipRoutePointOrDrainBattery() throws Exception {
        var ingestion = mock(TelemetryIngestion.class);
        when(ingestion.publish(any()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("offline")))
                .thenReturn(CompletableFuture.completedFuture(null));
        var simulator = new TelemetrySimulator(ingestion, "veh_001", "route-following", "", "", registry);
        assertThrows(java.util.concurrent.ExecutionException.class, simulator::publishContinuousReading);
        simulator.publishContinuousReading();
        var captor = ArgumentCaptor.forClass(TelemetryMeasurement.class);
        verify(ingestion, times(2)).publish(captor.capture());
        var sent = captor.getAllValues();
        assertEquals(sent.get(0).latitude(), sent.get(1).latitude());
        assertEquals(sent.get(0).longitude(), sent.get(1).longitude());
        assertEquals(100, sent.get(1).batteryPercent());
        for (String result : java.util.List.of("success", "failure")) {
            assertEquals(1.0, registry.get("telemetry.simulator.readings")
                    .tags("scenario", "route-following", "result", result).counter().count());
        }
    }

    @Test
    void routeScenarioStartsScheduledPublishing() throws Exception {
        var ingestion = mock(TelemetryIngestion.class);
        when(ingestion.publish(any())).thenReturn(CompletableFuture.completedFuture(null));
        var simulator = new TelemetrySimulator(ingestion, "veh_123", "route-following", "", "", registry);
        try {
            simulator.run(null);
            verify(ingestion, timeout(2000)).publish(any());
        } finally {
            simulator.shutdown();
        }
    }
}
