package com.laundry.assisted;

import com.laundry.device.DeviceCommandService;
import com.laundry.device.DeviceRepository;
import com.laundry.device.link.MqttProperties;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.machine.MachineReservationRepository;
import com.laundry.order.BookingSupport;
import com.laundry.order.OrderEventLog;
import com.laundry.order.OrderLegRepository;
import com.laundry.order.OrderRepository;
import com.laundry.order.ScheduleSnapshot;
import com.laundry.realtime.RealtimePublisher;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** UAT A3d: giặt hộ từng chọn sẵn W-004 khi lồng còn đồ của đơn trước chưa được nhân viên xem. */
class LaundryDrumCheckGateTest {
    @Test
    void machinesWithAnUncheckedDrumAreNotOffered() {
        MachineRepository machines = mock(MachineRepository.class);
        LaundryMachineRunRepository runs = mock(LaundryMachineRunRepository.class);
        BookingSupport support = mock(BookingSupport.class);
        DeviceCommandService commands = mock(DeviceCommandService.class);
        OrderLegRepository legs = mock(OrderLegRepository.class);
        ScheduleSnapshot snapshot = mock(ScheduleSnapshot.class);
        Machine w4 = washer("W-004");
        Machine w2 = washer("W-2");
        when(machines.findByMachineTypeOrderByDisplayOrderAscCodeAsc(Machine.Type.WASHER)).thenReturn(List.of(w4, w2));
        when(support.snapshot(anyCollection(), any(), any())).thenReturn(snapshot);
        when(snapshot.free(any(), any(), any(), any())).thenReturn(true);
        when(commands.isOnline(any())).thenReturn(true);
        when(runs.findByMachineIdInAndStatusIn(anyCollection(), any())).thenReturn(List.of());
        when(runs.findByOrderIdAndStatusIn(any(), any())).thenReturn(List.of());
        when(legs.machinesAwaitingDrumCheck(anyCollection())).thenReturn(List.of(w4.getId()));
        LaundryMachineService service = new LaundryMachineService(runs, mock(LaundryJobRepository.class), mock(LaundryService.class),
                mock(OrderRepository.class), machines, mock(MachineReservationRepository.class), support, commands,
                mock(OrderEventLog.class), mock(RealtimePublisher.class), mock(MqttProperties.class), mock(DeviceRepository.class),
                mock(ObjectMapper.class), Clock.fixed(Instant.parse("2026-12-10T01:15:00Z"), ZoneOffset.UTC), legs,
                mock(com.laundry.issue.IssueReportRepository.class));

        List<LaundryMachineService.MachineOption> options = service.options(UUID.randomUUID(), LaundryJob.Step.WASHING);

        assertThat(options).extracting(LaundryMachineService.MachineOption::getCode).containsExactly("W-004", "W-2");
        assertThat(options.get(0).isAvailable()).isFalse();
        assertThat(options.get(0).getUnavailableReason()).isEqualTo(LaundryMachineService.DRUM_UNCHECKED);
        assertThat(options.get(1).isAvailable()).isTrue();
    }

    private static Machine washer(String code) {
        Machine m = new Machine();
        m.setCode(code);
        m.setMachineType(Machine.Type.WASHER);
        m.setAdminStatus(Machine.AdminStatus.ACTIVE);
        m.setDeploymentStatus(Machine.DeploymentStatus.ACTIVE);
        m.setCycleMinutes(30);
        return m;
    }
}
