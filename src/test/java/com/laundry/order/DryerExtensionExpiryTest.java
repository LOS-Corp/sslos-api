package com.laundry.order;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceCommandService;
import com.laundry.machine.DryerTimePack;
import com.laundry.machine.DryerTimePackRepository;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineReservation;
import com.laundry.notification.NotificationService;
import com.laundry.payment.PaymentIntent;
import com.laundry.payment.PaymentService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Mua thêm phút sấy (UAT KIO-16): phiếu thu không sống lâu hơn máy sấy (hạn = min(5 phút, giờ xong dự kiến), còn dưới
 * 60 s thì thôi bán), và máy dừng thì phiếu đang chờ trả hết hiệu lực.
 */
class DryerExtensionExpiryTest {

    static final Instant NOW = Instant.parse("2026-12-17T03:00:00Z");

    final DryerExtensionRepository extensions = mock(DryerExtensionRepository.class);
    final DryerTimePackRepository packs = mock(DryerTimePackRepository.class);
    final OrderRepository orders = mock(OrderRepository.class);
    final OrderLegRepository legs = mock(OrderLegRepository.class);
    final BookingSupport support = mock(BookingSupport.class);
    final PaymentService payments = mock(PaymentService.class);
    final OrderEventLog events = mock(OrderEventLog.class);
    final DryerExtensionService service = new DryerExtensionService(extensions, packs, orders, legs, support, payments,
            mock(NotificationService.class), mock(DeviceCommandService.class), mock(MachineRunService.class), events,
            Clock.fixed(NOW, ZoneOffset.UTC));

    final Order o = new Order();
    final OrderLeg leg = new OrderLeg();
    final DryerTimePack pack = new DryerTimePack();

    DryerExtensionExpiryTest() {
        UUID dryerId = UUID.randomUUID();
        o.setCode("DRYEXT");
        o.setService(Order.Service.DRY);
        o.setStatus(Order.Status.IN_PROGRESS);
        leg.setOrderId(o.getId());
        leg.setLegNo(1);
        leg.setMachineId(dryerId);
        leg.setMachineType(Machine.Type.DRYER);
        leg.setStatus(OrderLeg.Status.RUNNING);
        leg.setStartedAt(NOW.minusSeconds(1200));
        pack.setMachineId(dryerId);
        pack.setMinutes(10);
        pack.setPriceVnd(10_000);
        MachineReservation r = new MachineReservation();
        r.setStartsAt(NOW.minusSeconds(1200));
        r.setEndsAt(NOW.plusSeconds(1800));
        when(orders.lock(o.getId())).thenReturn(Optional.of(o));
        when(legs.lockByOrderAndLegNo(o.getId(), 1)).thenReturn(Optional.of(leg));
        when(packs.findById(pack.getId())).thenReturn(Optional.of(pack));
        when(extensions.findByOrderLegIdOrderByCreatedAt(leg.getId())).thenReturn(List.of());
        when(support.policy(o)).thenReturn(new OrderPolicy(10, 3, 15, 5, 5, 10, 20, 1000, 60, 30));
        when(support.reservation(leg)).thenReturn(r);
        when(support.tryResize(any(), any(), any())).thenReturn(true);
        when(payments.create(any(), any(), anyLong(), anyBoolean(), any())).thenReturn(new PaymentIntent());
    }

    private Instant purchaseExpiry() {
        service.purchase(o.getId(), 1, pack.getId(), false, null);
        ArgumentCaptor<Instant> expires = ArgumentCaptor.forClass(Instant.class);
        verify(payments).create(eq(o), eq(PaymentIntent.Purpose.DRYER_EXTENSION), eq(10_000L), eq(false),
                expires.capture());
        return expires.getValue();
    }

    /** KIO-18: lượt được khóa thẳng theo đơn + số lượt, không đọc thường rồi mới khóa. */
    @Test
    void purchaseLocksTheLegDirectly() {
        leg.setExpectedEndAt(NOW.plusSeconds(1200));
        purchaseExpiry();
        verify(legs).lockByOrderAndLegNo(o.getId(), 1);
        verify(legs, never()).findByOrderIdOrderByLegNo(any());
        verify(legs, never()).lock(any());
    }

    /** Số lượt không có trong đơn: vẫn báo không tìm thấy "chặng". */
    @Test
    void unknownLegNoIsNotFound() {
        assertThatThrownBy(() -> service.purchase(o.getId(), 2, pack.getId(), false, null))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("chặng");
        verify(payments, never()).create(any(), any(), anyLong(), anyBoolean(), any());
    }

