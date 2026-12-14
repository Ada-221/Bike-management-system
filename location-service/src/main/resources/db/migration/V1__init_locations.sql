-- Latest known position per vehicle, built only from Kafka events (fleet.vehicle, fleet.rental).
-- This database is derived data: it can be rebuilt by replaying the topics.
CREATE TABLE vehicle_locations (
    vehicle_id   TEXT PRIMARY KEY,
    latitude     DOUBLE PRECISION NOT NULL CHECK (latitude  BETWEEN -90  AND 90),
    longitude    DOUBLE PRECISION NOT NULL CHECK (longitude BETWEEN -180 AND 180),
    -- Measurement instant shown in the API (microsecond precision, like the fleet database).
    measured_at  TIMESTAMPTZ NOT NULL,
    -- Ordering evidence at full precision: 'measuredAt|publishedAt|eventId'.
    -- NULL means the position is the registration baseline (it loses ties against a real reading).
    order_key    TEXT,
    source       TEXT NOT NULL CHECK (source IN ('REGISTRATION', 'TELEMETRY', 'RETURN')),
    -- A reading can overtake the registration event. It is kept but hidden until the vehicle is registered.
    registered   BOOLEAN NOT NULL DEFAULT FALSE,
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Idempotent consumption: an event id is applied once; the same id with other content is rejected.
CREATE TABLE processed_events (
    event_id     TEXT PRIMARY KEY,
    fingerprint  TEXT NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Live stream (GET /locations/stream): tell listeners which registered vehicle changed.
-- pg_notify inside the writing transaction is delivered only if it commits, in commit order.
-- The payload is only the vehicle id; the stream re-reads the current row.
CREATE OR REPLACE FUNCTION notify_location_changed() RETURNS trigger AS $$
BEGIN
    PERFORM pg_notify('location_changed', NEW.vehicle_id);
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_vehicle_locations_notify
    AFTER INSERT OR UPDATE ON vehicle_locations
    FOR EACH ROW WHEN (NEW.registered)
    EXECUTE FUNCTION notify_location_changed();
