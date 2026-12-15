-- Cutover of the demand feature: set once, the first time the feature starts (never overwritten).
-- zone_snapshot is frozen the first time zones can be loaded; backfill_done_at is set only after a complete pass
-- over the backfill window with zones available.
CREATE TABLE demand_cutover (
    id               SMALLINT    PRIMARY KEY CHECK (id = 1),
    cutover_at       TIMESTAMPTZ NOT NULL,
    zone_snapshot    JSONB,
    backfill_done_at TIMESTAMPTZ
);
