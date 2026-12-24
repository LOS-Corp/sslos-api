package com.laundry.order;

import com.laundry.audit.AuditService;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.machine.MachineRepository;
import com.laundry.notification.NotificationService;
import com.laundry.payment.PaymentService;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Chuyển trạng thái của Đơn (SM-01) và Chặng máy (SM-02) do BookingService thực hiện: hết giữ chỗ, không đến, hủy,
 * hoàn tất và bỏ lượt. Mỗi test kiểm một chuyển hợp lệ và trường hợp chuyển không được xảy ra.
 */
class OrderLifecycleTest {

    static final Instant NOW = Instant.parse("2026-12-05T03:00:00Z");
    final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    final OrderRepository orders = mock(OrderRepository.class);
    final BookingSupport support = mock(BookingSupport.class);
    final OrderEventLog events = mock(OrderEventLog.class);
    final ActivationService activation = mock(ActivationService.class);
    final com.laundry.store.StoreService store = storeWithDefaults();
    final BookingService booking = new BookingService(orders, mock(OrderLegRepository.class), mock(MachineRepository.class),
            support, mock(AvailabilityService.class), activation, store,
            mock(PaymentService.class), mock(NotificationService.class), events, mock(AuditService.class), mock(QrCodes.class),
            mock(com.laundry.user.UserRepository.class), mock(com.laundry.assisted.LaundryService.class),
            mock(com.laundry.assisted.LockerAllocator.class), mock(VoucherService.class),
            mock(com.laundry.device.DeviceCommandService.class), clock, com.laundry.machine.TestPricing.flat(), com.laundry.issue.TestRefunds.saying(""),
            mock(DrumCheckService.class));

    final UUID customer = UUID.randomUUID();
    final Order o = new Order();
    final OrderLeg washer = new OrderLeg();
    final OrderLeg dryer = new OrderLeg();

    OrderLifecycleTest() {
        o.setCode("BBBBBB");
        o.setChannel(Order.Channel.APP);
        o.setService(Order.Service.WASH);
        o.setCustomerId(customer);
        o.setTotalAmount(30000);
        o.setDepositAmount(6000);
        washer.setOrderId(o.getId());
        washer.setLegNo(1);
        washer.setStatus(OrderLeg.Status.SCHEDULED);
        dryer.setOrderId(o.getId());
        dryer.setLegNo(2);
        dryer.setStatus(OrderLeg.Status.SCHEDULED);
        when(orders.lock(o.getId())).thenReturn(Optional.of(o));
        when(orders.findById(o.getId())).thenReturn(Optional.of(o));
        when(support.legs(o.getId())).thenReturn(List.of(washer));
    }

    /** TR-05: HOLD hết 5 phút chưa trả thì EXPIRED, nhả máy; còn hạn thì giữ nguyên. */
    @Test
    void holdExpiresOnlyAfterItsDeadlineAndReleasesTheMachine() {
        o.setStatus(Order.Status.HOLD);
        o.setHoldExpiresAt(NOW.plusSeconds(1));
        booking.expireHold(o.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.HOLD);
        o.setHoldExpiresAt(NOW.minusSeconds(29));
        booking.expireHold(o.getId());
        assertThat(o.getStatus()).as("tiền về trễ dưới 30 giây vẫn nhận").isEqualTo(Order.Status.HOLD);

        o.setHoldExpiresAt(NOW.minusSeconds(31));
        booking.expireHold(o.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.EXPIRED);
        assertThat(o.getCancellationKind()).isEqualTo(Order.CancellationKind.UNPAID);
        assertThat(washer.getStatus()).isEqualTo(OrderLeg.Status.CANCELLED);
        verify(support).release(washer);
    }

