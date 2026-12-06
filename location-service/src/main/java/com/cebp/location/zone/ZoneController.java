package com.cebp.location.zone;

import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** GET /zones: a plain array of Zone objects, exactly as in fleet-api.yaml. */
@RestController
class ZoneController {
    private final ZoneStore store;

    ZoneController(ZoneStore store) {
        this.store = store;
    }

    @GetMapping("/zones")
    List<Zone> list() {
        return store.list();
    }
}
