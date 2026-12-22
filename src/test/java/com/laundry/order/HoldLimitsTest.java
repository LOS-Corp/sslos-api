package com.laundry.order;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** TG-10: ngưỡng và câu báo của ba chốt giữ chỗ (truy vấn thật: {@link HoldLimitsFlowTest}). */
class HoldLimitsTest {

    static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");
    /** 10:00:00 giờ Việt Nam. */
    static final Instant NOW = Instant.parse("2026-12-22T03:00:00Z");

    final OrderRepository orders = mock(OrderRepository.class);
    final UUID customer = UUID.randomUUID();

    private static Instant ago(int minutes) {
        return NOW.minus(Duration.ofMinutes(minutes));
    }

    private BusinessException refused() {
        return catchThrowableOfType(BusinessException.class, () -> HoldLimits.require(orders, customer, NOW, VN));
    }

    private void allowed() {
        assertThatCode(() -> HoldLimits.require(orders, customer, NOW, VN)).doesNotThrowAnyException();
    }

    @Test
    void anUnpaidHoldBlocksTheNextOneAndNamesTheOrder() {
        Order o = new Order();
        o.setCode("ABC123");
        when(orders.pendingAppHolds(customer, NOW)).thenReturn(List.of(o));
        BusinessException e = refused();
        assertThat(e.code()).isEqualTo(ErrorCode.HOLD_PENDING);
        assertThat(e).hasMessage("Bạn đang có đơn ABC123 chờ thanh toán. Trả tiền hoặc hủy đơn đó rồi đặt đơn khác.");
        assertThat(e.details()).isEqualTo(Map.of("orderId", o.getId().toString(), "orderCode", "ABC123"));
    }

    @Test
    void threeUpcomingOrdersAreTheMost() {
        when(orders.countUpcomingAppOrders(customer, NOW)).thenReturn(2L);
        allowed();
        when(orders.countUpcomingAppOrders(customer, NOW)).thenReturn(3L);
        assertThat(refused().code()).isEqualTo(ErrorCode.UPCOMING_LIMIT);
    }

    @Test
    void threeUnpaidHoldsLockUntilHalfAnHourAfterTheLatest() {
        when(orders.unpaidAppClosings(any(), any())).thenReturn(List.of(ago(5).plusSeconds(20), ago(12), ago(20)));
        BusinessException e = refused();
        assertThat(e.code()).isEqualTo(ErrorCode.HOLD_COOLDOWN);
        // Hết khóa 10:25:20, câu báo làm tròn lên 10:26.
        assertThat(e).hasMessage("Bạn đã giữ chỗ 3 lần mà chưa trả tiền. Mời thử lại từ 10:26.");
        assertThat(e.details()).isEqualTo(Map.of("until", "2026-12-22T03:25:20Z"));
    }

    @Test
    void twoUnpaidHoldsDoNotLock() {
        assertThat(HoldLimits.lockedUntil(List.of(), NOW)).isNull();
        assertThat(HoldLimits.lockedUntil(List.of(ago(1), ago(2)), NOW)).isNull();
    }

    @Test
    void theThreeMustFallWithinHalfAnHour() {
        assertThat(HoldLimits.lockedUntil(List.of(ago(1), ago(15), ago(31)), NOW)).isEqualTo(ago(1).plus(HoldLimits.UNPAID_LOCK));
        assertThat(HoldLimits.lockedUntil(List.of(ago(1), ago(15), ago(32)), NOW)).isNull();
    }

    /** Lần đầu đã quá 30 phút nhưng lần gần nhất mới 20 phút trước: vẫn còn khóa 10 phút. */
    @Test
    void theLockLastsTheFullHalfHourFromTheLatest() {
        List<Instant> closings = List.of(ago(20), ago(30), ago(45));
        assertThat(HoldLimits.lockedUntil(closings, NOW)).isEqualTo(NOW.plus(Duration.ofMinutes(10)));
        assertThat(HoldLimits.lockedUntil(closings, NOW.plus(Duration.ofMinutes(10)))).isNull();
    }
}
