package com.laundry.order;

import com.laundry.audit.AuditService;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceCommandService;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.machine.MachineReservation;
import com.laundry.notification.NotificationService;
import com.laundry.realtime.RealtimePublisher;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Chuyển trạng thái của Chặng máy (SM-02) do MachineRunService thực hiện theo thời gian và thao tác của khách:
 * hết hạn START, hết giờ lấy đồ, khách xác nhận "Đã lấy hết đồ".
 */
class LegLifecycleTest {

    static final Instant NOW = Instant.parse("2026-12-05T03:00:00Z");
    final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    final OrderRepository orders = mock(OrderRepository.class);
    final OrderLegRepository legs = mock(OrderLegRepository.class);
    final BookingSupport support = mock(BookingSupport.class);
    final BookingService booking = mock(BookingService.class);
    final OrderEventLog events = mock(OrderEventLog.class);
    final RealtimePublisher realtime = mock(RealtimePublisher.class);
    final MachineRunService runs = new MachineRunService(orders, legs, mock(MachineRepository.class), support, booking,
            mock(ActivationService.class), mock(ReassignmentService.class), mock(DeviceCommandService.class),
            mock(NotificationService.class), events, mock(AuditService.class), mock(com.laundry.store.StoreService.class),
            mock(ApplicationEventPublisher.class), realtime, clock);

    final Order o = new Order();
    final OrderLeg leg = new OrderLeg();

    LegLifecycleTest() {
        o.setCode("CCCCCC");
        o.setService(Order.Service.WASH);
        o.setStatus(Order.Status.IN_PROGRESS);
        leg.setOrderId(o.getId());
        leg.setLegNo(1);
        leg.setMachineType(Machine.Type.WASHER);
        leg.setMachineId(UUID.randomUUID());
        when(orders.lock(o.getId())).thenReturn(Optional.of(o));
        when(legs.lock(leg.getId())).thenReturn(Optional.of(leg));
        when(legs.findByOrderIdOrderByLegNo(o.getId())).thenReturn(List.of(leg));
    }

    /** TR-13: ACTIVATED quá hạn bấm START (3 phút) thì về SCHEDULED; còn hạn thì giữ ACTIVATED. */
    @Test
    void activatedLegReturnsToScheduledOnlyAfterTheStartWindow() {
        leg.setStatus(OrderLeg.Status.ACTIVATED);
        leg.setActivationExpiresAt(NOW.plusSeconds(1));
        runs.expireActivation(leg.getId());
        assertThat(leg.getStatus()).isEqualTo(OrderLeg.Status.ACTIVATED);

        leg.setActivationExpiresAt(NOW.minusSeconds(14));
        runs.expireActivation(leg.getId());
        assertThat(leg.getStatus()).as("chờ tin STARTED tới trễ").isEqualTo(OrderLeg.Status.ACTIVATED);

        leg.setActivationExpiresAt(NOW.minusSeconds(16));
        runs.expireActivation(leg.getId());
        assertThat(leg.getStatus()).isEqualTo(OrderLeg.Status.SCHEDULED);
    }

    /** L5-17: máy khóa lại vì chưa bấm START thì lượt mang dấu "đã khóa lại" tới khi mở lại; lượt chưa từng mở thì không. */
    @Test
    void aLegWhoseStartWindowPassedIsMarkedRelocked() {
        leg.setStatus(OrderLeg.Status.SCHEDULED);
        assertThat(leg.relocked(Order.Service.WASH)).isFalse();

        leg.setStatus(OrderLeg.Status.ACTIVATED);
        leg.setActivationExpiresAt(NOW.minusSeconds(16));
        assertThat(leg.relocked(Order.Service.WASH)).isFalse();
        runs.expireActivation(leg.getId());
        assertThat(leg.relocked(Order.Service.WASH)).isTrue();
        assertThat(leg.relocked(Order.Service.DRY)).isTrue();

        // Máy sấy của giặt + sấy tự mở lại; lượt chờ chạy lại sau sự cố có câu riêng.
        leg.setLegNo(2);
        assertThat(leg.relocked(Order.Service.WASH_DRY)).isFalse();
        leg.setLegNo(1);
        leg.setInterruptionReason("Máy lỗi");
        assertThat(leg.relocked(Order.Service.WASH)).isFalse();
    }

    /** TR-16: hết giờ lấy đồ thì chặng DONE, máy giữ phần dọn và nhân viên được nhắc kiểm tra lồng; đơn được xét hoàn tất. */
    @Test
    void unloadTimeoutFinishesTheLegAndAsksStaffToCheckTheDrum() {
        leg.setStatus(OrderLeg.Status.AWAITING_UNLOAD);
        MachineReservation r = new MachineReservation();
        r.setEndsAt(NOW.plusSeconds(300));
        when(support.reservation(leg)).thenReturn(r);

        runs.unloadTimedOut(leg.getId());

        assertThat(leg.getStatus()).isEqualTo(OrderLeg.Status.DONE);
        assertThat(leg.getDrumCheckDueAt()).isEqualTo(NOW.plusSeconds(300));
        verify(support, never()).release(any());
        verify(booking).completeIfDone(o);
    }

    /** TR-16 (khách xác nhận): "Đã lấy hết đồ" thì chặng DONE và nhả máy ngay. */
    @Test
    void customerConfirmingTheUnloadFinishesTheLegAndFreesTheMachine() {
        leg.setStatus(OrderLeg.Status.AWAITING_UNLOAD);
        assertThat(runs.unloadedByCustomer(o.getId())).isEqualTo(1);
        assertThat(leg.getStatus()).isEqualTo(OrderLeg.Status.DONE);
        verify(support).release(leg);
        verify(booking).completeIfDone(o);
    }

    /** FE-07: xác nhận "Đã lấy hết đồ" khi không còn máy nào chờ lấy đồ (ví dụ bấm lần hai) bị từ chối. */
    @Test
    void confirmingTheUnloadTwiceIsRejected() {
        leg.setStatus(OrderLeg.Status.DONE);
        assertThatThrownBy(() -> runs.unloadedByCustomer(o.getId()))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code()).isEqualTo(ErrorCode.ORDER_STATE);
        verify(booking, never()).completeIfDone(any());
    }
}
