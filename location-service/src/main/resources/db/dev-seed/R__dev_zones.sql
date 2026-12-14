-- DEV ONLY (loaded by the "dev" profile). The demo zones moved here from fleet-management-service UNCHANGED:
-- same ids and coordinates as the fleet-api.yaml examples, the rider app and the MCP zone map (zone_001 / zone_002).
-- Safe to re-run.
-- NOTE: these coordinates are central Vienna, not Timisoara. To move the demo, change them here and in the rider
-- app (RiderLocation.kt), the fleet-api.yaml examples and the smoke scripts together.
INSERT INTO zones (id, name, center_latitude, center_longitude, radius_meters) VALUES
    ('zone_001', 'City Center',   48.2100, 16.3600, 800),
    ('zone_002', 'South Station', 48.1858, 16.3758, 800)
ON CONFLICT (id) DO NOTHING;
