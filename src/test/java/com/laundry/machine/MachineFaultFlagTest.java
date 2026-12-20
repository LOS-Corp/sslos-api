package com.laundry.machine;

import com.laundry.audit.AuditService;
import com.laundry.issue.IssueReportRepository;
import com.laundry.realtime.RealtimePublisher;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** UAT N4: danh sách / chi tiết máy cho nhân viên, chủ kèm số yêu cầu "Máy lỗi" còn mở; danh sách cho khách thì không. */
class MachineFaultFlagTest {

    private final MachineRepository machines = mock(MachineRepository.class);
    private final PriceProfileRepository profiles = mock(PriceProfileRepository.class);
    private final MachineStatusResolver resolver = mock(MachineStatusResolver.class);
    private final IssueReportRepository issues = mock(IssueReportRepository.class);
    private final MachineService service = new MachineService(machines, profiles, mock(DryerTimePackRepository.class),
            mock(MachineReservationRepository.class), resolver, issues, mock(AuditService.class),
            mock(ApplicationEventPublisher.class), mock(JdbcTemplate.class), mock(RealtimePublisher.class),
            mock(EquipmentUsage.class), Clock.systemUTC(),
            mock(com.laundry.notification.NotificationService.class), TestPricing.flat());
    private final Machine w1 = washer("W-001"), w2 = washer("UAT-W2");
    private final Instant last = Instant.parse("2026-12-16T03:20:00Z");

    MachineFaultFlagTest() {
        when(machines.listInService()).thenReturn(List.of(w1, w2));
        when(profiles.findAll()).thenReturn(List.of());
        MachineStatusResolver.Live ready = new MachineStatusResolver.Live(MachineStatusResolver.DisplayStatus.READY, true,
                "ESP-1", null, null);
        when(resolver.resolve(anyCollection())).thenReturn(Map.of(w1.getId(), ready, w2.getId(), ready));
        when(resolver.resolve(w2)).thenReturn(ready);
        when(issues.openMachineFaults(anyCollection()))
                .thenReturn(Map.of(w2.getId(), new IssueReportRepository.OpenMachineFaults(2, last)));
    }

    @Test
    void staffListCarriesOpenFaultReports() {
        List<MachineDtos.MachineView> out = service.list(false);
        assertThat(out).extracting(MachineDtos.MachineView::getOpenFaultReports).containsExactly(0, 2);
        assertThat(out.get(0).getLastFaultReportedAt()).isNull();
        assertThat(out.get(1).getLastFaultReportedAt()).isEqualTo(last);
        assertThat(out.get(1).getCode()).isEqualTo("UAT-W2");
        verify(issues).openMachineFaults(List.of(w1.getId(), w2.getId()));
    }

    @Test
    void machineDetailCarriesOpenFaultReports() {
        when(machines.findById(w2.getId())).thenReturn(Optional.of(w2));
        MachineDtos.MachineView v = service.view(w2.getId());
        assertThat(v.getOpenFaultReports()).isEqualTo(2);
        assertThat(v.getLastFaultReportedAt()).isEqualTo(last);
    }

    @Test
    void customerListNeverShowsFaultReports() {
        List<MachineDtos.MachineView> out = service.listPublic();
        assertThat(out).extracting(MachineDtos.MachineView::getOpenFaultReports).containsExactly(0, 0);
        verify(issues, never()).openMachineFaults(anyCollection());
    }

    private static Machine washer(String code) {
        Machine m = new Machine();
        m.setCode(code);
        m.setDisplayName(code);
        m.setMachineType(Machine.Type.WASHER);
        m.setAdminStatus(Machine.AdminStatus.ACTIVE);
        m.setDeploymentStatus(Machine.DeploymentStatus.ACTIVE);
        m.setCapacityKg(BigDecimal.TEN);
        m.setCycleMinutes(40);
        return m;
    }
}
