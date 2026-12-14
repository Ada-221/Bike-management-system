package com.cebp.fleet.stream;

import java.io.IOException;
import java.util.Optional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * GET /api/v1/fleet/stream: Server-Sent Events for the dashboard.
 *
 * | event           | data                | when                                                      |
 * | vehicle.updated | a Vehicle object    | a vehicle row changed (status, battery, location, zone)   |
 * | fleet.status    | a FleetStatus object| after changes, at most once per fleet.stream.status-interval-ms |
 * | heartbeat       | {}                  | on connect and every fleet.sse-heartbeat-seconds           |
 * | resync          | {}                  | changes may have been missed: call GET /fleet/status and /vehicles |
 *
 * Request threads never write to the connection after this method returns: the hub's writer pool does.
 */
@RestController
@ConditionalOnProperty(name = "fleet.stream.enabled", havingValue = "true", matchIfMissing = true)
class FleetStreamController {
    private final FleetStreamHub hub;

    FleetStreamController(FleetStreamHub hub) {
        this.hub = hub;
    }

    @GetMapping(value = "/fleet/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    ResponseEntity<SseEmitter> stream() {
        SseEmitter emitter = new SseEmitter(0L);   // 0 = no timeout; heartbeats keep proxies open
        Optional<FleetStreamHub.Client> client = hub.connect(new EmitterSink(emitter));
        if (client.isEmpty()) {
            return ResponseEntity.status(503).header(HttpHeaders.RETRY_AFTER, "5").build();
        }
        emitter.onCompletion(() -> hub.disconnect(client.get()));
        emitter.onTimeout(() -> hub.disconnect(client.get()));
        emitter.onError(error -> hub.disconnect(client.get()));
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-cache")
                .header("X-Accel-Buffering", "no")   // tells nginx not to buffer the stream
                .body(emitter);
    }

    private record EmitterSink(SseEmitter emitter) implements FleetStreamHub.Sink {
        @Override
        public void send(long id, String event, String json) throws IOException {
            emitter.send(SseEmitter.event().id(Long.toString(id)).name(event).data(json));
        }

        @Override
        public void close() {
            emitter.complete();
        }
    }
}
