package com.cebp.location.zone;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class ZoneStore {
    private final JdbcTemplate jdbc;

    public ZoneStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** All zones, ordered by id. */
    public List<Zone> list() {
        return jdbc.query("""
                select id, name, center_latitude, center_longitude, radius_meters from zones order by id
                """, (rs, row) -> new Zone(rs.getString(1), rs.getString(2), rs.getDouble(3), rs.getDouble(4),
                rs.getInt(5)));
    }
}
