package com.laundry.order;

import com.laundry.store.StoreSettings;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * Vi phạm lặp lại (§11.1): đủ {@code threshold} lần không đến / hủy muộn trong {@code windowDays} ngày
 * thì {@code penaltyDays} ngày tiếp theo (tính từ lần vi phạm làm đủ số) khách phải trả 100% khi đặt trước.
 */
public final class ViolationPolicy {

    private static final DateTimeFormatter WHEN =
            DateTimeFormatter.ofPattern("HH:mm dd/MM/yyyy").withZone(ZoneId.of("Asia/Ho_Chi_Minh"));

    private ViolationPolicy() {
    }

    /** {@code times} tăng dần. */
    public static boolean penaltyActive(List<Instant> times, Instant now, int threshold, int windowDays, int penaltyDays) {
        return penaltyUntil(times, now, threshold, windowDays, penaltyDays) != null;
    }

    /**
     * Câu báo cho khách khi đơn sắp bị tính vi phạm lúc {@code now} (HT8-06): lần thứ mấy, và hạn phải trả đủ nếu chạm ngưỡng.
     * {@code earlier} tăng dần, chưa gồm đơn này. Đơn không tính vi phạm (kiosk, không có tài khoản) thì chỉ có {@code lead}.
     * Không có dấu chấm cuối.
     */
    public static String noShowNotice(String lead, Order o, List<Instant> earlier, Instant now, StoreSettings s) {
        if (o.getChannel() != Order.Channel.APP || o.getCustomerId() == null) return lead;
        List<Instant> times = new ArrayList<>(earlier);
        times.add(now);
        long recent = recentCount(times, now, s.getViolationWindowDays());
        String text = lead + ". Đơn này đã tính 1 lần vi phạm: " + recent + " lần trong " + s.getViolationWindowDays()
                + " ngày (ngưỡng " + s.getViolationThreshold() + " lần)";
        Instant until = penaltyUntil(times, now, s.getViolationThreshold(), s.getViolationWindowDays(), s.getViolationPenaltyDays());
        return until == null ? text : text + ". Bạn phải trả đủ tiền khi đặt trước tới " + WHEN.format(until);
    }

    /** Mốc cũ nhất còn ảnh hưởng tới việc phạt lúc {@code now}. */
    public static Instant relevantSince(Instant now, StoreSettings s) {
        return now.minus(Duration.ofDays(s.getViolationWindowDays() + s.getViolationPenaltyDays()));
    }

    /** Số lần vi phạm trong {@code windowDays} ngày gần nhất. */
    public static long recentCount(List<Instant> times, Instant now, int windowDays) {
        Instant from = now.minus(Duration.ofDays(windowDays));
        return times.stream().filter(t -> !t.isBefore(from)).count();
    }

    /** Lúc hết phạt (muộn nhất trong các lần phạt còn hiệu lực); null khi không bị phạt. */
    public static Instant penaltyUntil(List<Instant> times, Instant now, int threshold, int windowDays, int penaltyDays) {
        if (threshold < 1 || times.size() < threshold) return null;
        Instant until = null;
        Duration window = Duration.ofDays(windowDays);
        Duration penalty = Duration.ofDays(penaltyDays);
        for (int i = threshold - 1; i < times.size(); i++) {
            Instant trigger = times.get(i);
            Instant first = times.get(i - threshold + 1);
            if (Duration.between(first, trigger).compareTo(window) <= 0
                    && !now.isAfter(trigger.plus(penalty))) {
                until = trigger.plus(penalty);   // times tăng dần nên lần sau luôn muộn hơn
            }
        }
        return until;
    }
}
