package com.laundry.order;

import com.laundry.device.DeviceCommandService;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.machine.PriceProfileService;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import com.laundry.payment.PaymentService;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Máy sấy của đơn giặt + sấy mất kết nối, lượt vẫn giữ (Hạ-4): khách được báo một lần. Thông báo trùng dedupe key bị bỏ
 * qua ở bảng notifications (on conflict do nothing), event MACHINE_OFFLINE_HOLD chỉ ghi khi đơn chưa có.
 */
class OfflineHoldNoticeTest {

    final MachineRepository machines = mock(MachineRepository.class);
    final NotificationService notifications = mock(NotificationService.class);
    final OrderEventLog events = mock(OrderEventLog.class);
    final ReassignmentService reassignment = new ReassignmentService(mock(OrderRepository.class),
            mock(OrderLegRepository.class), machines, mock(BookingSupport.class), mock(BookingService.class),
            mock(ActivationService.class), notifications, mock(DeviceCommandService.class), events,
            mock(MachineSwitchRepository.class), mock(PaymentService.class),
            Clock.fixed(Instant.parse("2026-12-05T03:00:00Z"), ZoneOffset.UTC), mock(PriceProfileService.class),
            com.laundry.issue.TestRefunds.saying(""));

    @Test
    void announcingTwiceKeepsOneNoticeKeyAndOneEvent() {
        Machine dryer = new Machine();
        dryer.setCode("T-D1");
        when(machines.findById(dryer.getId())).thenReturn(Optional.of(dryer));
        Order o = new Order();
        o.setCode("SPC9MD");
        o.setService(Order.Service.WASH_DRY);
        o.setStatus(Order.Status.IN_PROGRESS);
        OrderLeg leg = new OrderLeg();
        leg.setOrderId(o.getId());
        leg.setLegNo(2);
        leg.setMachineId(dryer.getId());
        when(events.has(o.getId(), "MACHINE_OFFLINE_HOLD")).thenReturn(false, true);

        reassignment.announceOfflineHold(o, leg);
        reassignment.announceOfflineHold(o, leg);

        String key = "OFFLINE:2:" + dryer.getId();
        verify(notifications, times(2)).order(eq(o), eq(Notification.Type.MACHINE_REASSIGNED),
                eq("Máy T-D1 đang mất kết nối"),
                eq("Lượt sấy của đơn SPC9MD vẫn được giữ. Máy tự mở khi có mạng lại hoặc khi có máy sấy khác trống."),
                isNull(), eq(key));
        verify(events, times(1)).record(eq(o.getId()), eq("MACHINE_OFFLINE_HOLD"), any(), any(), any());
    }
}
