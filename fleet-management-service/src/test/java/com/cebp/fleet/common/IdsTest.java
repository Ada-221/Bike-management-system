package com.cebp.fleet.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class IdsTest {

    @Test
    void acceptsIdsInTheSpecFormats() {
        assertThat(Ids.require("vehicleId", "veh_001", Ids.VEHICLE)).isEqualTo("veh_001");
        assertThat(Ids.require("vehicleId", "veh_a", Ids.VEHICLE)).isEqualTo("veh_a");
        assertThat(Ids.require("zoneId", "zone_stage", Ids.ZONE)).isEqualTo("zone_stage");
        assertThat(Ids.require("id", "rnt_001", Ids.RENTAL)).isEqualTo("rnt_001");
        assertThat(Ids.require("id", "mnt_001", Ids.MAINTENANCE)).isEqualTo("mnt_001");
    }

    @Test
    void rejectsMalformedPathIds() {
        assertThatThrownBy(() -> Ids.require("vehicleId", "vehicle-1", Ids.VEHICLE)).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> Ids.require("vehicleId", "veh_", Ids.VEHICLE)).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> Ids.require("vehicleId", "veh_a b", Ids.VEHICLE)).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> Ids.require("id", "rnt_1/../x", Ids.RENTAL)).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> Ids.require("id", null, Ids.MAINTENANCE)).isInstanceOf(BadRequestException.class);
    }

    @Test
    void acceptsRiderIdsAsClientsSendThem() {
        assertThat(Ids.require("riderId", "rider-demo-1", Ids.RIDER)).isEqualTo("rider-demo-1");
        assertThat(Ids.require("riderId", "rider-1", Ids.RIDER)).isEqualTo("rider-1");
        assertThat(Ids.require("riderId", "rider-a", Ids.RIDER)).isEqualTo("rider-a");
        assertThat(Ids.require("riderId", "rider-3f2a9c1e-7b4d-4e8a-9f0a-1c2d3e4f5a6b", Ids.RIDER))
                .isEqualTo("rider-3f2a9c1e-7b4d-4e8a-9f0a-1c2d3e4f5a6b");
    }

    @Test
    void rejectsRiderIdsOutsideTheRule() {
        assertThatThrownBy(() -> Ids.require("riderId", "rider-", Ids.RIDER)).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> Ids.require("riderId", "driver-1", Ids.RIDER)).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> Ids.require("riderId", "rider-a/b", Ids.RIDER)).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> Ids.require("riderId", "rider-" + "x".repeat(61), Ids.RIDER))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    void absentOrBlankFiltersMeanNoFilter() {
        assertThat(Ids.optional("zoneId", null, Ids.ZONE)).isNull();
        assertThat(Ids.optional("zoneId", "  ", Ids.ZONE)).isEqualTo("  ");
        assertThat(Ids.optional("zoneId", "zone_001", Ids.ZONE)).isEqualTo("zone_001");
        assertThatThrownBy(() -> Ids.optional("zoneId", "zone 001", Ids.ZONE)).isInstanceOf(BadRequestException.class);
    }
}
