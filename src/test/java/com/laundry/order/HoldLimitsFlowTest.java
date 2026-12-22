package com.laundry.order;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.store.StoreDtos;
import com.laundry.store.StoreService;
import com.laundry.store.StoreSettings;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;

/** TG-10 trên PostgreSQL thật: đặt máy trên app bị chặn khi giữ chỗ lặp, kiosk và đơn lỗi cửa hàng thì không. */
class HoldLimitsFlowTest extends OrderFlowTestBase {

    @MockitoSpyBean
    StoreService store;

    final Instant base = Instant.now().truncatedTo(ChronoUnit.HOURS).plus(Duration.ofHours(3));

    @BeforeEach
    void storeOpenAllDay() {
        doNothing().when(store).requireReady();
        doReturn(new StoreDtos.Readiness(true, List.of())).when(store).readiness();
        jdbc.update("delete from store_hours");
        for (int d = 1; d <= 7; d++) {
            jdbc.update("insert into store_hours (kind, day_of_week, opens_at, closes_at) values ('OPEN', ?, '00:00', '23:59')", d);
        }
        StoreSettings s = store.settings();
        s.setWashEnabled(true);
        s.setAdvanceQuotaPercent(100);
        s.setMaxAdvanceBookingHours(48);
        w1.setCycleMinutes(1);
        machines.saveAndFlush(w1);
    }

    /** Lượt thứ {@code slot}, cách nhau 1 giờ để không trùng máy. */
    private Order book(int slot) {
        return booking.createAdvance(customer, Order.Service.WASH, base.plus(Duration.ofHours(slot)), w1.getId(), null);
    }

    private ErrorCode refused(int slot) {
        BusinessException e = catchThrowableOfType(BusinessException.class, () -> book(slot));
        return e == null ? null : e.code();
    }

    private void confirmed(Order o) {
        o.setStatus(Order.Status.CONFIRMED);
        orders.saveAndFlush(o);
    }

    /** Đơn đã đóng cách đây {@code minutes} phút. */
    private void closed(Order.Channel channel, Order.CancellationKind kind, int minutes) {
        Order o = order(Order.Service.WASH, in(-minutes));
        o.setChannel(channel);
        o.setStatus(Order.Status.CANCELLED);
        o.setCancellationKind(kind);
        o.setCancelledAt(in(-minutes));
        o.setPaidAmount(0);
        orders.saveAndFlush(o);
    }

    @Test
    void oneHoldAtATimeUntilItIsPaidCancelledOrExpired() {
        Order first = book(0);
        BusinessException e = catchThrowableOfType(BusinessException.class, () -> book(1));
        assertThat(e.code()).isEqualTo(ErrorCode.HOLD_PENDING);
        assertThat(e.details()).containsEntry("orderId", first.getId().toString());

        first.setHoldExpiresAt(Instant.now().minusSeconds(1));
        orders.saveAndFlush(first);
        Order second = book(1);
        booking.cancelByCustomer(customer, second.getId());
        Order third = book(2);
        confirmed(third);
        assertThat(book(3).getStatus()).isEqualTo(Order.Status.HOLD);
    }

    @Test
    void theFourthUpcomingOrderIsRefusedUntilOneIsInUse() {
        Order first = book(0);
        confirmed(first);
        confirmed(book(1));
        confirmed(book(2));
        assertThat(refused(3)).isEqualTo(ErrorCode.UPCOMING_LIMIT);
        first.setStatus(Order.Status.IN_PROGRESS);
        orders.saveAndFlush(first);
        assertThat(refused(3)).isNull();
    }

    @Test
    void cancellingThreeUnpaidHoldsLocksTheNext() {
        for (int i = 0; i < 3; i++) booking.cancelByCustomer(customer, book(i).getId());
        BusinessException e = catchThrowableOfType(BusinessException.class, () -> book(3));
        assertThat(e.code()).isEqualTo(ErrorCode.HOLD_COOLDOWN);
        assertThat(Instant.parse((String) e.details().get("until"))).isAfter(Instant.now().plus(Duration.ofMinutes(29)));
    }

    @Test
    void storeFaultKioskAndOldClosingsDoNotCount() {
        closed(Order.Channel.APP, Order.CancellationKind.UNPAID, 2);
        closed(Order.Channel.APP, Order.CancellationKind.UNPAID, 3);
        closed(Order.Channel.APP, Order.CancellationKind.STORE_FAULT, 4);
        closed(Order.Channel.APP, Order.CancellationKind.CUSTOMER, 4);
        closed(Order.Channel.KIOSK, Order.CancellationKind.UNPAID, 4);
        closed(Order.Channel.APP, Order.CancellationKind.UNPAID, 40);
        assertThat(refused(0)).isNull();
    }

    /** Khách ở kiosk không bị chặn, kể cả nhiều đơn chờ trả cùng số điện thoại. */
    @Test
    void theKioskIsNotLimited() {
        UUID kiosk = UUID.randomUUID();
        jdbc.update("insert into kiosks (id, code, name) values (?, 'KH9', 'Kiosk test')", kiosk);
        assertThat(booking.createWalkIn(kiosk, Order.Service.WASH, w1.getId(), null, "0901234567").getOrder().getStatus())
                .isEqualTo(Order.Status.HOLD);
        assertThat(booking.createWalkIn(kiosk, Order.Service.WASH, w2.getId(), null, "0901234567").getOrder().getStatus())
                .isEqualTo(Order.Status.HOLD);
    }
}