    /** TR-08: CONFIRMED quá ân hạn mà máy chưa chạy thì NO_SHOW (tính vi phạm); trước hạn thì chưa. */
    @Test
    void confirmedOrderBecomesNoShowOnlyAfterTheCheckInDeadline() {
        o.setStatus(Order.Status.CONFIRMED);
        o.setCheckinDeadlineAt(NOW.plusSeconds(1));
        booking.noShow(o.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.CONFIRMED);

        o.setCheckinDeadlineAt(NOW.minusSeconds(29));
        booking.noShow(o.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.CONFIRMED);

        o.setCheckinDeadlineAt(NOW.minusSeconds(31));
        booking.noShow(o.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.NO_SHOW);
        assertThat(o.getCancellationKind()).isEqualTo(Order.CancellationKind.NO_SHOW);
        assertThat(washer.getStatus()).isEqualTo(OrderLeg.Status.CANCELLED);
    }

    /** TR-09: IN_PROGRESS chưa chặng nào chạy, hết hạn START thì NO_SHOW; còn hạn START hoặc máy đã chạy thì không. */
    @Test
    void inProgressOrderBecomesNoShowOnlyWhenNoMachineRanAndStartWindowIsOver() {
        o.setStatus(Order.Status.IN_PROGRESS);
        o.setCheckinDeadlineAt(NOW.minusSeconds(60));
        washer.setStatus(OrderLeg.Status.ACTIVATED);
        washer.setActivationExpiresAt(NOW.plusSeconds(30));
        booking.noShow(o.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.IN_PROGRESS);

        washer.setStatus(OrderLeg.Status.RUNNING);
        booking.noShow(o.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.IN_PROGRESS);

        washer.setStatus(OrderLeg.Status.ACTIVATED);
        washer.setActivationExpiresAt(NOW.minusSeconds(60));
        booking.noShow(o.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.NO_SHOW);
        verify(activation).revoke(eq(washer), any());
    }

    /** TR-04: mọi chặng xong hoặc bị hủy và có ít nhất một chặng DONE thì COMPLETED; không chặng nào DONE thì không. */
    @Test
    void orderCompletesWhenEveryLegIsClosedAndOneWasUsed() {
        o.setStatus(Order.Status.IN_PROGRESS);
        when(support.legs(o.getId())).thenReturn(List.of(washer, dryer));
        washer.setStatus(OrderLeg.Status.DONE);
        dryer.setStatus(OrderLeg.Status.AWAITING_UNLOAD);
        booking.completeIfDone(o);
        assertThat(o.getStatus()).isEqualTo(Order.Status.IN_PROGRESS);

        washer.setStatus(OrderLeg.Status.CANCELLED);
        dryer.setStatus(OrderLeg.Status.INTERRUPTED);
        booking.completeIfDone(o);
        assertThat(o.getStatus()).isEqualTo(Order.Status.IN_PROGRESS);

        dryer.setStatus(OrderLeg.Status.DONE);
        booking.completeIfDone(o);
        assertThat(o.getStatus()).isEqualTo(Order.Status.COMPLETED);
        assertThat(o.getCompletedAt()).isEqualTo(NOW);
    }

    /** TR-10: nhân viên hủy đơn đang chạy do lỗi cửa hàng thì CANCELLED/STORE_FAULT; thiếu lý do thì bị từ chối. */
    @Test
    void staffCancelsAnInProgressOrderAsStoreFaultWithAReason() {
        o.setStatus(Order.Status.IN_PROGRESS);
        assertThatThrownBy(() -> booking.cancelByStaff(o.getId(), true, " "))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code()).isEqualTo(ErrorCode.REASON_REQUIRED);
        assertThat(o.getStatus()).isEqualTo(Order.Status.IN_PROGRESS);

