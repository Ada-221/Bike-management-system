-- One terminal demand outcome per idempotency key (fleet.demand, REAL source).
-- The first outcome recorded wins; later attempts for the same key are ignored.
CREATE TABLE demand_observations (
    idempotency_key VARCHAR(100) PRIMARY KEY,
    observation_id  VARCHAR(40)  NOT NULL UNIQUE,
    pickup_zone_id  VARCHAR(80)  NOT NULL,
    requested_at    TIMESTAMPTZ  NOT NULL,
    outcome         VARCHAR(20)  NOT NULL CHECK (outcome IN ('COMPLETED', 'UNSERVED')),
    event_id        VARCHAR(40)  NOT NULL,
    recorded_at     TIMESTAMPTZ  NOT NULL DEFAULT now()
);
