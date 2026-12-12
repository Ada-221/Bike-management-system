package com.cebp.fleet.demand;

import com.cebp.fleet.event.Topics;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.config.TopicConfig;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

/**
 * Declares fleet.demand when the feature is on. The outbox delivers strictly in order, so a missing topic would
 * block every fleet event behind it; the topic is therefore created here, one partition, kept forever for replay.
 */
@Configuration
@ConditionalOnProperty(name = {"fleet.kafka.enabled", "fleet.demand.enabled"}, havingValue = "true")
class DemandTopicConfig {

    @Bean
    NewTopic fleetDemandTopic() {
        return TopicBuilder.name(Topics.FLEET_DEMAND).partitions(1)
                .config(TopicConfig.RETENTION_MS_CONFIG, "-1").build();
    }
}
