package com.cebp.location.stream;

import com.cebp.location.location.VehicleLocation;
import java.util.Collection;
import java.util.List;

/** Reads the CURRENT committed positions at push time. The hub never sends data that travelled in a signal. */
public interface LocationSnapshots {

    List<VehicleLocation> locations(Collection<String> vehicleIds);
}
