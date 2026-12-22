package com.laundry.order;

import com.laundry.audit.AuditService;
import com.laundry.machine.MachineRepository;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import com.laundry.payment.PaymentService;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * TT-30: khách đã quét vé (checkedInAt) mà máy chưa chạy trước hạn thì đơn vẫn đóng ở trạng thái không đến nhưng không tính
 * vi phạm (loại hủy STORE_FAULT, counts_as_violation chỉ đúng với NO_SHOW); khách chưa quét vé vẫn tính như cũ.
 */
class NoShowAfterCheckInTest {

    static final Instant NOW = Instant.parse("2026-12-22T03:00:00Z");

    final OrderRepository orders = mock(OrderRepository.class);
    final BookingSupport support = mock(BookingSupport.class);
    final NotificationService notifications = mock(NotificationService.class);
    final BookingService booking = new BookingService(orders, mock(OrderLegRepository.class), mock(MachineRepository.class),
            support, mock(AvailabilityService.class), mock(ActivationService.class), mock(com.laundry.store.StoreService.class),
            mock(PaymentService.class), notifications, mock(OrderEventLog.class), mock(AuditService.class), mock(QrCodes.class),
            mock(com.laundry.user.UserRepository.class), mock(com.laundry.assisted.LaundryService.class),
            mock(com.laundry.assisted.LockerAllocator.class), mock(VoucherService.class),
            mock(com.laundry.device.DeviceCommandService.class), Clock.fixed(NOW, ZoneOffset.UTC),
            com.laundry.machine.TestPricing.flat());

    private Order lateOrder(Instant checkedInAt) {
        Order o = new Order();
        o.setCode("NOSHOW");
        o.setChannel(Order.Channel.APP);
        o.setService(Order.Service.WASH);
        o.setStatus(Order.Status.CONFIRMED);
        o.setCustomerId(UUID.randomUUID());
        o.setTotalAmount(30_000);
        o.setPaidAmount(15_000);
        o.setCheckinDeadlineAt(NOW.minusSeconds(600));
        o.setCheckedInAt(checkedInAt);
        OrderLeg leg = new OrderLeg();
        leg.setOrderId(o.getId());
        leg.setStatus(OrderLeg.Status.SCHEDULED);
        when(orders.lock(o.getId())).thenReturn(Optional.of(o));
        when(support.legs(o.getId())).thenReturn(List.of(leg));
        return o;
    }

    @Test
    void aCustomerWhoScannedTheTicketIsNotChargedAViolation() {
        Order o = lateOrder(NOW.minusSeconds(900));

        booking.noShow(o.getId());

        assertThat(o.getStatus()).isEqualTo(Order.Status.NO_SHOW);
        assertThat(o.getCancellationKind()).isEqualTo(Order.CancellationKind.STORE_FAULT);
        verify(notifications).order(eq(o), eq(Notification.Type.ORDER_CANCELLED), eq("Đơn NOSHOW đã kết thúc"),
                contains("Bạn đã quét vé nhưng máy chưa chạy trước hạn; nếu tiền về trễ, cửa hàng sẽ trả lại"), isNull());
    }

    @Test
    void aCustomerWhoNeverScannedIsStillANoShow() {
        Order o = lateOrder(null);

        booking.noShow(o.getId());

        assertThat(o.getStatus()).isEqualTo(Order.Status.NO_SHOW);
        assertThat(o.getCancellationKind()).isEqualTo(Order.CancellationKind.NO_SHOW);
        verify(notifications).order(eq(o), eq(Notification.Type.ORDER_CANCELLED), eq("Đơn NOSHOW đã kết thúc"),
                contains("Không đến"), isNull());
    }
}
