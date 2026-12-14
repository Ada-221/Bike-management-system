package com.cebp.location.location;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.stereotype.Component;
import org.springframework.util.backoff.FixedBackOff;

/** Reads the two existing topics with its own consumer group. Off unless location.kafka.enabled=true. */
@Component
@ConditionalOnProperty(name = "location.kafka.enabled", havingValue = "true")
class LocationKafkaListener {
    private final LocationEvents events;

    LocationKafkaListener(LocationEvents events) {
        this.events = events;
    }

    @KafkaListener(topics = {Topics.FLEET_VEHICLE, Topics.FLEET_RENTAL})
    void consume(ConsumerRecord<String, String> record) {
        try {
            events.consume(record.key(), record.value());
        } catch (RuntimeException e) {
            throw new IllegalStateException("Location event failed at " + record.topic() + "["
                    + record.partition() + "] offset " + record.offset(), e);
        }
    }

    /** Same policy as the fleet service: keep retrying (nothing is skipped silently). Dead-letter policy is still open. */
    @Bean
    CommonErrorHandler locationKafkaErrorHandler() {
        return new DefaultErrorHandler(new FixedBackOff(5000, FixedBackOff.UNLIMITED_ATTEMPTS));
    }
}
