package com.laundry.assisted;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Chặn đoán mã nhập tay ở kiosk (mã mở tủ 6 số, hoặc mã đơn + 4 số cuối điện thoại): đếm số lần tra sai theo từng kiosk
 * trong bộ nhớ. Sai {@link #MAX_FAILURES} lần trong {@link #WINDOW} thì kiosk đó bị khóa nhập mã {@link #LOCKOUT}; quét QR
 * không bị chặn vì mã QR không đoán được. Tra đúng thì xóa đếm. Khởi động lại ứng dụng thì mất đếm: chấp nhận được, vì kẻ
 * đoán mã vẫn chỉ thử được vài lần mỗi lần khởi động.
 */
@Component
public class LockerCodeThrottle {

    /** Số lần tra sai trong {@link #WINDOW} thì khóa. */
    public static final int MAX_FAILURES = 5;
    /** Khoảng thời gian đếm lần sai. */
    public static final Duration WINDOW = Duration.ofMinutes(10);
    /** Thời gian khóa nhập mã sau lần sai thứ {@link #MAX_FAILURES}. */
    public static final Duration LOCKOUT = Duration.ofMinutes(10);

    private final Clock clock;
    private final ConcurrentHashMap<UUID, State> states = new ConcurrentHashMap<>();

    public LockerCodeThrottle(Clock clock) {
        this.clock = clock;
    }

    /** Các lần sai gần đây và mốc hết khóa của một kiosk. */
    private static final class State {
        private final Deque<Instant> failures = new ArrayDeque<>();
        private Instant lockedUntil;
        /** Mã đơn + 4 số cuối vừa sai ở màn tủ; xem {@link #failedAtLocker}. */
        private String lockerGuess;
    }

    /** Ném {@link ErrorCode#TOO_MANY_REQUESTS} khi kiosk đang bị khóa nhập mã. */
    public void check(UUID kioskId) {
        if (kioskId == null) return;
        State s = states.get(kioskId);
        if (s == null) return;
        Instant now = clock.instant();
        Instant until;
        synchronized (s) {
            until = s.lockedUntil;
        }
        if (until != null && now.isBefore(until)) {
            long minutes = Math.max(1, (Duration.between(now, until).toSeconds() + 59) / 60);
            throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS,
                    "Nhập sai nhiều lần, chờ " + minutes + " phút rồi thử lại hoặc quét QR");
        }
    }

    /** Ghi một lần tra sai; đủ {@link #MAX_FAILURES} lần trong {@link #WINDOW} thì khóa kiosk {@link #LOCKOUT}. */
    public void failed(UUID kioskId) {
        if (kioskId == null) return;
        Instant now = clock.instant();
        State s = states.computeIfAbsent(kioskId, k -> new State());
        synchronized (s) {
            while (!s.failures.isEmpty() && !s.failures.peekFirst().isAfter(now.minus(WINDOW))) {
                s.failures.pollFirst();
            }
            s.failures.addLast(now);
            if (s.failures.size() >= MAX_FAILURES) {
                s.lockedUntil = now.plus(LOCKOUT);
                s.failures.clear();
            }
        }
    }

    /** Khóa so sánh của một lần nhập mã đơn + 4 số cuối. */
    public static String guess(String orderCode, String phoneLast4) {
        return orderCode.trim().toUpperCase() + ":" + phoneLast4;
    }

    /**
     * Sai mã đơn + 4 số cuối ở màn tủ (/locker/scan). Kiosk tra tiếp cùng mã đó ở /lookup (khách tới lấy đồ để quên), nên nhớ
     * lại để {@link #failedAtCheckIn} không tính một lần gõ thành hai lần sai.
     */
    public void failedAtLocker(UUID kioskId, String guess) {
        failed(kioskId);
        State s = kioskId == null ? null : states.get(kioskId);
        if (s == null) return;
        synchronized (s) {
            s.lockerGuess = guess;
        }
    }

    /** Sai mã đơn + 4 số cuối ở luồng tự phục vụ; đúng mã vừa bị tính ở màn tủ thì bỏ qua một lần. */
    public void failedAtCheckIn(UUID kioskId, String guess) {
        State s = kioskId == null ? null : states.get(kioskId);
        if (s != null) {
            synchronized (s) {
                boolean counted = guess.equals(s.lockerGuess);
                s.lockerGuess = null;
                if (counted) return;
            }
        }
        failed(kioskId);
    }

    /** Tra đúng: xóa đếm của kiosk. */
    public void succeeded(UUID kioskId) {
        if (kioskId != null) states.remove(kioskId);
    }
}
