package com.store.server.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/**
 * Counts failed logins per key (a username or an address) and locks the key for a while after too many.
 * An attempt is counted before the password is checked and taken back when it succeeds, so many simultaneous
 * attempts cannot slip past the limit.
 */
final class LoginThrottle {

    /** Above this many keys, entries that no longer matter are cleaned up. */
    private static final int CLEANUP_SIZE = 1_000;

    private static final class Attempts {
        final Instant since;
        int count;
        /** Null while the key is not locked. */
        Instant lockedUntil;

        Attempts(Instant since) {
            this.since = since;
        }
    }

    private final int maxFailures;
    private final Duration window;
    private final Duration lockTime;
    private final Clock clock;
    private final Map<String, Attempts> byKey = new HashMap<>();

    LoginThrottle(int maxFailures, Duration window, Duration lockTime, Clock clock) {
        this.maxFailures = maxFailures;
        this.window = window;
        this.lockTime = lockTime;
        this.clock = clock;
    }

    /** Counts an attempt. @return zero when it may go ahead, otherwise how long the key stays locked */
    synchronized Duration beginAttempt(String key) {
        Instant now = clock.instant();
        if (byKey.size() > CLEANUP_SIZE) {
            byKey.values().removeIf(a -> isOver(a, now));
        }
        Attempts a = byKey.get(key);
        if (a == null || isOver(a, now)) {
            a = new Attempts(now);
            byKey.put(key, a);
        }
        if (a.lockedUntil != null) {
            return Duration.between(now, a.lockedUntil);
        }
        a.count++;
        if (a.count >= maxFailures) {
            a.lockedUntil = now.plus(lockTime);   // this attempt may still succeed, which lifts the lock
        }
        return Duration.ZERO;
    }

    /** Forgets every failure of the key. */
    synchronized void reset(String key) {
        byKey.remove(key);
    }

    /** Takes back one attempt that turned out not to be a failure; earlier failures still count. */
    synchronized void undoAttempt(String key) {
        Attempts a = byKey.get(key);
        if (a != null && a.count > 0) {
            a.count--;
            if (a.count < maxFailures) {
                a.lockedUntil = null;
            }
        }
    }

    private boolean isOver(Attempts a, Instant now) {
        Instant end = a.lockedUntil != null ? a.lockedUntil : a.since.plus(window);
        return !now.isBefore(end);
    }
}
