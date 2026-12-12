package com.cebp.fleet.demand;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class DemandEventTest {
    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    @Test
    void envelopeAndPayloadHaveExactlyTheFieldsTheConsumerAccepts() throws Exception {
        DemandEvent event = sample("evt_0042");

        JsonNode tree = json.readTree(json.writeValueAsString(event));

        assertThat(names(tree)).containsExactlyInAnyOrder("schemaVersion", "eventType", "eventId", "correlationId",
                "producer", "publishedAt", "payload");
        assertThat(names(tree.get("payload"))).containsExactlyInAnyOrder("observationId", "source",
                "pickupZoneId", "requestedAt", "outcome");
        assertThat(tree.get("publishedAt").asText()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,9})?Z");
        assertThat(tree.get("payload").get("requestedAt").asText()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,9})?Z");
    }

    @Test
    void observationIdIsStableForOneKeyAndDiffersBetweenKeys() {
        assertThat(DemandEvent.observationIdFor("demand-key-1")).matches("obs_[0-9a-f]{32}");
        assertThat(DemandEvent.observationIdFor("demand-key-1")).isEqualTo(DemandEvent.observationIdFor("demand-key-1"));
        assertThat(DemandEvent.observationIdFor("demand-key-1")).isNotEqualTo(DemandEvent.observationIdFor("demand-key-2"));
    }

    @Test
    void stateRevisionIsTheNumberInTheEventId() {
        assertThat(sample("evt_0042").stateRevision()).isEqualTo(42L);
    }

    private static DemandEvent sample(String eventId) {
        return new DemandEvent("1.0", "DemandRecorded", eventId, "corr_test", "fleet-management-service",
                Instant.parse("2026-12-13T10:00:00.5Z"),
                new DemandEvent.Payload(DemandEvent.observationIdFor("demand-key-1"), "REAL", "zone_001",
                        Instant.parse("2026-12-13T09:59:00Z"), "UNSERVED"));
    }

    private static Set<String> names(JsonNode node) {
        Set<String> names = new HashSet<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }
}
