package com.cebp.fleet.stream;

import com.cebp.fleet.config.FleetProperties;
import com.cebp.fleet.vehicle.dto.VehicleResponse;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Pushes live fleet changes to connected dashboards (GET /fleet/stream).
 *
 * The notifier thread only adds a vehicle id to a set. ONE dispatcher thread drains that set, re-reads the
 * current vehicle rows and queues messages per client. A small writer pool drains the bounded queues into the
 * HTTP connections, so request threads, Kafka consumer threads and the notifier never write to a client, and a
 * stuck browser cannot hold anything up: a client whose queue overflows is disconnected (EventSource reconnects).
 * Many signals for one vehicle inside one dispatch window become one vehicle.updated; fleet.status is sent at
 * most once per status interval, with a trailing push so the last change is never left unannounced.
 */
@Component
@ConditionalOnProperty(name = "fleet.stream.enabled", havingValue = "true", matchIfMissing = true)
public class FleetStreamHub implements FleetChangeNotifier.Listener {
    private static final Logger log = LoggerFactory.getLogger(FleetStreamHub.class);

    /** Where one client's messages are written (an SseEmitter in production, a recorder in tests). */
    public interface Sink {
        void send(long id, String event, String json) throws IOException;

        void close();
    }

    /** One connected client: a bounded queue plus a flag so at most one writer drains it at a time. */
    public static final class Client {
        private final Sink sink;
        private final ArrayBlockingQueue<Message> queue;
        private final AtomicBoolean draining = new AtomicBoolean();
        private volatile boolean closed;

        private Client(Sink sink, int capacity) {
            this.sink = sink;
            this.queue = new ArrayBlockingQueue<>(capacity);
        }
    }

    private record Message(long id, String event, String json) {}

    private final FleetChangeNotifier notifier;
    private final FleetSnapshots snapshots;
    private final ObjectMapper json;
    private final long heartbeatMs;
    private final FleetStreamProperties settings;
    private final LongSupplier nowMillis;
    private Executor writers;
    private final boolean ownsWriters;
    private ScheduledExecutorService dispatcher;

    private final Set<String> pending = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean resync = new AtomicBoolean();
    private final CopyOnWriteArrayList<Client> clients = new CopyOnWriteArrayList<>();
    private final AtomicLong ids = new AtomicLong();

    // Touched only by the dispatcher thread.
    private long lastHeartbeatAt;
    private boolean statusDue;
    private boolean statusEverSent;
    private long lastStatusAt;

    @Autowired
    public FleetStreamHub(FleetChangeNotifier notifier, FleetSnapshots snapshots, ObjectMapper json,
                          FleetProperties properties, FleetStreamProperties settings) {
        this(notifier, snapshots, json, properties.sseHeartbeatSeconds() * 1000L, settings,
                System::currentTimeMillis, null);
    }

    /** Package-private for tests: injectable time and writer executor (null = create a real pool). */
    FleetStreamHub(FleetChangeNotifier notifier, FleetSnapshots snapshots, ObjectMapper json,
                   long heartbeatMs, FleetStreamProperties settings, LongSupplier nowMillis, Executor writers) {
        this.notifier = notifier;
        this.snapshots = snapshots;
        this.json = json;
        this.heartbeatMs = heartbeatMs;
        this.settings = settings;
        this.nowMillis = nowMillis;
        this.writers = writers;
        this.ownsWriters = writers == null;
        this.lastHeartbeatAt = nowMillis.getAsLong();
    }

