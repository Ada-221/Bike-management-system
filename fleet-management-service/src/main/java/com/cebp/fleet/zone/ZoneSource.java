package com.cebp.fleet.zone;

import java.util.List;

/** Where the authoritative zone list comes from: the location service. */
public interface ZoneSource {

    /** @throws ZoneSourceException when the zone list cannot be obtained right now */
    List<Zone> fetch();
}
