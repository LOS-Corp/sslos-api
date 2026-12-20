package com.laundry.machine;

import com.laundry.audit.AuditService;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.issue.IssueReportRepository;
import com.laundry.realtime.RealtimePublisher;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** V7 (OWN-15): hộp "Sửa thông số" mở từ bản cũ thì bị từ chối, không ghi đè thay đổi của tab khác. */
class MachineStaleEditTest {

    private final MachineRepository machines = mock(MachineRepository.class);
    private final MachineStatusResolver resolver = mock(MachineStatusResolver.class);
    private final IssueReportRepository issues = mock(IssueReportRepository.class);
    private final MachineService service = new MachineService(machines, mock(PriceProfileRepository.class),
            mock(DryerTimePackRepository.class), mock(MachineReservationRepository.class), resolver, issues,
            mock(AuditService.class), mock(ApplicationEventPublisher.class), mock(JdbcTemplate.class),
            mock(RealtimePublisher.class), mock(EquipmentUsage.class), Clock.systemUTC(),
            mock(com.laundry.notification.NotificationService.class), TestPricing.flat());
    private final Machine m = washer();

    MachineStaleEditTest() {
        when(machines.findById(m.getId())).thenReturn(Optional.of(m));
        when(resolver.resolve(m)).thenReturn(new MachineStatusResolver.Live(MachineStatusResolver.DisplayStatus.READY,
                true, "ESP-1", null, null));
        when(issues.openMachineFaults(anyCollection())).thenReturn(Map.of());
    }

    @Test
    void staleExpectedVersionIsRejectedAndNothingChanges() {
        MachineDtos.UpdateMachine body = new MachineDtos.UpdateMachine("Máy mới", null, null, null, null,
                "Đổi tên", 2L);
        assertThatThrownBy(() -> service.update(m.getId(), body))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).code()).isEqualTo(ErrorCode.CONFLICT))
                .hasMessage("Dữ liệu vừa được người khác sửa. Tải lại rồi sửa tiếp.");
        assertThat(m.getDisplayName()).isEqualTo("W-001");
    }

    @Test
    void matchingExpectedVersionUpdatesAndViewCarriesVersion() {
        MachineDtos.MachineView v = service.update(m.getId(), new MachineDtos.UpdateMachine("Máy mới", null, null,
                null, null, "Đổi tên", 3L));
        assertThat(m.getDisplayName()).isEqualTo("Máy mới");
        assertThat(v.getVersion()).isEqualTo(3L);
    }

    @Test
    void missingExpectedVersionKeepsOldClientsWorking() {
        service.update(m.getId(), new MachineDtos.UpdateMachine(null, new BigDecimal("11"), null, null, null,
                "Đổi tải", null));
        assertThat(m.getCapacityKg()).isEqualByComparingTo("11");
    }

    private static Machine washer() {
        Machine m = new Machine();
        m.setCode("W-001");
        m.setDisplayName("W-001");
        m.setMachineType(Machine.Type.WASHER);
        m.setAdminStatus(Machine.AdminStatus.ACTIVE);
        m.setDeploymentStatus(Machine.DeploymentStatus.ACTIVE);
        m.setCapacityKg(BigDecimal.TEN);
        m.setCycleMinutes(40);
        m.setVersion(3L);
        return m;
    }
}