    @PostConstruct
    void start() {
        if (ownsWriters) {
            writers = Executors.newFixedThreadPool(settings.writerThreads(), runnable -> {
                Thread t = new Thread(runnable, "fleet-stream-writer");
                t.setDaemon(true);
                return t;
            });
        }
        dispatcher = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread t = new Thread(runnable, "fleet-stream-dispatcher");
            t.setDaemon(true);
            return t;
        });
        dispatcher.scheduleWithFixedDelay(this::dispatch, settings.dispatchIntervalMs(),
                settings.dispatchIntervalMs(), TimeUnit.MILLISECONDS);
        notifier.start(this);
    }

    @PreDestroy
    void stop() {
        notifier.stop();
        if (dispatcher != null) dispatcher.shutdownNow();
        if (ownsWriters && writers instanceof ExecutorService service) service.shutdownNow();
        for (Client client : clients) disconnect(client);
    }

    // ------------------------------------------------------------------ clients

    /** Registers a client and queues a first heartbeat so the browser's EventSource opens at once. */
    public Optional<Client> connect(Sink sink) {
        if (clients.size() >= settings.maxClients()) return Optional.empty();
        Client client = new Client(sink, settings.clientQueueCapacity());
        clients.add(client);
        offer(client, message("heartbeat", "{}"));
        return Optional.of(client);
    }

    public void disconnect(Client client) {
        if (clients.remove(client)) {
            client.closed = true;
            try {
                client.sink.close();
            } catch (RuntimeException ignored) {
                // already completed
            }
        }
    }

    public int clientCount() {
        return clients.size();
    }

    // ------------------------------------------------------------ signals in

    @Override
    public void vehicleChanged(String vehicleId) {
        if (vehicleId != null && !vehicleId.isBlank()) pending.add(vehicleId);
    }

    @Override
    public void resyncNeeded() {
        resync.set(true);
    }

    // ------------------------------------------------------------- dispatcher

    private void dispatch() {
        try {
            dispatchAt(nowMillis.getAsLong());
        } catch (RuntimeException e) {
            // Never let the scheduled task die: one bad tick must not end the stream for everyone.
            log.warn("Fleet stream dispatch failed, will retry on the next tick", e);
        }
    }

    /** One dispatcher tick at the given time. Package-private so tests can drive time themselves. */
    void dispatchAt(long now) {
        if (clients.isEmpty()) {
            // Nobody is listening: drop the signals. A client that connects later fetches state itself.
            pending.clear();
            resync.set(false);
            statusDue = false;
            return;
        }

        if (resync.getAndSet(false)) {
            broadcast("resync", "{}");
        }

        List<String> changed = drainPending();
        if (!changed.isEmpty()) {
            List<VehicleResponse> current;
            try {
                current = snapshots.vehicles(changed);
            } catch (RuntimeException e) {
                pending.addAll(changed);   // keep the signals, try again next tick
                throw e;
            }
            for (VehicleResponse vehicle : current) broadcast("vehicle.updated", write(vehicle));
            statusDue = true;
        }

        if (statusDue && (!statusEverSent || now - lastStatusAt >= settings.statusIntervalMs())) {
            Object status = snapshots.status();   // if this throws, statusDue stays true and the next tick retries
            broadcast("fleet.status", write(status));
            statusDue = false;
            statusEverSent = true;
            lastStatusAt = now;
        }

        if (now - lastHeartbeatAt >= heartbeatMs) {
            broadcast("heartbeat", "{}");
            lastHeartbeatAt = now;
        }
    }

    private List<String> drainPending() {
        List<String> drained = new ArrayList<>();
        for (Iterator<String> it = pending.iterator(); it.hasNext(); ) {
            drained.add(it.next());
            it.remove();
        }
        return drained;
    }

    // ------------------------------------------------------------- delivery

    private void broadcast(String event, String data) {
        Message message = message(event, data);
        for (Client client : clients) offer(client, message);
    }

    private Message message(String event, String data) {
        return new Message(ids.incrementAndGet(), event, data);
    }

    private void offer(Client client, Message message) {
        if (client.closed) return;
        if (!client.queue.offer(message)) {
            log.info("Disconnecting a stream client that is too slow (queue of {} is full)",
                    settings.clientQueueCapacity());
            disconnect(client);   // EventSource reconnects and resynchronises
            return;
        }
        scheduleDrain(client);
    }

    private void scheduleDrain(Client client) {
        if (!client.draining.compareAndSet(false, true)) return;
        try {
            writers.execute(() -> drain(client));
        } catch (RejectedExecutionException e) {
            client.draining.set(false);   // shutting down
        }
    }

    private void drain(Client client) {
        try {
            Message message;
            while (!client.closed && (message = client.queue.poll()) != null) {
                client.sink.send(message.id(), message.event(), message.json());
            }
        } catch (IOException | RuntimeException e) {
            disconnect(client);   // the client went away or a write timed out
            return;
        }
        client.draining.set(false);
        if (!client.closed && !client.queue.isEmpty()) scheduleDrain(client);
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not serialize stream payload", e);
        }
    }
}
