package com.laundry.order;

import java.time.Duration;
import java.time.Instant;

/**
 * Hủy / không đến (§11), hàm thuần. Hệ thống không hoàn tiền: đơn hủy hay khách không đến thì tiền đã trả cửa hàng giữ;
 * khách cần hỗ trợ về tiền thì gửi báo lỗi loại Hoàn tiền kèm mã đơn, chủ cửa hàng xem và tự chuyển khoản ngoài hệ thống.
 * <pre>
 *   hủy / hết giờ giữ chỗ khi chưa trả (HOLD)          -> UNPAID
 *   khách (app hoặc kiosk) hủy trước khi máy chạy      -> CUSTOMER   (không tính vi phạm)
 *   hết ân hạn mà máy chưa chạy                        -> NO_SHOW    (đơn đặt trước: tính vi phạm)
 *   lỗi cửa hàng (nhân viên ghi nhận, máy hỏng...)     -> STORE_FAULT (không tính vi phạm)
 * </pre>
 */
public final class CancellationRules {

    /** Nhắc kèm thông báo khi đơn đã trả tiền mà kết thúc không dùng máy. */
    public static final String MONEY_HELP = "Tiền đã trả không được hoàn tự động; cần hỗ trợ, gửi báo lỗi loại Hoàn tiền kèm mã đơn";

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
