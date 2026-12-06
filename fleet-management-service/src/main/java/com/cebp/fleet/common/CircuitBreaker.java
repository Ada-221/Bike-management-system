package com.cebp.fleet.common;

import java.util.function.LongSupplier;

/**
 * A deliberately small circuit breaker for calls to another service. After {@code failureThreshold} consecutive
 * failures it opens and rejects calls for {@code openMillis}; then it lets ONE trial call through (half-open).
 * A success closes it, a failure opens it again.
 */
public final class CircuitBreaker {
    private final int failureThreshold;
    private final long openMillis;
    private final LongSupplier millis;
    private int consecutiveFailures;
    private long openUntil;           // 0 = closed
    private boolean trialInFlight;

    public CircuitBreaker(int failureThreshold, long openMillis, LongSupplier millis) {
        this.failureThreshold = Math.max(1, failureThreshold);
        this.openMillis = Math.max(1, openMillis);
        this.millis = millis;
    }

    /** @return true when the caller may attempt the remote call; every true must be followed by success or failure. */
    public synchronized boolean allowRequest() {
        if (openUntil == 0) return true;
        if (millis.getAsLong() < openUntil) return false;
        if (trialInFlight) return false;
        trialInFlight = true;
        return true;
    }

    public synchronized void onSuccess() {
        consecutiveFailures = 0;
        openUntil = 0;
        trialInFlight = false;
    }

    public synchronized void onFailure() {
        trialInFlight = false;
        consecutiveFailures++;
        if (consecutiveFailures >= failureThreshold || openUntil != 0) {
            openUntil = millis.getAsLong() + openMillis;
        }
    }

    public synchronized boolean isOpen() {
        return openUntil != 0;
    }
}
