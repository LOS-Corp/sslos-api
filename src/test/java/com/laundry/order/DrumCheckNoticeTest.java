package com.laundry.order;

import com.laundry.audit.AuditService;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** UAT A3c: nhân viên báo lồng trống thì khách được báo; lấy đồ bỏ quên ra thì không báo trùng. */
class DrumCheckNoticeTest {
    private final OrderLegRepository legs = mock(OrderLegRepository.class);
    private final OrderRepository orders = mock(OrderRepository.class);
    private final MachineRepository machines = mock(MachineRepository.class);
    private final NotificationService notifications = mock(NotificationService.class);
    private final OrderEventLog events = mock(OrderEventLog.class);
    private final DrumCheckService service = new DrumCheckService(legs, orders, machines, mock(BookingSupport.class), events,
            mock(AuditService.class), notifications, mock(JdbcTemplate.class), mock(com.laundry.realtime.RealtimePublisher.class), Clock.fixed(Instant.parse("2026-12-10T01:44:25Z"), ZoneOffset.UTC));
    private final UUID machineId = UUID.randomUUID();
    private final Order order = new Order();

    DrumCheckNoticeTest() {
        Machine m = new Machine();
        m.setCode("W-004");
        when(machines.findById(machineId)).thenReturn(Optional.of(m));
        order.setId(UUID.randomUUID());
        order.setCode("9MMWSW");
        OrderLeg leg = new OrderLeg();
        leg.setOrderId(order.getId());
        when(legs.lockDrumChecks(machineId)).thenReturn(List.of(leg));
        when(orders.findById(order.getId())).thenReturn(Optional.of(order));
    }

    @Test
    void staffConfirmingAnEmptyDrumTellsTheCustomer() {
        assertThat(service.confirmEmpty(machineId)).isEqualTo(1);
        verify(events).record(eq(order.getId()), eq("DRUM_CHECKED"), any(), any(), argThat(d -> "EMPTY".equals(d.get("result"))));
        verify(notifications).order(eq(order), eq(Notification.Type.UNLOAD_OVERDUE), eq("Lồng máy W-004 đã được kiểm tra"),
                argThat(body -> body.contains("9MMWSW") && body.contains("không còn đồ của bạn")), any(), any());
    }

    @Test
    void takingOutAFoundItemDoesNotSendASecondNotice() {
        assertThat(service.resolvedByFoundItem(machineId)).isEqualTo(1);
        verify(notifications, never()).order(any(), any(), anyString(), anyString(), any(), any());
    }
}
