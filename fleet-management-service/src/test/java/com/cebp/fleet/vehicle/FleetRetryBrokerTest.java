package com.cebp.fleet.vehicle;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.KafkaMessageListenerContainer;
import org.springframework.kafka.listener.MessageListener;
import org.springframework.kafka.test.EmbeddedKafkaKraftBroker;
import org.springframework.kafka.test.utils.ContainerTestUtils;
import org.springframework.kafka.test.utils.KafkaTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FleetRetryBrokerTest {
    @Test
    void retriesTemporaryFailureAndRoutesInvalidRecordBeforeContinuing() throws Exception {
        String topic = "fleet.vehicle";
        String dlt = "fleet.vehicle.DLT";
        String key = "veh_001";
        var telemetry = mock(FleetTelemetry.class);
        var listener = new FleetTelemetryListener(telemetry);
        var attempts = new AtomicInteger();
        var done = new CountDownLatch(1);
        doAnswer(call -> {
            if (attempts.incrementAndGet() == 1) throw new IllegalStateException("temporary failure");
            return null;
        }).when(telemetry).consume(key, "retry-me");
        doThrow(new IllegalArgumentException("invalid JSON")).when(telemetry).consume(key, "{bad");
        doAnswer(call -> { done.countDown(); return null; }).when(telemetry).consume(key, "after");

        var broker = new EmbeddedKafkaKraftBroker(1, 1, topic, dlt);
        broker.afterPropertiesSet();
        try {
            var producer = new DefaultKafkaProducerFactory<String, String>(
                    KafkaTestUtils.producerProps(broker), new StringSerializer(), new StringSerializer());
            var kafka = new KafkaTemplate<>(producer);
            var factory = new DefaultKafkaConsumerFactory<String, String>(
                    KafkaTestUtils.consumerProps("fleet-test", "false", broker),
                    new StringDeserializer(), new StringDeserializer());
            var container = new KafkaMessageListenerContainer<>(factory, new ContainerProperties(topic));
            container.setCommonErrorHandler(listener.fleetKafkaErrorHandler(kafka, true, 100));
            container.setupMessageListener((MessageListener<String, String>) listener::consume);
            try (var consumer = new KafkaConsumer<String, String>(
                    KafkaTestUtils.consumerProps("dlt-check", "false", broker),
                    new StringDeserializer(), new StringDeserializer())) {
                broker.consumeFromAnEmbeddedTopic(consumer, dlt);
                container.start();
                ContainerTestUtils.waitForAssignment(container, 1);
                for (String value : new String[]{"retry-me", "{bad", "after"}) {
                    kafka.send(topic, key, value).get(10, TimeUnit.SECONDS);
                }
                assertTrue(done.await(20, TimeUnit.SECONDS), "Consumer did not reach the next record");
                var record = KafkaTestUtils.getSingleRecord(consumer, dlt, Duration.ofSeconds(10));
                assertEquals("{bad", record.value());
                assertEquals(key, record.key());
                assertEquals(2, attempts.get());
                verify(telemetry, times(1)).consume(key, "{bad");
            } finally {
                container.stop();
                producer.destroy();
            }
        } finally {
            broker.destroy();
        }
    }
}
