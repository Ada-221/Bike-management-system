package com.cebp.location.stream;

import com.cebp.location.location.LocationStore;
import com.cebp.location.location.VehicleLocation;
import java.util.Collection;
import java.util.List;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class StoreLocationSnapshots implements LocationSnapshots {
    private final LocationStore store;
    private final TransactionTemplate readOnly;

    StoreLocationSnapshots(LocationStore store, PlatformTransactionManager transactions) {
        this.store = store;
        this.readOnly = new TransactionTemplate(transactions);
        this.readOnly.setReadOnly(true);
    }

    @Override
    public List<VehicleLocation> locations(Collection<String> vehicleIds) {
        return readOnly.execute(tx -> store.findAll(vehicleIds));
    }
}