    /** (a) Máy còn 30 s: không bán thêm, không giữ thêm giờ máy, không tạo phiếu. */
    @Test
    void almostDoneDryerRefusesExtension() {
        leg.setExpectedEndAt(NOW.plusSeconds(30));
        assertThatThrownBy(() -> service.purchase(o.getId(), 1, pack.getId(), false, null))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("Máy sấy sắp xong")
                .satisfies(e -> assertThat(((BusinessException) e).code()).isEqualTo(ErrorCode.ORDER_STATE));
        verify(support, never()).tryResize(any(), any(), any());
        verify(extensions, never()).saveAndFlush(any());
        verify(payments, never()).create(any(), any(), anyLong(), anyBoolean(), any());
    }

    /** (b) Máy còn 3 phút: phiếu hết hạn đúng lúc máy dự kiến xong. */
    @Test
    void expiryFollowsTheMachineWhenItEndsFirst() {
        leg.setExpectedEndAt(NOW.plusSeconds(180));
        assertThat(purchaseExpiry()).isEqualTo(NOW.plusSeconds(180));
    }

    /** (c) Máy còn 20 phút: hạn giữ chỗ thường 5 phút. */
    @Test
    void longRunKeepsTheUsualHold() {
        leg.setExpectedEndAt(NOW.plusSeconds(1200));
        assertThat(purchaseExpiry()).isEqualTo(NOW.plusSeconds(300));
    }

    /** (d) Chưa biết giờ xong: hạn 5 phút như cũ. */
    @Test
    void unknownEndKeepsTheUsualHold() {
        leg.setExpectedEndAt(null);
        assertThat(purchaseExpiry()).isEqualTo(NOW.plusSeconds(300));
    }

    /** Lượt đã xong: vẫn báo "chỉ mua khi đang chạy" (guard cũ đứng trước). */
    @Test
    void finishedLegKeepsTheOldMessage() {
        leg.setStatus(OrderLeg.Status.AWAITING_UNLOAD);
        leg.setExpectedEndAt(NOW.minusSeconds(10));
        assertThatThrownBy(() -> service.purchase(o.getId(), 1, pack.getId(), false, null))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("Chỉ mua thêm phút khi máy sấy đang chạy");
    }

    /** (e) Máy dừng: lần mua đang chờ trả thành EXPIRED, phiếu DRYER_EXTENSION bị hủy; lần đã trả / đã cộng giữ nguyên. */
    @Test
    void closingExpiresOnlyPendingPurchases() {
        DryerExtension pending = extension(DryerExtension.Status.PENDING_PAYMENT);
        DryerExtension paid = extension(DryerExtension.Status.PAID);
        DryerExtension applied = extension(DryerExtension.Status.APPLIED);
        when(extensions.findByOrderLegIdOrderByCreatedAt(leg.getId())).thenReturn(List.of(pending, paid, applied));
        leg.setStatus(OrderLeg.Status.AWAITING_UNLOAD);

        service.onRunEnded(new MachineRunService.RunEnded(o, leg));

        assertThat(pending.getStatus()).isEqualTo(DryerExtension.Status.EXPIRED);
        assertThat(paid.getStatus()).isEqualTo(DryerExtension.Status.PAID);
        assertThat(applied.getStatus()).isEqualTo(DryerExtension.Status.APPLIED);
        verify(payments).cancelPending(o.getId(), PaymentIntent.Purpose.DRYER_EXTENSION);
        verify(payments, never()).cancelPending(o.getId());
        verify(events).record(eq(o.getId()), eq("DRYER_EXTENSION_EXPIRED"), any(), any(), any());
        verify(support, never()).tryResize(any(), any(), any());   // không trả giờ máy (G19)
    }

    /** Không có lần mua nào đang chờ: không hủy phiếu nào. */
    @Test
    void closingWithoutPendingPurchaseTouchesNoIntent() {
        when(extensions.findByOrderLegIdOrderByCreatedAt(leg.getId()))
                .thenReturn(List.of(extension(DryerExtension.Status.APPLIED)));
        service.closePendingOnFinish(o, leg);
        verify(payments, never()).cancelPending(any(), any());
        verify(events, never()).record(any(), anyString(), any(), any(), any());
    }

    private DryerExtension extension(DryerExtension.Status status) {
        DryerExtension e = new DryerExtension();
        e.setOrderLegId(leg.getId());
        e.setMinutes(10);
        e.setStatus(status);
        return e;
    }
}
