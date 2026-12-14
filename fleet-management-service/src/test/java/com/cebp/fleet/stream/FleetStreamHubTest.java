package com.cebp.fleet.stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cebp.fleet.vehicle.VehicleStatus;
import com.cebp.fleet.vehicle.VehicleType;
import com.cebp.fleet.vehicle.dto.VehicleResponse;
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
class FleetStreamHubTest {
    private static final Instant T = Instant.parse("2026-11-10T09:00:00Z");

    static final class FakeNotifier implements FleetChangeNotifier {
        FleetChangeNotifier.Listener listener;

        @Override
        public void start(Listener listener) {
            this.listener = listener;
        }

        @Override
        public void stop() {
        }
    }

    static final class FakeSnapshots implements FleetSnapshots {
        final Map<String, VehicleResponse> database = new HashMap<>();
        final AtomicInteger reads = new AtomicInteger();
        final AtomicInteger statusReads = new AtomicInteger();
        volatile boolean failNextRead;
        volatile boolean failNextStatus;

        @Override
        public List<VehicleResponse> vehicles(Collection<String> ids) {
            reads.incrementAndGet();
            if (failNextRead) {
                failNextRead = false;
                throw new IllegalStateException("database down");
            }
            return ids.stream().map(database::get).filter(v -> v != null).toList();
        }

        @Override
        public Object status() {
            statusReads.incrementAndGet();
            if (failNextStatus) {
                failNextStatus = false;
                throw new IllegalStateException("database down");
            }
            return Map.of("totalVehicles", database.size());
        }
    }

    private final AtomicLong clock = new AtomicLong();
    private FakeNotifier notifier;
    private FakeSnapshots snapshots;
    private FleetStreamHub hub;
    private RecordingSink sink;

    @BeforeEach
    void setUp() {
        notifier = new FakeNotifier();
        snapshots = new FakeSnapshots();
        hub = hub(256, 10, Runnable::run);
        sink = new RecordingSink();
    }

    private FleetStreamHub hub(int queueCapacity, int maxClients, Executor writers) {
        FleetStreamHub created = new FleetStreamHub(notifier, snapshots, new ObjectMapper().findAndRegisterModules(),
                15_000, new FleetStreamProperties(true, 100, 1_000, queueCapacity, maxClients, 1), clock::get, writers);
        notifier.start(created);
        return created;
    }

    private static VehicleResponse vehicle(String id, double latitude) {
        return new VehicleResponse(id, "EB-" + id, VehicleType.E_BIKE, VehicleStatus.AVAILABLE, 80, latitude, 21.2,
                null, true, T, T, T, T, T);
    }

    @Test
    void aNewClientGetsAHeartbeatImmediately() {
        hub.connect(sink);

        assertThat(sink.named("heartbeat")).hasSize(1);
    }

    @Test
    void aChangedVehicleIsPushedAsVehicleUpdatedFollowedByFleetStatus() {
        hub.connect(sink);
        snapshots.database.put("veh_1", vehicle("veh_1", 45.1));
        notifier.listener.vehicleChanged("veh_1");

        hub.dispatchAt(0);

        assertThat(sink.named("vehicle.updated")).hasSize(1);
        assertThat(sink.named("vehicle.updated").get(0).json()).contains("\"id\":\"veh_1\"");
        assertThat(sink.named("fleet.status")).hasSize(1);
        assertThat(sink.named("fleet.status").get(0).json()).contains("\"totalVehicles\":1");
    }

    @Test
    void manySignalsForOneVehicleBecomeOnePushWithTheLatestState() {
        hub.connect(sink);
        snapshots.database.put("veh_1", vehicle("veh_1", 45.1));
        notifier.listener.vehicleChanged("veh_1");
        notifier.listener.vehicleChanged("veh_1");
        notifier.listener.vehicleChanged("veh_1");
        snapshots.database.put("veh_1", vehicle("veh_1", 45.9));   // changed after the signals, before the push

        hub.dispatchAt(0);

        assertThat(sink.named("vehicle.updated")).hasSize(1);
        assertThat(sink.named("vehicle.updated").get(0).json()).contains("\"latitude\":45.9");
        assertThat(snapshots.reads).hasValue(1);
    }

    @Test
    void aSignalForAVehicleThatNoLongerExistsPushesNoVehicle() {
        hub.connect(sink);
        notifier.listener.vehicleChanged("veh_gone");

        hub.dispatchAt(0);

        assertThat(sink.named("vehicle.updated")).isEmpty();
    }

    @Test
    void fleetStatusIsSentAtMostOncePerSecondWithATrailingPush() {
        hub.connect(sink);
        snapshots.database.put("veh_1", vehicle("veh_1", 45.1));
        snapshots.database.put("veh_2", vehicle("veh_2", 45.2));

        notifier.listener.vehicleChanged("veh_1");
        hub.dispatchAt(0);
        assertThat(sink.named("fleet.status")).hasSize(1);

        notifier.listener.vehicleChanged("veh_2");
        hub.dispatchAt(100);          // vehicle is pushed at once, status is held back
        hub.dispatchAt(500);
        assertThat(sink.named("vehicle.updated")).hasSize(2);
        assertThat(sink.named("fleet.status")).hasSize(1);
        assertThat(snapshots.statusReads).hasValue(1);

        hub.dispatchAt(1_000);        // the second is over: the trailing status goes out
        assertThat(sink.named("fleet.status")).hasSize(2);
        hub.dispatchAt(1_100);        // and nothing more without a new change
        assertThat(sink.named("fleet.status")).hasSize(2);
        assertThat(snapshots.statusReads).hasValue(2);
    }

