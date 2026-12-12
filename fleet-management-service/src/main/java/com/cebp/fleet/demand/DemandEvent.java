package com.cebp.fleet.demand;

import com.cebp.fleet.event.OutboxRecord;
import com.fasterxml.jackson.annotation.JsonIgnore;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;

/**
 * DemandRecorded v1.0 on fleet.demand, exactly as the ai-mcp consumer checks it
 * (contracts/ai-mcp/v1/schemas/demand-recorded.schema.json). The consumer rejects extra fields, so the record
 * has exactly seven envelope fields and five payload fields.
 */
public record DemandEvent(String schemaVersion, String eventType, String eventId, String correlationId,
                          String producer, Instant publishedAt, Payload payload) implements OutboxRecord {

    public record Payload(String observationId, String source, String pickupZoneId, Instant requestedAt,
                          String outcome) {}

    /** The same for every retry, backfill and live publication of one idempotency key. */
    public static String observationIdFor(String idempotencyKey) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(idempotencyKey.getBytes(StandardCharsets.UTF_8));
            return "obs_" + HexFormat.of().formatHex(digest).substring(0, 32);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** The outbox order. The number in the event ID is unique across all fleet events (one shared sequence). */
    @JsonIgnore
    @Override
    public long stateRevision() {
        return Long.parseLong(eventId.substring("evt_".length()));
    }
}
