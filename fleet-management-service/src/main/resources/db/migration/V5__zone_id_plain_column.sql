-- Zones are now owned by location-service. vehicles.zone_id stays as a plain column: no data is changed or lost,
-- fleet keeps the zone id it computed for each vehicle, it just no longer requires the zone to exist locally.
--
-- The foreign key is found by looking at the catalog, not by assuming its generated name.
DO $$
DECLARE
    fk text;
BEGIN
    FOR fk IN
        SELECT c.conname
        FROM pg_constraint c
        JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = ANY (c.conkey)
        WHERE c.conrelid = 'vehicles'::regclass
          AND c.contype = 'f'
          AND a.attname = 'zone_id'
    LOOP
        EXECUTE format('ALTER TABLE vehicles DROP CONSTRAINT %I', fk);
    END LOOP;
END
$$;

-- The zones table is kept (nothing dropped). With location-service enabled it is no longer read.
COMMENT ON TABLE zones IS 'DEPRECATED: zones are owned by location-service. Read only when fleet.location-service.base-url is empty.';
