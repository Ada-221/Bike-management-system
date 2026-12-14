package com.cebp.fleet.stream;

import com.cebp.fleet.vehicle.dto.VehicleResponse;
import java.util.Collection;
import java.util.List;

/** Reads the CURRENT committed state at push time. The hub never sends data that travelled in a signal. */
public interface FleetSnapshots {

    /** The current vehicles with these ids (ids that no longer exist are simply absent). */
    List<VehicleResponse> vehicles(Collection<String> vehicleIds);

    /** The FleetStatus object of GET /fleet/status, serialised by the hub as JSON. */
    Object status();
}
