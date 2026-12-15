package com.cebp.telemetry;

import java.time.Duration;
import java.util.HashSet;
import java.util.Set;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.annotation.DirtiesContext;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = {"telemetry.simulator.enabled=false", "telemetry.synthetic-demand.enabled=false",
        "logging.level.state.change.logger=WARN", "logging.level.kafka=WARN", "logging.level.org.apache.kafka=WARN"})
@EmbeddedKafka(partitions = 1, topics = {"fleet.vehicle", "fleet.demand"}, kraft = true,
        bootstrapServersProperty = "spring.kafka.bootstrap-servers")
@DirtiesContext
class TelemetryBrokerTest {
    @Autowired EmbeddedKafkaBroker broker;
    @Autowired TelemetryIngestion ingestion;
    @Autowired KafkaTemplate<String, String> kafka;
    @Autowired ObjectMapper json;

    private KafkaConsumer<String, String> consumer(String topic) {
        var config = KafkaTestUtils.consumerProps("test-" + topic, "false", broker);
        var consumer = new KafkaConsumer<>(config, new StringDeserializer(), new StringDeserializer());
        broker.consumeFromAnEmbeddedTopic(consumer, topic);
        return consumer;
    }

    @Test
    void routeSendsCorrelatedPairsAndReturnsToStart() throws Exception {
        var simulator = new TelemetrySimulator(ingestion, "veh_123", "route-following", "", "",
                new SimpleMeterRegistry());
        try (var consumer = consumer("fleet.vehicle")) {
            for (int i = 0; i < 9; i++) simulator.publishContinuousReading();
            var records = KafkaTestUtils.getRecords(consumer, Duration.ofSeconds(15), 18);
            assertEquals(18, records.count());
            var iterator = records.iterator();
            var positions = new HashSet<String>();
            String first = null;
            for (int i = 0; i < 9; i++) {
                var battery = iterator.next();
                var location = iterator.next();
                assertEquals("veh_123", battery.key());
                assertEquals(battery.key(), location.key());
                var b = json.readTree(battery.value());
                var l = json.readTree(location.value());
                assertEquals("VehicleBatteryUpdated", b.required("eventType").asText());
                assertEquals("VehicleLocationUpdated", l.required("eventType").asText());
                assertEquals(b.required("correlationId"), l.required("correlationId"));
                assertEquals(100 - i, b.required("payload").required("batteryPercent").asInt());
                var position = l.required("payload").toString();
                if (i == 0) first = position;
                if (i < 8) assertTrue(positions.add(position));
                else assertEquals(first, position);
            }
        } finally {
            simulator.shutdown();
        }
    }

    @Test
    void syntheticDemandUsesZoneKeyAndBothOutcomes() throws Exception {
        try (var consumer = consumer("fleet.demand")) {
            new SyntheticDemandPublisher(kafka, json, "zone_001", "zone_002", false).run(null);
            var records = KafkaTestUtils.getRecords(consumer, Duration.ofSeconds(15), 2);
            var outcomes = new HashSet<String>();
            for (var record : records) {
                var event = json.readTree(record.value());
                assertEquals("DemandRecorded", event.required("eventType").asText());
                var payload = event.required("payload");
                assertEquals("SYNTHETIC", payload.required("source").asText());
                assertEquals(record.key(), payload.required("pickupZoneId").asText());
                if (record.key().equals("zone_002")) outcomes.add(payload.required("outcome").asText());
            }
            assertEquals(Set.of("UNSERVED", "COMPLETED"), outcomes);
        }
    }
}
