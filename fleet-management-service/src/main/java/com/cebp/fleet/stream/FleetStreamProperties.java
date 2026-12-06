package com.cebp.fleet.stream;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Tuning for /fleet/stream (prefix "fleet.stream"). The heartbeat interval is fleet.sse-heartbeat-seconds. */
@ConfigurationProperties(prefix = "fleet.stream")
public record FleetStreamProperties(
        @DefaultValue("true") boolean enabled,
        /** How often the dispatcher runs; signals arriving within one window are coalesced. */
        @DefaultValue("100") long dispatchIntervalMs,
        /** Minimum time between two fleet.status messages. */
        @DefaultValue("1000") long statusIntervalMs,
        /** Messages a client may have waiting; a client further behind than this is disconnected. */
        @DefaultValue("256") int clientQueueCapacity,
        @DefaultValue("200") int maxClients,
        @DefaultValue("4") int writerThreads) {
}
