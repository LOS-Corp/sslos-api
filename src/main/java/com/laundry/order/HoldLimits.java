package com.laundry.order;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * TG-10: chặn một tài khoản giữ chỗ lặp lại để chiếm lịch. Áp cho mọi đường khách đăng nhập tự tạo đơn giữ chỗ (kênh APP:
 * web khách và app): đặt trước / đặt ngay ({@link BookingService#createAdvance}) và giặt hộ
 * ({@code LaundryService.create}). Không áp cho kiosk (đơn không gắn tài khoản) và không áp cho đổi giờ / đổi máy của đơn
 * đã có. Gọi sau {@link BookingSupport#lockSchedule()}: hai yêu cầu cùng lúc của một khách không cùng lọt qua.
 * <ol>
 *   <li>Mỗi khách một đơn chờ thanh toán: còn đơn HOLD trong hạn giữ chỗ thì từ chối ({@link ErrorCode#HOLD_PENDING}, kèm
 *       {@code orderId}, {@code orderCode}).</li>
 *   <li>Tối đa {@link #MAX_UPCOMING} đơn sắp tới ({@link ErrorCode#UPCOMING_LIMIT}). Đơn sắp tới = đơn CONFIRMED: đã trả
 *       tiền, chưa mở máy chặng nào, chưa bỏ đồ vào tủ (mở máy / bỏ đồ thì đơn sang IN_PROGRESS), và chưa quá hạn check-in.
 *       Đơn HOLD không cần đếm: còn hạn thì đã bị chặn ở mục trên.</li>
 *   <li>{@link #UNPAID_LIMIT} lần giữ chỗ không trả đồng nào (hết giờ hoặc tự hủy, {@link Order.CancellationKind#UNPAID})
 *       trong {@link #UNPAID_WINDOW} thì tạm khóa {@link #UNPAID_LOCK} tính từ lần gần nhất
 *       ({@link ErrorCode#HOLD_COOLDOWN}, kèm {@code until}). Đơn đóng do lỗi cửa hàng (STORE_FAULT) không đếm.</li>
 * </ol>
 */
public final class HoldLimits {

    static final int MAX_UPCOMING = 3;
    static final int UNPAID_LIMIT = 3;
    static final Duration UNPAID_WINDOW = Duration.ofMinutes(30);
    static final Duration UNPAID_LOCK = Duration.ofMinutes(30);

    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");

    private HoldLimits() {
    }

    /** Ném lỗi khi khách chưa được giữ thêm chỗ lúc {@code now}; {@code zone}: giờ cửa hàng, để ghi giờ được thử lại. */
    public static void require(OrderRepository orders, UUID customerId, Instant now, ZoneId zone) {
        List<Order> pending = orders.pendingAppHolds(customerId, now);
        if (!pending.isEmpty()) {
            Order o = pending.get(0);
            throw new BusinessException(ErrorCode.HOLD_PENDING, "Bạn đang có đơn " + o.getCode()
                    + " chờ thanh toán. Trả tiền hoặc hủy đơn đó rồi đặt đơn khác.",
                    Map.of("orderId", o.getId().toString(), "orderCode", o.getCode()));
        }
        if (orders.countUpcomingAppOrders(customerId, now) >= MAX_UPCOMING) {
            throw new BusinessException(ErrorCode.UPCOMING_LIMIT, "Bạn đang có " + MAX_UPCOMING
                    + " đơn sắp tới. Dùng xong hoặc hủy bớt một đơn rồi đặt thêm.", Map.of("limit", MAX_UPCOMING));
        }
        Instant until = lockedUntil(orders.unpaidAppClosings(customerId, now.minus(UNPAID_WINDOW).minus(UNPAID_LOCK)), now);
        if (until != null) {
            throw new BusinessException(ErrorCode.HOLD_COOLDOWN, "Bạn đã giữ chỗ " + UNPAID_LIMIT
                    + " lần mà chưa trả tiền. Mời thử lại từ " + HHMM.format(roundUp(until).atZone(zone)) + ".",
                    Map.of("until", until.toString()));
        }
    }

    /**
     * Lúc hết tạm khóa, null = không khóa. {@code closings}: lúc đóng các đơn không trả, mới nhất trước. Tìm nhóm
     * {@link #UNPAID_LIMIT} lần nằm gọn trong {@link #UNPAID_WINDOW} chứ không đếm "30 phút gần đây": đếm như vậy thì lần đầu
     * vừa trôi khỏi cửa sổ là khóa mở sớm, không đủ {@link #UNPAID_LOCK} từ lần gần nhất.
     */
    static Instant lockedUntil(List<Instant> closings, Instant now) {
        for (int i = 0; i + UNPAID_LIMIT <= closings.size(); i++) {
            Instant until = closings.get(i).plus(UNPAID_LOCK);
            if (!until.isAfter(now)) return null;
            Instant first = closings.get(i + UNPAID_LIMIT - 1);
            if (!first.isBefore(closings.get(i).minus(UNPAID_WINDOW))) return until;
        }
        return null;
    }

    /** Làm tròn lên phút: khách thử lại đúng giờ ghi trong câu báo thì đã hết khóa. */
    private static Instant roundUp(Instant t) {
        Instant minute = t.truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
        return minute.equals(t) ? t : minute.plusSeconds(60);
    }
}
