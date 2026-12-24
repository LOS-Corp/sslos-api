package com.laundry.order;

import java.time.Duration;
import java.time.Instant;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;

/**
 * Khoảng giữ máy của một lượt (§6.2), hàm thuần:
 * <pre>
 * chặng đầu: T ─[ân hạn]─[bấm START]─[chạy]─[lấy đồ]─[dọn]─> lượt sau được bắt đầu
 * chặng sấy của Giặt + sấy: bắt đầu lúc máy giặt xong muộn nhất ─[chuyển đồ]─[chạy]─[lấy đồ]─[dọn]─>
 * </pre>
 * Khoảng giữ máy đã tính sẵn trường hợp khách đến muộn nhất; máy chạy thật thì thu lại (kiosk bán phần trống).
 */
public final class Timeline {

    private Timeline() {
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Window {
        private final Instant start;
        private final Instant end;
        private final Instant unloadEnd;

        public Window(Instant start, Instant end, Instant unloadEnd) {
            this.start = start;
            this.end = end;
            this.unloadEnd = unloadEnd;
        }
    }

    /** Chặng đầu bắt đầu lúc T. unloadEnd = lúc hết phần lấy đồ (phải trước giờ đóng cửa, §6.3). */
    public static Window firstLeg(Instant t, int cycleMinutes, OrderPolicy p) {
        Instant runEnd = t.plus(minutes(p.getGraceMinutes() + p.getStartWindowMinutes() + cycleMinutes));
        Instant unloadEnd = runEnd.plus(minutes(p.getUnloadMinutes()));
        return new Window(t, unloadEnd.plus(minutes(p.getCleanupMinutes())), unloadEnd);
    }

    /** Chặng sấy của combo: từ lúc máy giặt xong muộn nhất. */
    public static Window dryerAfterWash(Instant t, int washMinutes, int dryMinutes, OrderPolicy p) {
        Instant washEnd = t.plus(minutes(p.getGraceMinutes() + p.getStartWindowMinutes() + washMinutes));
        Instant runEnd = washEnd.plus(minutes(p.getTransferMinutes() + dryMinutes));
        Instant unloadEnd = runEnd.plus(minutes(p.getUnloadMinutes()));
        return new Window(washEnd, unloadEnd.plus(minutes(p.getCleanupMinutes())), unloadEnd);
    }

    /** Máy đã chạy lúc {@code startedAt}: khoảng giữ thu về đúng thời gian chạy thật + lấy đồ + dọn. */
    public static Instant endAfterStart(Instant startedAt, int cycleMinutes, int extraMinutes, OrderPolicy p) {
        return startedAt.plus(minutes(cycleMinutes + extraMinutes + p.getUnloadMinutes() + p.getCleanupMinutes()));
    }

    /** Máy đã xong lúc {@code finishedAt}. */
    public static Instant endAfterFinish(Instant finishedAt, OrderPolicy p) {
        return finishedAt.plus(minutes(p.getUnloadMinutes() + p.getCleanupMinutes()));
    }

    /**
     * Hạn lấy đồ của máy đã xong. Máy giặt của giặt + sấy chờ chuyển đồ: tới hạn chuyển đồ {@code transferBy} nếu muộn hơn,
     * trong phần máy còn được giữ ({@code heldUntil}, không lấn khách đặt sau) (HT5-21).
     */
    public static Instant unloadEnd(Instant finishedAt, int unloadMinutes, Instant transferBy, Instant heldUntil) {
        Instant own = finishedAt.plus(minutes(unloadMinutes));
        if (transferBy == null || heldUntil == null) return own;
        Instant end = transferBy.isBefore(heldUntil) ? transferBy : heldUntil;
        return end.isAfter(own) ? end : own;
    }

    /**
     * Hạn check-in / bấm START sau khi đổi máy: khách đã check-in mà máy hỏng sát hạn thì được ít nhất một lần bấm START
     * nữa. Khách chưa đến thì giữ nguyên hạn cũ. null = lượt chưa có hạn (máy sấy chờ máy giặt).
     */
    public static Instant deadlineAfterSwitch(Instant deadline, boolean checkedIn, Instant now, OrderPolicy p) {
        if (deadline == null || !checkedIn) {
            return deadline;
        }
        Instant atLeast = now.plus(minutes(p.getStartWindowMinutes()));
        return deadline.isBefore(atLeast) ? atLeast : deadline;
    }

    /**
     * Máy mới phải trống tới lúc này thì mới nhận được lượt, tính cả khi khách bấm START ở phút cuối và chu kỳ của máy
     * mới: khách đặt sau trên máy đó luôn giữ đúng giờ. Không bao giờ ngắn hơn khoảng giữ cũ.
     */
    public static Instant endAfterSwitch(Instant currentEnd, Instant deadline, boolean comboDryer, int cycleMinutes,
                                         OrderPolicy p) {
        if (deadline == null) {
            return currentEnd;
        }
        // Máy sấy của combo: hạn chính là hạn bấm START. Chặng đầu: quét vé ở phút cuối rồi còn thời gian bấm START.
        int start = comboDryer ? 0 : p.getStartWindowMinutes();
        Instant needed = endAfterStart(deadline.plus(minutes(start)), cycleMinutes, 0, p);
        return needed.isAfter(currentEnd) ? needed : currentEnd;
    }

    public static Duration minutes(long m) {
        return Duration.ofMinutes(m);
    }
}
