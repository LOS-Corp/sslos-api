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
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * H7: danh sách máy cho khách (và quản lý) giữ {@code priceVnd} là giá gốc, kèm {@code priceNowVnd} là giá đang áp lúc
 * trả lời và {@code priceLabel} là nhãn khung giờ.
 */
class MachineNowPriceTest {

    /** 10:00 giờ Việt Nam. */
    static final Instant NOW = Instant.parse("2026-12-05T03:00:00Z");

    private final UUID offPeak = UUID.randomUUID();
    private final MachineRepository machines = mock(MachineRepository.class);
    private final PriceProfileRepository profiles = mock(PriceProfileRepository.class);
    private final MachineStatusResolver resolver = mock(MachineStatusResolver.class);
    private final MachineService service = new MachineService(machines, profiles, mock(DryerTimePackRepository.class),
            mock(MachineReservationRepository.class), resolver, mock(IssueReportRepository.class), mock(AuditService.class),
            mock(ApplicationEventPublisher.class), mock(JdbcTemplate.class), mock(RealtimePublisher.class),
            mock(EquipmentUsage.class), Clock.fixed(NOW, ZoneOffset.UTC),
            mock(com.laundry.notification.NotificationService.class),
            TestPricing.with(List.of(TestPricing.slot(offPeak, null, "08:00", "12:00", 50, "Thấp điểm")),
                    "Asia/Ho_Chi_Minh"));
    /** Gắn bảng giá có khung phủ lúc này. */
    private final Machine discounted = washer("W-001", 40_000L, offPeak);
    /** Không gắn bảng giá: giá gốc. */
    private final Machine plain = washer("W-002", 30_000L, null);
    /** Chưa đặt giá. */
    private final Machine unpriced = washer("W-003", null, offPeak);

    MachineNowPriceTest() {
        when(machines.listInService()).thenReturn(List.of(discounted, plain, unpriced));
        when(profiles.findAll()).thenReturn(List.of());
        MachineStatusResolver.Live ready = new MachineStatusResolver.Live(MachineStatusResolver.DisplayStatus.READY, true,
                "ESP-1", null, null);
        when(resolver.resolve(anyCollection()))
                .thenReturn(Map.of(discounted.getId(), ready, plain.getId(), ready, unpriced.getId(), ready));
        when(resolver.resolve(discounted)).thenReturn(ready);
    }

    @Test
    void publicListCarriesTheCurrentPriceNextToTheListPrice() {
        List<MachineDtos.MachineView> out = service.listPublic();

        MachineDtos.MachineView d = out.get(0);
        assertThat(d.getPriceVnd()).isEqualTo(40_000L);
        assertThat(d.getPriceNowVnd()).isEqualTo(20_000L);
        assertThat(d.getPriceLabel()).isEqualTo("Thấp điểm");

        MachineDtos.MachineView p = out.get(1);
        assertThat(p.getPriceVnd()).isEqualTo(30_000L);
        assertThat(p.getPriceNowVnd()).isEqualTo(30_000L);
        assertThat(p.getPriceLabel()).isNull();

        MachineDtos.MachineView u = out.get(2);
        assertThat(u.getPriceVnd()).isNull();
        assertThat(u.getPriceNowVnd()).isNull();
        assertThat(u.getPriceLabel()).isNull();
    }

    @Test
    void machineDetailCarriesTheCurrentPriceToo() {
        when(machines.findById(discounted.getId())).thenReturn(Optional.of(discounted));
        MachineDtos.MachineView v = service.view(discounted.getId());
        assertThat(v.getPriceVnd()).isEqualTo(40_000L);
        assertThat(v.getPriceNowVnd()).isEqualTo(20_000L);
        assertThat(v.getPriceLabel()).isEqualTo("Thấp điểm");
    }

    private static Machine washer(String code, Long price, UUID profile) {
        Machine m = new Machine();
        m.setCode(code);
        m.setDisplayName(code);
        m.setMachineType(Machine.Type.WASHER);
        m.setAdminStatus(Machine.AdminStatus.ACTIVE);
        m.setDeploymentStatus(Machine.DeploymentStatus.ACTIVE);
        m.setCapacityKg(BigDecimal.TEN);
        m.setCycleMinutes(40);
        m.setPriceVnd(price);
        m.setPriceProfileId(profile);
        return m;
    }
}
