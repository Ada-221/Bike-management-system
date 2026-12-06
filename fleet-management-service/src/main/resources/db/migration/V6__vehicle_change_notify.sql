-- Live stream (GET /fleet/stream): tell listeners which vehicle row changed.
-- pg_notify inside the writing transaction is delivered only if it commits, and in commit order.
-- The payload is only the vehicle id (never data, the 8 KB limit does not matter); the stream re-reads the row.
-- Rejected, stale and duplicate telemetry readings never modify the vehicle (JPA issues no UPDATE for an
-- unchanged entity), so they fire no trigger and nothing is pushed.
-- Numbered V6 because V5 (zone_id_plain_column) is already applied on existing databases.
CREATE OR REPLACE FUNCTION notify_vehicle_changed() RETURNS trigger AS $$
BEGIN
    PERFORM pg_notify('fleet_vehicle_changed', NEW.id);
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_vehicles_notify
    AFTER INSERT OR UPDATE ON vehicles
    FOR EACH ROW
    EXECUTE FUNCTION notify_vehicle_changed();
