package com.laundry.assisted;

import com.laundry.device.DeviceCommandService;
import com.laundry.device.DeviceRepository;
import com.laundry.device.link.MqttProperties;
import com.laundry.issue.IssueReportRepository;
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
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** UAT N4: máy khách báo lỗi (chưa kiểm) vẫn chọn được ở bước Giặt nhưng xếp sau máy không bị báo. */
class LaundryFaultFlagOrderTest {
    @Test
    void reportedMachinesStayAvailableButMoveBehindTheOthers() {
        MachineRepository machines = mock(MachineRepository.class);
        LaundryMachineRunRepository runs = mock(LaundryMachineRunRepository.class);
        BookingSupport support = mock(BookingSupport.class);
        DeviceCommandService commands = mock(DeviceCommandService.class);
        OrderLegRepository legs = mock(OrderLegRepository.class);
        IssueReportRepository issues = mock(IssueReportRepository.class);
        ScheduleSnapshot snapshot = mock(ScheduleSnapshot.class);
        Machine w1 = washer("W-001"), w2 = washer("UAT-W2"), w3 = washer("W-003"), w4 = washer("W-004");
        // Máy đang lắp đặt không hiện, như trang Máy (VN-17); máy đang bảo trì vẫn hiện kèm lý do.
        Machine setup = washer("W-005"), repairing = washer("W-006");
        setup.setDeploymentStatus(Machine.DeploymentStatus.TEST_PASSED);
        repairing.setDeploymentStatus(Machine.DeploymentStatus.MAINTENANCE);
        when(machines.findByMachineTypeOrderByDisplayOrderAscCodeAsc(Machine.Type.WASHER)).thenReturn(List.of(w1, w2, w3, w4, setup, repairing));
        when(support.snapshot(anyCollection(), any(), any())).thenReturn(snapshot);
        when(snapshot.free(any(), any(), any(), any())).thenReturn(true);
        when(commands.isOnline(any())).thenReturn(true);
        when(runs.findByMachineIdInAndStatusIn(anyCollection(), any())).thenReturn(List.of());
        when(runs.findByOrderIdAndStatusIn(any(), any())).thenReturn(List.of());
        when(legs.machinesAwaitingDrumCheck(anyCollection())).thenReturn(List.of());
        when(issues.openMachineFaults(anyCollection())).thenReturn(Map.of(
                w1.getId(), new IssueReportRepository.OpenMachineFaults(1, Instant.parse("2026-12-16T01:00:00Z")),
                w2.getId(), new IssueReportRepository.OpenMachineFaults(3, Instant.parse("2026-12-16T01:05:00Z"))));
        LaundryMachineService service = new LaundryMachineService(runs, mock(LaundryJobRepository.class), mock(LaundryService.class),
                mock(OrderRepository.class), machines, mock(MachineReservationRepository.class), support, commands,
                mock(OrderEventLog.class), mock(RealtimePublisher.class), mock(MqttProperties.class), mock(DeviceRepository.class),
                mock(ObjectMapper.class), Clock.fixed(Instant.parse("2026-12-16T02:00:00Z"), ZoneOffset.UTC), legs, issues);

        List<LaundryMachineService.MachineOption> options = service.options(UUID.randomUUID(), LaundryJob.Step.WASHING);

        assertThat(options).extracting(LaundryMachineService.MachineOption::getCode)
                .containsExactly("W-003", "W-004", "W-006", "W-001", "UAT-W2");
        assertThat(options).extracting(LaundryMachineService.MachineOption::getOpenFaultReports).containsExactly(0, 0, 0, 1, 3);
        assertThat(options).filteredOn(o -> !o.getCode().equals("W-006")).allMatch(LaundryMachineService.MachineOption::isAvailable);
        assertThat(options.get(2).getUnavailableReason()).isEqualTo("Máy đang lỗi / bảo trì");
        assertThat(options.get(4).getUnavailableReason()).isNull();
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
