package com.laundry.order;

import com.laundry.audit.AuditService;
import com.laundry.machine.MachineRepository;
import com.laundry.machine.MachineReservation;
import com.laundry.machine.MachineReservationRepository;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import com.laundry.payment.PaymentEvents;
import com.laundry.payment.PaymentIntent;
import com.laundry.payment.PaymentService;
import com.laundry.realtime.RealtimePublisher;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Tiền của đơn A về trong 30 giây nhận trễ, sau khi đơn B đã giữ đúng máy và giờ đó: A không được xác nhận
 * (chỉ một đơn CONFIRMED trên máy). Máy còn trống thì A giữ lại đúng khoảng cũ và được xác nhận.
 */
class LatePaymentHoldTest {

    static final Instant NOW = Instant.parse("2026-12-05T03:00:00Z");
    final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    // ---- BookingService với các phụ thuộc giả ----
    final OrderRepository orders = mock(OrderRepository.class);
    final BookingSupport support = mock(BookingSupport.class);
    final PaymentService payments = mock(PaymentService.class);
    final NotificationService notifications = mock(NotificationService.class);
    final OrderEventLog events = mock(OrderEventLog.class);
    final com.laundry.issue.RefundTickets refunds = com.laundry.issue.TestRefunds.saying("Đã ghi nhận, mã phiếu ABC123");
    final BookingService booking = new BookingService(orders, mock(OrderLegRepository.class), mock(MachineRepository.class),
            support, mock(AvailabilityService.class), mock(ActivationService.class), mock(com.laundry.store.StoreService.class),
            payments, notifications, events, mock(AuditService.class), mock(QrCodes.class),
            mock(com.laundry.user.UserRepository.class), mock(com.laundry.assisted.LaundryService.class),
            mock(com.laundry.assisted.LockerAllocator.class), mock(VoucherService.class),
            mock(com.laundry.device.DeviceCommandService.class), clock, com.laundry.machine.TestPricing.flat(), refunds,
            mock(DrumCheckService.class));

    final Order a = new Order();
    final OrderLeg leg = new OrderLeg();

    LatePaymentHoldTest() {
        a.setCode("AAAAAA");
        a.setChannel(Order.Channel.APP);
        a.setService(Order.Service.WASH);
        a.setStatus(Order.Status.HOLD);
        a.setCustomerId(UUID.randomUUID());
        a.setDepositAmount(15000);
        a.setTotalAmount(30000);
        a.setPaidAmount(15000);
        leg.setOrderId(a.getId());
        leg.setStatus(OrderLeg.Status.SCHEDULED);
        when(orders.lock(a.getId())).thenReturn(Optional.of(a));
        when(support.legs(a.getId())).thenReturn(List.of(leg));
    }

    @Test
    void lateMoneyDoesNotConfirmWhenAnotherOrderHoldsTheMachine() {
        a.setHoldExpiresAt(NOW.minusSeconds(20));
        when(support.reclaim(leg)).thenReturn(false);

        paid();

        verify(support).lockSchedule();
        assertThat(a.getStatus()).isEqualTo(Order.Status.CANCELLED);
        assertThat(a.getCancellationKind()).isEqualTo(Order.CancellationKind.STORE_FAULT);
        verify(notifications, never()).confirmed(any(Order.class));
        verify(notifications).order(eq(a), eq(Notification.Type.ORDER_CANCELLED), anyString(),
                org.mockito.ArgumentMatchers.contains("Đơn đã hủy. Đã ghi nhận, mã phiếu ABC123."), isNull());
        verify(refunds).openForOrder(eq(a), anyString());
        verify(events).record(eq(a.getId()), eq("PAID_AFTER_HOLD_LOST"), any(), any(), any());
    }

    @Test
    void lateMoneyConfirmsWhenTheSlotIsStillFree() {
        a.setHoldExpiresAt(NOW.minusSeconds(20));
        when(support.reclaim(leg)).thenReturn(true);

        paid();

        assertThat(a.getStatus()).isEqualTo(Order.Status.CONFIRMED);
        verify(notifications).confirmed(a);
    }

    @Test
    void moneyWithinTheHoldNeedsNoReclaim() {
        a.setHoldExpiresAt(NOW.plusSeconds(60));

        paid();

        verify(support, never()).lockSchedule();
        verify(support, never()).reclaim(any(OrderLeg.class));
        assertThat(a.getStatus()).isEqualTo(Order.Status.CONFIRMED);
    }

    private void paid() {
        booking.onIntentPaid(new PaymentEvents.IntentPaid(UUID.randomUUID(), a.getId(), PaymentIntent.Purpose.DEPOSIT));
    }

    // ---- BookingSupport.reclaim ----

    final NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
    final MachineReservationRepository reservations = mock(MachineReservationRepository.class);
    final BookingSupport realSupport = new BookingSupport(jdbc, reservations, mock(OrderLegRepository.class),
            JsonMapper.builder().build(), mock(EntityManager.class), mock(RealtimePublisher.class), clock);

    @Test
    void reclaimReactivatesTheSameSlotOnlyIfNobodyElseHoldsIt() {
        MachineReservation released = reservation(false);
        OrderLeg l = legFor(released);
        when(reservations.overlapping(released.getMachineId(), released.getStartsAt(), released.getEndsAt()))
                .thenReturn(List.of());
        assertThat(realSupport.reclaim(l)).isTrue();
        assertThat(released.isActive()).isTrue();
        // Các giữ chỗ hết hạn khác trên máy được nhả, nhưng không nhả của chính đơn này.
        verify(jdbc).update(anyString(), org.mockito.ArgumentMatchers.<MapSqlParameterSource>argThat(
                p -> l.getOrderId().toString().equals(p.getValue("keep"))));

        MachineReservation taken = reservation(false);
        OrderLeg l2 = legFor(taken);
        when(reservations.overlapping(taken.getMachineId(), taken.getStartsAt(), taken.getEndsAt()))
                .thenReturn(List.of(reservation(true)));
        assertThat(realSupport.reclaim(l2)).isFalse();
        assertThat(taken.isActive()).isFalse();
    }

    @Test
    void reclaimKeepsAnActiveSlot() {
        MachineReservation active = reservation(true);
        assertThat(realSupport.reclaim(legFor(active))).isTrue();
        verify(reservations, never()).overlapping(any(UUID.class), any(Instant.class), any(Instant.class));
    }

    private MachineReservation reservation(boolean active) {
        MachineReservation r = new MachineReservation();
        r.setMachineId(UUID.randomUUID());
        r.setStartsAt(NOW.plusSeconds(600));
        r.setEndsAt(NOW.plusSeconds(4200));
        r.setActive(active);
        return r;
    }

    private OrderLeg legFor(MachineReservation r) {
        OrderLeg l = new OrderLeg();
        l.setOrderId(UUID.randomUUID());
        l.setReservationId(r.getId());
        when(reservations.findById(r.getId())).thenReturn(Optional.of(r));
        return l;
    }
}
