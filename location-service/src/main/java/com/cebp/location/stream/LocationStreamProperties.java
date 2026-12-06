package com.cebp.location.stream;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Tuning for /locations/stream (prefix "location.stream"). The heartbeat interval is location.sse-heartbeat-seconds. */
@ConfigurationProperties(prefix = "location.stream")
public record LocationStreamProperties(
        @DefaultValue("true") boolean enabled,
        /** How often the dispatcher runs; signals arriving within one window are coalesced. */
        @DefaultValue("100") long dispatchIntervalMs,
        /** Messages a client may have waiting; a client further behind than this is disconnected. */
        @DefaultValue("256") int clientQueueCapacity,
        @DefaultValue("200") int maxClients,
        @DefaultValue("4") int writerThreads) {
}
