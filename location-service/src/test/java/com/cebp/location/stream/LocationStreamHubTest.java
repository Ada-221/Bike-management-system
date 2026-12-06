package com.cebp.location.stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cebp.location.location.VehicleLocation;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Deterministic unit tests (no Docker, no sleeping): the test drives the dispatcher and the clock. */
class LocationStreamHubTest {

    static final class FakeNotifier implements LocationChangeNotifier {
        LocationChangeNotifier.Listener listener;

        @Override
        public void start(Listener listener) {
            this.listener = listener;
        }

        @Override
        public void stop() {
        }
    }

    static final class FakeSnapshots implements LocationSnapshots {
        final Map<String, VehicleLocation> database = new HashMap<>();
        final AtomicInteger reads = new AtomicInteger();
        volatile boolean failNextRead;

        @Override
        public List<VehicleLocation> locations(Collection<String> ids) {
            reads.incrementAndGet();
            if (failNextRead) {
                failNextRead = false;
                throw new IllegalStateException("database down");
            }
            return ids.stream().map(database::get).filter(v -> v != null).toList();
        }
    }

    private final AtomicLong clock = new AtomicLong();
    private FakeNotifier notifier;
    private FakeSnapshots snapshots;
    private LocationStreamHub hub;
    private RecordingSink sink;

    @BeforeEach
    void setUp() {
        notifier = new FakeNotifier();
        snapshots = new FakeSnapshots();
        hub = hub(256, 10, Runnable::run);
        sink = new RecordingSink();
    }

    private LocationStreamHub hub(int queueCapacity, int maxClients, Executor writers) {
        LocationStreamHub created = new LocationStreamHub(notifier, snapshots, new ObjectMapper().findAndRegisterModules(),
                15_000, new LocationStreamProperties(true, 100, queueCapacity, maxClients, 1), clock::get, writers);
        notifier.start(created);
        return created;
    }

    private static VehicleLocation at(String id, double latitude) {
        return new VehicleLocation(id, latitude, 21.2, Instant.parse("2026-11-10T09:00:00Z"), "TELEMETRY",
                Instant.parse("2026-11-10T09:00:01Z"));
    }

    @Test
    void aNewClientGetsAHeartbeatImmediately() {
        hub.connect(sink);

        assertThat(sink.named("heartbeat")).hasSize(1);
    }

    @Test
    void manySignalsForOneVehicleBecomeOnePushWithTheLatestPosition() {
        hub.connect(sink);
        snapshots.database.put("veh_1", at("veh_1", 45.1));
        notifier.listener.vehicleChanged("veh_1");
        notifier.listener.vehicleChanged("veh_1");
        notifier.listener.vehicleChanged("veh_1");
        snapshots.database.put("veh_1", at("veh_1", 45.9));   // changed after the signals, before the push

        hub.dispatchAt(0);

        assertThat(sink.named("location.updated")).hasSize(1);
        assertThat(sink.named("location.updated").get(0).json()).contains("\"latitude\":45.9");
        assertThat(snapshots.reads).hasValue(1);
    }

    @Test
    void signalsWithNoClientsAreDroppedAndNothingIsRead() {
        snapshots.database.put("veh_1", at("veh_1", 45.1));
        notifier.listener.vehicleChanged("veh_1");

        hub.dispatchAt(0);
        assertThat(snapshots.reads).hasValue(0);

        hub.connect(sink);
        hub.dispatchAt(100);
        assertThat(sink.named("location.updated")).isEmpty();
    }

    @Test
    void resyncIsBroadcastOnceWhenTheNotifierReconnects() {
        hub.connect(sink);

        notifier.listener.resyncNeeded();
        hub.dispatchAt(0);
        hub.dispatchAt(100);

        assertThat(sink.named("resync")).hasSize(1);
    }

    @Test
    void heartbeatsFollowTheConfiguredInterval() {
        hub.connect(sink);

        hub.dispatchAt(14_999);
        assertThat(sink.named("heartbeat")).hasSize(1);
        hub.dispatchAt(15_000);
        assertThat(sink.named("heartbeat")).hasSize(2);
    }

    @Test
    void aFailedReadKeepsTheSignalsForTheNextTick() {
        hub.connect(sink);
        snapshots.database.put("veh_1", at("veh_1", 45.1));
        snapshots.failNextRead = true;
        notifier.listener.vehicleChanged("veh_1");

        assertThatThrownBy(() -> hub.dispatchAt(0)).isInstanceOf(IllegalStateException.class);
        hub.dispatchAt(100);

        assertThat(sink.named("location.updated")).hasSize(1);
    }

    @Test
    void aBrokenClientIsDroppedAndOthersKeepReceiving() {
        RecordingSink broken = new RecordingSink();
        hub.connect(broken);
        hub.connect(sink);
        broken.failOnSend = true;
        snapshots.database.put("veh_1", at("veh_1", 45.1));
        notifier.listener.vehicleChanged("veh_1");

        hub.dispatchAt(0);

        assertThat(broken.closed()).isTrue();
        assertThat(hub.clientCount()).isEqualTo(1);
        assertThat(sink.has("location.updated", "veh_1")).isTrue();
    }

    @Test
    void aClientThatFallsTooFarBehindIsDisconnected() {
        hub = hub(2, 10, task -> { });   // writers never run, so the queue only fills up
        hub.connect(sink);               // heartbeat = 1 queued
        snapshots.database.put("veh_1", at("veh_1", 45.1));
        snapshots.database.put("veh_2", at("veh_2", 45.2));
        notifier.listener.vehicleChanged("veh_1");
        notifier.listener.vehicleChanged("veh_2");

        hub.dispatchAt(0);               // 2nd message fits, the 3rd overflows

        assertThat(sink.closed()).isTrue();
        assertThat(hub.clientCount()).isZero();
    }

    @Test
    void connectionsAreRefusedBeyondTheLimit() {
        hub = hub(256, 1, Runnable::run);

        assertThat(hub.connect(sink)).isPresent();
        assertThat(hub.connect(new RecordingSink())).isEmpty();
    }
}
