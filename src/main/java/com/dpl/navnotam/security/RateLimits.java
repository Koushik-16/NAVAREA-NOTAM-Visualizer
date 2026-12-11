package com.dpl.navnotam.security;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Sliding-window counters held in memory: failed sign-ins per network address, and costly requests per
 * user. The table is pruned as it is used and has a hard size, so a flood of addresses cannot fill memory.
 */
@Component
public class RateLimits {

    private static final int MAX_KEYS = 50_000;
    private static final Duration LONGEST_WINDOW = Duration.ofHours(1);

    private final Map<String, Deque<Long>> windows = new ConcurrentHashMap<>();
    private final AtomicInteger calls = new AtomicInteger();

    /** How many events this key has had within the window. */
    public int count(String key, Duration window) {
        Deque<Long> events = windows.get(key);
        if (events == null) {
            return 0;
        }
        synchronized (events) {
            drop(events, System.currentTimeMillis() - window.toMillis());
            return events.size();
        }
    }

    public void add(String key) {
        prune();
        Deque<Long> events = windows.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (events) {
            events.addLast(System.currentTimeMillis());
            // A key never needs more history than its largest limit.
            while (events.size() > 1000) {
                events.removeFirst();
            }
        }
    }

    /** Counts the event and says whether it is still within the limit. */
    public boolean tryAcquire(String key, int max, Duration window) {
        if (count(key, window) >= max) {
            return false;
        }
        add(key);
        return true;
    }

    private void prune() {
        if (calls.incrementAndGet() % 1000 != 0 && windows.size() < MAX_KEYS) {
            return;
        }
        long cutoff = System.currentTimeMillis() - LONGEST_WINDOW.toMillis();
        windows.entrySet().removeIf(entry -> {
            synchronized (entry.getValue()) {
                drop(entry.getValue(), cutoff);
                return entry.getValue().isEmpty();
            }
        });
        if (windows.size() >= MAX_KEYS) {
            // Still full after pruning means a flood. Starting over is safer than refusing everyone.
            windows.clear();
        }
    }

    private static void drop(Deque<Long> events, long cutoff) {
        while (!events.isEmpty() && events.peekFirst() < cutoff) {
            events.removeFirst();
        }
    }
}
