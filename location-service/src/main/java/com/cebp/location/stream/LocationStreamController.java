package com.cebp.location.stream;

import java.io.IOException;
import java.util.Optional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * GET /api/v1/locations/stream: Server-Sent Events for the live map.
 *
 * | event            | data                                  | when                                           |
 * | location.updated | a Location object                     | a registered vehicle's position changed         |
 * | heartbeat        | {}                                    | on connect and every location.sse-heartbeat-seconds |
 * | resync           | {}                                    | changes may have been missed: call GET /locations |
 */
@RestController
@ConditionalOnProperty(name = "location.stream.enabled", havingValue = "true", matchIfMissing = true)
class LocationStreamController {
    private final LocationStreamHub hub;

    LocationStreamController(LocationStreamHub hub) {
        this.hub = hub;
    }

    @GetMapping("/locations/stream")
    ResponseEntity<SseEmitter> stream() {
        SseEmitter emitter = new SseEmitter(0L);   // 0 = no timeout; heartbeats keep proxies open
        Optional<LocationStreamHub.Client> client = hub.connect(new EmitterSink(emitter));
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

    private record EmitterSink(SseEmitter emitter) implements LocationStreamHub.Sink {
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