    @Test
    void noChangeMeansNoFleetStatus() {
        hub.connect(sink);

        hub.dispatchAt(0);
        hub.dispatchAt(2_000);

        assertThat(sink.named("fleet.status")).isEmpty();
        assertThat(snapshots.statusReads).hasValue(0);
    }

    @Test
    void signalsWithNoClientsAreDroppedAndNothingIsRead() {
        snapshots.database.put("veh_1", vehicle("veh_1", 45.1));
        notifier.listener.vehicleChanged("veh_1");

        hub.dispatchAt(0);
        assertThat(snapshots.reads).hasValue(0);
        assertThat(snapshots.statusReads).hasValue(0);

        hub.connect(sink);
        hub.dispatchAt(100);
        assertThat(sink.named("vehicle.updated")).isEmpty();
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
        snapshots.database.put("veh_1", vehicle("veh_1", 45.1));
        snapshots.failNextRead = true;
        notifier.listener.vehicleChanged("veh_1");

        assertThatThrownBy(() -> hub.dispatchAt(0)).isInstanceOf(IllegalStateException.class);
        hub.dispatchAt(100);

        assertThat(sink.named("vehicle.updated")).hasSize(1);
    }

    @Test
    void aFailedStatusReadIsRetriedOnTheNextTick() {
        hub.connect(sink);
        snapshots.database.put("veh_1", vehicle("veh_1", 45.1));
        snapshots.failNextStatus = true;
        notifier.listener.vehicleChanged("veh_1");

        assertThatThrownBy(() -> hub.dispatchAt(0)).isInstanceOf(IllegalStateException.class);
        hub.dispatchAt(100);

        assertThat(sink.named("vehicle.updated")).hasSize(1);   // not pushed twice: the signal was consumed
        assertThat(sink.named("fleet.status")).hasSize(1);
    }

    @Test
    void aBrokenClientIsDroppedAndOthersKeepReceiving() {
        RecordingSink broken = new RecordingSink();
        hub.connect(broken);
        hub.connect(sink);
        broken.failOnSend = true;
        snapshots.database.put("veh_1", vehicle("veh_1", 45.1));
        notifier.listener.vehicleChanged("veh_1");

        hub.dispatchAt(0);

        assertThat(broken.closed()).isTrue();
        assertThat(hub.clientCount()).isEqualTo(1);
        assertThat(sink.has("vehicle.updated", "veh_1")).isTrue();
    }

    @Test
    void aClientThatFallsTooFarBehindIsDisconnected() {
        hub = hub(2, 10, task -> { });   // writers never run, so the queue only fills up
        hub.connect(sink);               // heartbeat = 1 queued
        snapshots.database.put("veh_1", vehicle("veh_1", 45.1));
        snapshots.database.put("veh_2", vehicle("veh_2", 45.2));
        notifier.listener.vehicleChanged("veh_1");
        notifier.listener.vehicleChanged("veh_2");

        hub.dispatchAt(0);               // 2nd message fits, the 3rd overflows

        assertThat(sink.closed()).isTrue();
        assertThat(hub.clientCount()).isZero();
    }

    @Test
    void aSlowClientDoesNotStopOthers() {
        RecordingSink slow = new RecordingSink();
        hub = hub(2, 10, task -> { });
        hub.connect(slow);
        snapshots.database.put("veh_1", vehicle("veh_1", 45.1));
        snapshots.database.put("veh_2", vehicle("veh_2", 45.2));
        notifier.listener.vehicleChanged("veh_1");
        notifier.listener.vehicleChanged("veh_2");

        hub.dispatchAt(0);
        assertThat(slow.closed()).isTrue();

        FleetStreamHub inline = hub(256, 10, Runnable::run);
        RecordingSink fast = new RecordingSink();
        inline.connect(fast);
        notifier.listener.vehicleChanged("veh_1");
        inline.dispatchAt(2_000);
        assertThat(fast.has("vehicle.updated", "veh_1")).isTrue();
    }

    @Test
    void connectionsAreRefusedBeyondTheLimit() {
        hub = hub(256, 1, Runnable::run);

        assertThat(hub.connect(sink)).isPresent();
        assertThat(hub.connect(new RecordingSink())).isEmpty();
    }

    @Test
    void messageIdsIncrease() {
        hub.connect(sink);
        snapshots.database.put("veh_1", vehicle("veh_1", 45.1));
        notifier.listener.vehicleChanged("veh_1");
        hub.dispatchAt(0);

        List<Long> ids = List.of(sink.named("heartbeat").get(0).id(), sink.named("vehicle.updated").get(0).id(),
                sink.named("fleet.status").get(0).id());
        assertThat(ids).isSorted().doesNotHaveDuplicates();
    }
}
