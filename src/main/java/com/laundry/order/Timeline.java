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

    public static Duration minutes(long m) {
        return Duration.ofMinutes(m);
    }
}
