package com.laundry.order;

import com.laundry.device.DeviceCommandService;
import com.laundry.device.link.MqttProperties;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.machine.MachineReservation;
import com.laundry.notification.NotificationService;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Kích hoạt chặng (SM-01, SM-02): check-in hợp lệ gửi lệnh cho phép START tới máy, chặng sang ACTIVATED và đơn
 * CONFIRMED sang IN_PROGRESS; máy không dùng được hoặc mất kết nối thì không đổi trạng thái nào.
 */
class ActivationTransitionTest {

    static final Instant NOW = Instant.parse("2026-12-05T03:00:00Z");

    final DeviceCommandService commands = mock(DeviceCommandService.class);
    final MachineRepository machines = mock(MachineRepository.class);
    final BookingSupport support = mock(BookingSupport.class);
    final NotificationService notifications = mock(NotificationService.class);
    final ActivationService activation = new ActivationService(commands, machines, support, mock(OrderEventLog.class),
            notifications, mock(MqttProperties.class), Clock.fixed(NOW, ZoneOffset.UTC));

    final Machine washer = new Machine();
    final Order o = new Order();
    final OrderLeg leg = new OrderLeg();

    ActivationTransitionTest() {
        washer.setCode("W01");
        washer.setMachineType(Machine.Type.WASHER);
        washer.setDeploymentStatus(Machine.DeploymentStatus.ACTIVE);
        o.setCode("EEEEEE");
        o.setService(Order.Service.WASH);
        o.setStatus(Order.Status.CONFIRMED);
        leg.setOrderId(o.getId());
        leg.setLegNo(1);
        leg.setMachineId(washer.getId());
        leg.setMachineType(Machine.Type.WASHER);
        leg.setCycleMinutes(30);
        leg.setStatus(OrderLeg.Status.SCHEDULED);
        MachineReservation r = new MachineReservation();
        r.setStartsAt(NOW.minusSeconds(60));
        r.setEndsAt(NOW.plusSeconds(3600));
        when(machines.findById(washer.getId())).thenReturn(Optional.of(washer));
        when(support.reservation(leg)).thenReturn(r);
    }

    /** TR-12 và TR-03: lệnh cho phép START tới được máy thì chặng ACTIVATED (hạn 3 phút), đơn sang IN_PROGRESS. */
    @Test
    void sentAuthorizationActivatesTheLegAndStartsTheOrder() {
        when(commands.trySend(any(), any())).thenReturn(true);
        ActivationService.Result r = activation.activate(o, leg, com.laundry.device.DeviceCommand.Source.KIOSK, null, null, 3);
        assertThat(r.isOk()).isTrue();
        assertThat(leg.getStatus()).isEqualTo(OrderLeg.Status.ACTIVATED);
        assertThat(leg.getActivationExpiresAt()).isEqualTo(NOW.plusSeconds(180));
        assertThat(leg.getActivationCount()).isEqualTo(1);
        assertThat(o.getStatus()).isEqualTo(Order.Status.IN_PROGRESS);
        assertThat(o.getCheckedInAt()).isEqualTo(NOW);
        // UAT CU2-11: báo check-in một lần; kích hoạt lại (khách chưa kịp bấm START) không báo thêm.
        activation.activate(o, leg, com.laundry.device.DeviceCommand.Source.KIOSK, null, null, 3);
        verify(notifications).checkedIn(o, "W01", NOW.plusSeconds(180));
    }

    /** Máy mất kết nối: lệnh không gửi được, chặng vẫn SCHEDULED và đơn vẫn CONFIRMED. */
    @Test
    void offlineMachineLeavesTheLegScheduled() {
        when(commands.trySend(any(), any())).thenReturn(false);
        ActivationService.Result r = activation.activate(o, leg, com.laundry.device.DeviceCommand.Source.KIOSK, null, null, 3);
        assertThat(r.isOk()).isFalse();
        assertThat(r.getProblem()).contains("mất kết nối");
        assertThat(leg.getStatus()).isEqualTo(OrderLeg.Status.SCHEDULED);
        assertThat(o.getStatus()).isEqualTo(Order.Status.CONFIRMED);
        verify(notifications, never()).checkedIn(any(), any(), any());
    }

    /** Máy chưa đưa vào hoạt động (đang chờ tự kiểm tra) không được kích hoạt, không gửi lệnh nào. */
    @Test
    void machineNotInServiceIsNotActivated() {
        washer.setDeploymentStatus(Machine.DeploymentStatus.TESTING);
        ActivationService.Result r = activation.activate(o, leg, com.laundry.device.DeviceCommand.Source.KIOSK, null, null, 3);
        assertThat(r.isOk()).isFalse();
        assertThat(leg.getStatus()).isEqualTo(OrderLeg.Status.SCHEDULED);
        verify(commands, never()).trySend(any(), any());
    }
}