        booking.cancelByStaff(o.getId(), true, "Máy hỏng, không có máy thay");
        assertThat(o.getStatus()).isEqualTo(Order.Status.CANCELLED);
        assertThat(o.getCancellationKind()).isEqualTo(Order.CancellationKind.STORE_FAULT);
    }

    /** TR-20 (và TR-07 qua API dịch vụ): khách hủy đơn CONFIRMED trước ân hạn, các chặng SCHEDULED thành CANCELLED. */
    @Test
    void customerCancellationClosesScheduledLegsAndKeepsTheMoney() {
        o.setStatus(Order.Status.CONFIRMED);
        o.setPaidAmount(6000);
        o.setCheckinDeadlineAt(NOW.plus(Duration.ofMinutes(30)));
        booking.cancelByCustomer(customer, o.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.CANCELLED);
        assertThat(o.getCancellationKind()).isEqualTo(Order.CancellationKind.CUSTOMER);
        assertThat(washer.getStatus()).isEqualTo(OrderLeg.Status.CANCELLED);
        assertThat(o.getPaidAmount()).isEqualTo(6000);
        verify(support).release(washer);
    }

    /** FE-08: đơn đã có máy chạy thì khách không hủy được (ORDER_STATE), trạng thái giữ nguyên. */
    @Test
    void customerCannotCancelOnceAMachineHasRun() {
        o.setStatus(Order.Status.IN_PROGRESS);
        o.setCheckinDeadlineAt(NOW.plus(Duration.ofMinutes(30)));
        washer.setStatus(OrderLeg.Status.RUNNING);
        assertThatThrownBy(() -> booking.cancelByCustomer(customer, o.getId()))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code()).isEqualTo(ErrorCode.ORDER_STATE);
        assertThat(o.getStatus()).isEqualTo(Order.Status.IN_PROGRESS);
        verify(support, never()).release(any());
    }

    /** FE-08: khách khác hủy đơn không phải của mình thì nhận "không tìm thấy", không lộ đơn. */
    @Test
    void anotherCustomerCannotCancelTheOrder() {
        o.setStatus(Order.Status.CONFIRMED);
        o.setCheckinDeadlineAt(NOW.plus(Duration.ofMinutes(30)));
        assertThatThrownBy(() -> booking.cancelByCustomer(UUID.randomUUID(), o.getId()))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(o.getStatus()).isEqualTo(Order.Status.CONFIRMED);
    }

    /** TR-19: bỏ lượt bị gián đoạn thì chặng CANCELLED, máy được nhả, không hoàn tiền; hết lượt thì đơn là lỗi cửa hàng (UAT G1). */
    @Test
    void droppingAnInterruptedLegCancelsItAndReleasesTheMachine() {
        o.setStatus(Order.Status.IN_PROGRESS);
        o.setPaidAmount(30000);
        washer.setStatus(OrderLeg.Status.INTERRUPTED);
        booking.cancelLeg(o, washer, "Khách bỏ lượt");
        assertThat(washer.getStatus()).isEqualTo(OrderLeg.Status.CANCELLED);
        assertThat(o.getPaidAmount()).isEqualTo(30000);
        verify(support).release(washer);
        assertThat(o.getStatus()).isEqualTo(Order.Status.CANCELLED);
        assertThat(o.getCancellationKind()).isEqualTo(Order.CancellationKind.STORE_FAULT);
    }

    /** UAT G1: lượt chạy lại sau sự cố quá hạn START thì trở về "bị gián đoạn", không thành "không đến". */
    @Test
    void missedRerunReturnsToInterruptedInsteadOfNoShow() {
        o.setStatus(Order.Status.IN_PROGRESS);
        o.setCheckinDeadlineAt(NOW.minusSeconds(600));
        washer.setInterruptionReason("Máy báo lỗi");
        washer.setStartDeadlineAt(NOW.minusSeconds(1));
        booking.noShow(o.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.IN_PROGRESS);
        assertThat(washer.getStatus()).isEqualTo(OrderLeg.Status.INTERRUPTED);
        verify(support).release(washer);
    }

    /** Câu báo không đến đọc số lần và số ngày vi phạm từ cấu hình cửa hàng. */
    private static com.laundry.store.StoreService storeWithDefaults() {
        com.laundry.store.StoreService store = mock(com.laundry.store.StoreService.class);
        org.mockito.Mockito.when(store.settings()).thenReturn(new com.laundry.store.StoreSettings());
        return store;
    }
}
