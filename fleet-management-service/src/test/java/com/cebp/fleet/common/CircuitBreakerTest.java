package com.cebp.fleet.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class CircuitBreakerTest {
    private final AtomicLong now = new AtomicLong(1_000);

    @Test
    void staysClosedBelowTheFailureThresholdAndSuccessResetsTheCount() {
        CircuitBreaker breaker = new CircuitBreaker(3, 10_000, now::get);
        for (int i = 0; i < 2; i++) {
            assertThat(breaker.allowRequest()).isTrue();
            breaker.onFailure();
        }
        assertThat(breaker.isOpen()).isFalse();
        assertThat(breaker.allowRequest()).isTrue();
        breaker.onSuccess();
        for (int i = 0; i < 2; i++) {
            assertThat(breaker.allowRequest()).isTrue();
            breaker.onFailure();
        }
        assertThat(breaker.isOpen()).isFalse();
    }

    @Test
    void opensAfterConsecutiveFailuresAndRejectsUntilTheOpenTimeHasPassed() {
        CircuitBreaker breaker = new CircuitBreaker(2, 10_000, now::get);
        breaker.allowRequest();
        breaker.onFailure();
        breaker.allowRequest();
        breaker.onFailure();

        assertThat(breaker.isOpen()).isTrue();
        assertThat(breaker.allowRequest()).isFalse();
        now.addAndGet(9_999);
        assertThat(breaker.allowRequest()).isFalse();
    }

    @Test
    void halfOpenLetsExactlyOneTrialThroughAndItsOutcomeDecides() {
        CircuitBreaker breaker = new CircuitBreaker(1, 10_000, now::get);
        breaker.allowRequest();
        breaker.onFailure();
        now.addAndGet(10_000);

        assertThat(breaker.allowRequest()).isTrue();    // the trial
        assertThat(breaker.allowRequest()).isFalse();   // everyone else keeps waiting
        breaker.onFailure();                            // trial failed: open again for a full period
        assertThat(breaker.allowRequest()).isFalse();
        now.addAndGet(10_000);

        assertThat(breaker.allowRequest()).isTrue();
        breaker.onSuccess();                            // trial succeeded: closed
        assertThat(breaker.isOpen()).isFalse();
        assertThat(breaker.allowRequest()).isTrue();
        assertThat(breaker.allowRequest()).isTrue();
    }
}
