-- Zones (named circular areas) are owned by location-service since Week 4. Fleet and the apps read them through
-- GET /zones; fleet keeps a cached copy and assigns each vehicle's zone itself.
CREATE TABLE zones (
    id                TEXT             PRIMARY KEY CHECK (id ~ '^zone_[A-Za-z0-9_-]+$'),
    name              TEXT             NOT NULL UNIQUE,
    center_latitude   DOUBLE PRECISION NOT NULL CHECK (center_latitude  BETWEEN -90  AND 90),
    center_longitude  DOUBLE PRECISION NOT NULL CHECK (center_longitude BETWEEN -180 AND 180),
    radius_meters     INTEGER          NOT NULL CHECK (radius_meters > 0),
    created_at        TIMESTAMPTZ      NOT NULL DEFAULT now()
);
