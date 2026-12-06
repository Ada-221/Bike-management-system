package com.cebp.fleet.stream;

/**
 * Transport that tells the stream hub which vehicle rows changed. Only vehicle ids travel,
 * never data: the hub re-reads the current row when it pushes, so a late or out-of-order
 * signal can never show stale state. Implementations must not block in the listener callbacks.
 * Swappable (Postgres LISTEN/NOTIFY today; a broker or an outbox tailer later).
 */
public interface FleetChangeNotifier {

    interface Listener {
        /** A change to this vehicle row was committed (insert or update). */
        void vehicleChanged(String vehicleId);

        /** Signals may have been missed (the connection was (re)established): clients must re-fetch. */
        void resyncNeeded();
    }

    void start(Listener listener);

    void stop();
}
