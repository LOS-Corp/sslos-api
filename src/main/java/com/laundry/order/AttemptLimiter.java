package com.laundry.order;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Đếm số lần sai theo một khóa (địa chỉ IP) trong cửa sổ thời gian trượt. Đủ {@code max} lần sai trong cửa sổ thì khóa đó bị
 * chặn tới khi lần sai cũ nhất ra khỏi cửa sổ. Giữ trong bộ nhớ: một máy chủ, mất khi khởi động lại là chấp nhận được.
 */
final class AttemptLimiter {

    private final Clock clock;
    private final int max;
    private final long windowMillis;
    private final ConcurrentHashMap<String, Deque<Long>> failures = new ConcurrentHashMap<>();

    AttemptLimiter(Clock clock, int max, long windowMillis) {
        this.clock = clock;
        this.max = max;
        this.windowMillis = windowMillis;
    }

    boolean blocked(String key) {
        Deque<Long> times = failures.get(keyOf(key));
        if (times == null) {
            return false;
        }
        synchronized (times) {
            prune(times, clock.millis());
            return times.size() >= max;
        }
    }

    void fail(String key) {
        long now = clock.millis();
        Deque<Long> times = failures.computeIfAbsent(keyOf(key), new Function<String, Deque<Long>>() {
            @Override
            public Deque<Long> apply(String k) {
                return new ArrayDeque<>();
            }
        });
        synchronized (times) {
            prune(times, now);
            times.addLast(now);
        }
        // Chặn bộ nhớ phình ra khi bị dò từ quá nhiều địa chỉ.
        if (failures.size() > 10_000) {
            failures.clear();
        }
    }

    private void prune(Deque<Long> times, long now) {
        while (!times.isEmpty() && now - times.peekFirst() >= windowMillis) {
            times.pollFirst();
        }
    }

    private static String keyOf(String key) {
        return key == null ? "?" : key;
    }
}
