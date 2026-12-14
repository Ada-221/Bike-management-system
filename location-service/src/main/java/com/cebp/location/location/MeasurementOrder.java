package com.cebp.location.location;

import java.time.Instant;

/**
 * Orders position readings exactly like the fleet service does: by (measuredAt, publishedAt, eventId),
 * so both services always agree which reading is the latest. Kafka order alone is not enough because
 * measurements can arrive late.
 */
public record MeasurementOrder(Instant measuredAt, Instant publishedAt, String eventId) {

    /**
     * True if this reading should replace the stored one.
     *
     * @param stored   the stored ordering evidence ("measuredAt|publishedAt|eventId"), or null when the
     *                 stored position is only the registration baseline
     * @param baseline the stored measurement instant, used when there is no evidence
     */
    public boolean wins(String stored, Instant baseline) {
        // A registration baseline loses ties against an actual reading.
        if (stored == null) return !measuredAt.isBefore(baseline);

        String[] previous = stored.split("\\|", 3);
        int measured = measuredAt.compareTo(Instant.parse(previous[0]));
        if (measured != 0) return measured > 0;
        int published = publishedAt.compareTo(Instant.parse(previous[1]));
        return published > 0 || (published == 0 && eventId.compareTo(previous[2]) > 0);
    }

    public String encode() {
        return measuredAt + "|" + publishedAt + "|" + eventId;
    }
}
