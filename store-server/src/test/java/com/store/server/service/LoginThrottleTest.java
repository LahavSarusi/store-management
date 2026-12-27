package com.store.server.service;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class LoginThrottleTest {

    /** A clock the test moves by hand. */
    static final class ManualClock extends Clock {
        private volatile Instant now = Instant.parse("2026-01-01T08:00:00Z");

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
    }

    private final ManualClock clock = new ManualClock();
    private final LoginThrottle throttle =
            new LoginThrottle(3, Duration.ofMinutes(15), Duration.ofMinutes(5), clock);

    @Test
    void locksAfterTheLastAllowedFailureAndOpensAgainLater() {
        fail("dana", 3);
        assertEquals(Duration.ofMinutes(5), throttle.beginAttempt("dana"));

        clock.advance(Duration.ofMinutes(4));
        assertEquals(Duration.ofMinutes(1), throttle.beginAttempt("dana"), "trying again does not extend the lock");

        clock.advance(Duration.ofMinutes(1));
        fail("dana", 3);   // a full set of attempts again
        assertFalse(throttle.beginAttempt("dana").isZero());
    }

    @Test
    void keysAreCountedSeparately() {
        fail("dana", 3);
        assertTrue(throttle.beginAttempt("noa").isZero());
    }

    @Test
    void oldFailuresAreForgotten() {
        fail("dana", 2);
        clock.advance(Duration.ofMinutes(15));
        fail("dana", 3);
    }

    @Test
    void successOnTheLastAttemptLiftsTheLock() {
        fail("dana", 3);
        throttle.reset("dana");
        fail("dana", 3);
    }

    @Test
    void undoingAnAttemptKeepsTheEarlierFailures() {
        fail("10.0.0.1", 3);
        throttle.undoAttempt("10.0.0.1");
        fail("10.0.0.1", 1);
        assertFalse(throttle.beginAttempt("10.0.0.1").isZero());
    }

    @Test
    void simultaneousAttemptsCannotSlipPastTheLimit() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(16);
        AtomicInteger allowed = new AtomicInteger();
        for (int i = 0; i < 200; i++) {
            pool.execute(() -> {
                if (throttle.beginAttempt("dana").isZero()) {
                    allowed.incrementAndGet();
                }
            });
        }
        pool.shutdown();
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        assertEquals(3, allowed.get());
    }

    private void fail(String key, int times) {
        for (int i = 0; i < times; i++) {
            assertTrue(throttle.beginAttempt(key).isZero(), "attempt " + (i + 1) + " should be allowed");
        }
    }
}
