package com.cebp.location.stream;

/**
 * Transport that tells the stream hub which location rows changed. Only vehicle ids travel,
 * never data: the hub re-reads the current row when it pushes, so a late or out-of-order
 * signal can never show stale state. Implementations must not block in the listener callbacks.
 */
public interface LocationChangeNotifier {

    interface Listener {
        /** A change to this location row was committed (insert or update). */
        void vehicleChanged(String vehicleId);

        /** Signals may have been missed (the connection was (re)established): clients must re-fetch. */
        void resyncNeeded();
    }

    void start(Listener listener);

    void stop();
}
