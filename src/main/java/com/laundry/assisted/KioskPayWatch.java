package com.laundry.assisted;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

/**
 * Kiosk nào còn đang ở màn trả tiền của đơn: kiosk hỏi lại đơn vài giây một lần khi chờ tiền. Tiền về mà không còn kiosk nào
 * chờ thì khách không đứng trước tủ, ngăn không tự mở (HT4-21). Giữ trong bộ nhớ: máy chủ khởi động lại giữa chừng thì khách
 * chỉ phải quét vé lại.
 */
@Component
@RequiredArgsConstructor
public class KioskPayWatch {

    /** Kiosk hỏi lại mỗi vài giây; quá khoảng này không hỏi thì coi như khách đã rời màn. */
    static final Duration ALIVE = Duration.ofSeconds(30);

    private final Clock clock;
    private final Map<UUID, Instant> seen = new ConcurrentHashMap<>();

    /** Kiosk vừa hiện màn trả tiền của đơn, hoặc vừa hỏi lại đơn. */
    public void waiting(UUID orderId) {
        Instant now = clock.instant();
        seen.values().removeIf(at -> at.plus(ALIVE).isBefore(now));
        seen.put(orderId, now);
    }

    /** Khách bấm "Để sau" hoặc kiosk hết giờ chờ. */
    public void left(UUID orderId) {
        seen.remove(orderId);
    }

    public boolean isWaiting(UUID orderId) {
        Instant at = seen.get(orderId);
        return at != null && !at.plus(ALIVE).isBefore(clock.instant());
    }
}
