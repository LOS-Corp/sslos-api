package com.laundry.order;

import java.time.Duration;
import java.time.Instant;

/**
 * Hủy / không đến (§11), hàm thuần. Hệ thống không hoàn tiền: đơn hủy hay khách không đến thì tiền đã trả cửa hàng giữ;
 * khách cần hỗ trợ về tiền thì gửi yêu cầu Hoàn tiền kèm mã đơn. Đơn hủy vì lỗi cửa hàng thì hệ thống tự tạo yêu cầu đó
 * ({@link com.laundry.issue.RefundTickets}); chủ cửa hàng xem và quyết định, không khoản nào tự hoàn.
 * <pre>
 *   hủy / hết giờ giữ chỗ khi chưa trả (HOLD)          -> UNPAID
 *   khách (app hoặc kiosk) hủy trước khi máy chạy      -> CUSTOMER   (không tính vi phạm)
 *   hết ân hạn mà máy chưa chạy                        -> NO_SHOW    (đơn đặt trước: tính vi phạm)
 *   lỗi cửa hàng (nhân viên ghi nhận, máy hỏng...)     -> STORE_FAULT (không tính vi phạm)
 *   khách hủy lúc đơn đang giữ vì máy lỗi (L4-07)      -> STORE_FAULT (không tính vi phạm, có yêu cầu hoàn tiền)
 * </pre>
 */
public final class CancellationRules {

    /** Nhắc kèm thông báo khi đơn đã trả tiền mà kết thúc không dùng máy. */
    public static final String MONEY_HELP = "Tiền đã trả không tự hoàn; cần xem xét, bạn gửi yêu cầu hoàn tiền kèm mã đơn";

    /** Gợi ý khi đơn giặt + sấy chưa giặt bị hủy cả đơn vì hết máy sấy (L1-05), không dấu chấm cuối. */
    static final String WASH_STILL_BOOKABLE = "Bạn vẫn đặt được lượt giặt riêng";

    /** Đuôi lý do hủy khi máy của đơn hỏng / bị khóa mà không còn máy khác ({@link ReassignmentService#reassign}). */
    static final String NO_REPLACEMENT = ", không có máy thay thế";
    static final String WASHER_FAILED = "Máy giặt gặp sự cố, lượt sấy chưa dùng";
    static final String DRUM_WAIT_OVER = "Lồng máy còn đồ của khách trước, hết giờ chờ";
    static final String OFFLINE_AT_CHECKIN = "Máy mất kết nối trong giờ check-in";
    /** Khách tự hủy lúc đơn đang được giữ vì máy lỗi ({@link FaultHold}). */
    static final String LEFT_DURING_FAULT = "Khách hủy khi máy của đơn đang gặp sự cố";
    static final String STARTED_TOO_LATE = "Đã quét vé nhưng máy chưa chạy trước hạn";

    /**
     * Vì sao cửa hàng hủy đơn, nói cho khách ở nơi công khai (kiosk, trang theo dõi), có dấu chấm cuối; null khi không phải lỗi cửa
     * hàng (L1B-02). Lý do lưu ở đơn có thể là lời nhân viên ghi, nên chỉ các lý do hệ thống tự sinh mới được nói cụ thể.
     */
    public static String closeHint(Order o) {
        return closeHint(o.getCancellationKind(), o.getCancelReason());
    }

    static String closeHint(Order.CancellationKind kind, String reason) {
        if (kind != Order.CancellationKind.STORE_FAULT) return null;
        String why = reason == null ? "" : reason;
        String hint = ". " + WASH_STILL_BOOKABLE;
        if (why.endsWith(NO_REPLACEMENT + hint)) {
            return "Máy sấy của đơn không dùng được và cửa hàng không còn máy sấy khác trống. " + WASH_STILL_BOOKABLE + ".";
        }
        if (why.endsWith(NO_REPLACEMENT)) return "Máy của đơn không dùng được và cửa hàng không còn máy khác trống.";
        switch (why) {
            case WASHER_FAILED:
            case DRUM_WAIT_OVER:
            case OFFLINE_AT_CHECKIN:
                return why + ".";
            case LEFT_DURING_FAULT:
                return "Bạn đã hủy đơn khi máy của đơn đang gặp sự cố; đơn không tính vi phạm.";
            case STARTED_TOO_LATE:
                return "Bạn đã quét vé nhưng máy chưa chạy trước hạn; đơn không tính vi phạm.";
            default:
                return "Cửa hàng đã hủy đơn này vì sự cố phía cửa hàng.";
        }
    }

    /**
     * Đơn giặt + sấy mất riêng lượt sấy {@code dryer} khi máy giặt đã chạy: vì sao và tiền lượt sấy thế nào, câu cho khách ở mọi màn
     * (L4-06), có dấu chấm cuối. Null khi không phải trường hợp đó, khi khách tự bỏ lượt, hoặc khi cả đơn đã hủy ({@link #closeHint}).
     */
    static String dryerNote(Order o, OrderLeg dryer, String machineCode) {
        if (!BookingSupport.comboDryer(o, dryer) || dryer.getStatus() != OrderLeg.Status.CANCELLED
                || o.getStatus() == Order.Status.CANCELLED || dryer.getInterruptionReason() == null) return null;
        String money = " Tiền lượt sấy " + com.laundry.common.Money.format(dryer.getPriceAmount())
                + " không tự hoàn; cần xem xét, bạn gửi yêu cầu hoàn tiền kèm mã đơn.";
        switch (dryer.getInterruptionReason()) {
            case OrderLeg.LATE_TRANSFER:
                return "Lượt sấy đã bị hủy vì máy sấy " + machineCode + " chưa được bấm START trước hạn." + money;
            case OrderLeg.WASH_STORED:
                return "Lượt sấy đã bị hủy vì quá giờ chuyển đồ, nhân viên đã lấy đồ của bạn ở máy giặt ra cất." + money;
            case OrderLeg.DRYER_STORE_FAULT:
                return "Lượt sấy đã bị hủy vì máy sấy gặp sự cố phía cửa hàng, không phải lỗi của bạn. Hệ thống đã gửi yêu cầu hoàn"
                        + " tiền lượt sấy cho cửa hàng.";
            default:
                return null;
        }
    }

    private CancellationRules() {
    }

    /** Khách (hoặc kiosk) chủ động hủy một đơn chưa có chặng nào chạy. */
    public static Order.CancellationKind cancel(Order o) {
        return o.getStatus() == Order.Status.HOLD ? Order.CancellationKind.UNPAID : Order.CancellationKind.CUSTOMER;
    }

    /** Đổi giờ miễn phí 1 lần, trước giờ bắt đầu {@link OrderPolicy#getRescheduleBeforeMinutes()} phút. */
    public static boolean canReschedule(Order o, OrderPolicy p, Instant now) {
        return o.getChannel() == Order.Channel.APP && o.getStatus() == Order.Status.CONFIRMED && o.getRescheduleCount() == 0
                && now.isBefore(o.getScheduledStartAt().minus(Duration.ofMinutes(p.getRescheduleBeforeMinutes())));
    }
}
