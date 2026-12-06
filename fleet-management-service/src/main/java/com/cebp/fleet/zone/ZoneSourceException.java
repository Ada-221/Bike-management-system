package com.cebp.fleet.zone;

/** The zone source (location service) is unreachable, too slow, disabled or returned something unusable. */
public class ZoneSourceException extends RuntimeException {

    public ZoneSourceException(String message) {
        super(message);
    }

    public ZoneSourceException(String message, Throwable cause) {
        super(message, cause);
    }
}
