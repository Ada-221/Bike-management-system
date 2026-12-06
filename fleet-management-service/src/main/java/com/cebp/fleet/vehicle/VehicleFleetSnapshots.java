package com.cebp.fleet.vehicle;

import com.cebp.fleet.stream.FleetSnapshots;
import com.cebp.fleet.vehicle.dto.VehicleResponse;
import java.util.Collection;
import java.util.List;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Feeds the stream hub with CURRENT committed state: the same mapper and the same status query as the REST API. */
@Component
class VehicleFleetSnapshots implements FleetSnapshots {
    private final VehicleRepository vehicles;
    private final VehicleMapper mapper;
    private final FleetStatusController statusController;
    private final TransactionTemplate readOnly;

    VehicleFleetSnapshots(VehicleRepository vehicles, VehicleMapper mapper, FleetStatusController statusController,
                          PlatformTransactionManager transactions) {
        this.vehicles = vehicles;
        this.mapper = mapper;
        this.statusController = statusController;
        this.readOnly = new TransactionTemplate(transactions);
        this.readOnly.setReadOnly(true);
    }

    @Override
    public List<VehicleResponse> vehicles(Collection<String> vehicleIds) {
        return readOnly.execute(tx -> vehicles.findAllById(vehicleIds).stream().map(mapper::toResponse).toList());
    }

    @Override
    public Object status() {
        return statusController.status();
    }
}
