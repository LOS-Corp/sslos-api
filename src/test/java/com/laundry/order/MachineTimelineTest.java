package com.laundry.order;

import com.laundry.common.error.BusinessException;
import com.laundry.device.DeviceCommandService;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.store.StoreCalendar;
import com.laundry.store.StoreDtos;
import com.laundry.store.StoreHour;
import com.laundry.store.StoreService;
import com.laundry.store.StoreSettings;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Lịch một ngày của một máy: mốc nào ghi "đặt được" thì tạo đơn được, mốc còn lại nói rõ vì sao. */
class MachineTimelineTest {

    static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");
    static final LocalDate DAY = LocalDate.of(2026, 12, 10);
    /** 10:05 ngày 10/12 giờ cửa hàng, mở cửa 08:00 - 22:00. */
    static final Instant NOW = Instant.parse("2026-12-10T03:05:00Z");

    final Machine w1 = machine("W-1", Machine.Type.WASHER);
    final Machine w2 = machine("W-2", Machine.Type.WASHER);
    final Machine dryer = machine("D-1", Machine.Type.DRYER);
    final StoreSettings settings = new StoreSettings();
    final List<ScheduleSnapshot.Busy> busy = new ArrayList<>();
    final List<StoreCalendar.Closure> closures = new ArrayList<>();
    Set<UUID> offline = Set.of();
    boolean ready = true;

    MachineTimelineTest() {
        settings.setMaxAdvanceBookingHours(72);
        settings.setAdvanceQuotaPercent(100);
        settings.setWashEnabled(true);
        settings.setDryEnabled(true);
    }

    static Machine machine(String code, Machine.Type type) {
        Machine m = new Machine();
        m.setCode(code);
        m.setMachineType(type);
        m.setDeploymentStatus(Machine.DeploymentStatus.ACTIVE);
        m.setPriceVnd(30_000L);
        m.setCapacityKg(new BigDecimal("8"));
        m.setCycleMinutes(30);
        return m;
    }

    static Instant at(LocalDate day, int hour, int minute) {
        return day.atTime(hour, minute).atZone(VN).toInstant();
    }

    AvailabilityService service() {
        List<StoreHour> hours = new ArrayList<>();
        for (int d = 1; d <= 7; d++) {
            StoreHour h = new StoreHour();
            h.setKind(StoreHour.Kind.OPEN);
            h.setDayOfWeek(d);
            h.setOpensAt(LocalTime.of(8, 0));
            h.setClosesAt(LocalTime.of(22, 0));
            hours.add(h);
        }
        MachineRepository machines = mock(MachineRepository.class);
        when(machines.listInService()).thenReturn(List.of(w1, w2, dryer));
        StoreService store = mock(StoreService.class);
        when(store.settings()).thenReturn(settings);
        when(store.calendar()).thenReturn(new StoreCalendar(VN, hours, closures));
        when(store.readiness()).thenReturn(new StoreDtos.Readiness(ready, List.of()));
        BookingSupport support = mock(BookingSupport.class);
        when(support.snapshot(anyCollection(), any(), any())).thenReturn(new ScheduleSnapshot(busy));
        DeviceCommandService devices = mock(DeviceCommandService.class);
        when(devices.offlineMachines(anyCollection(), any())).thenReturn(offline);
        return new AvailabilityService(machines, store, support, devices, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    void book(Machine m, Instant from, Instant to) {
        busy.add(new ScheduleSnapshot.Busy(UUID.randomUUID(), m.getId(), from, to, UUID.randomUUID(), true));
    }

    static AvailabilityService.MachineMark mark(AvailabilityService.MachineTimeline t, Instant start) {
        return t.getMarks().stream().filter(m -> m.getStart().equals(start)).findFirst().get();
    }

    @Test
    void startsAtTheNextQuarterAndMarksAnotherBookingAndTheClosingTime() {
        book(w1, at(DAY, 14, 0), at(DAY, 15, 0));

        AvailabilityService.MachineTimeline t = service().machineTimeline(w1.getId(), DAY);

        assertThat(t.getMessage()).isNull();
        assertThat(t.getPriceVnd()).isEqualTo(30_000L);
        assertThat(t.getMarks().get(0).getStart()).isEqualTo(at(DAY, 10, 15));
        assertThat(mark(t, at(DAY, 10, 15)).isAvailable()).isTrue();
        // Lượt mới chưa xong trước 14:00 cũng không đặt được, không chỉ mốc nằm trong lượt cũ.
        assertThat(mark(t, at(DAY, 13, 45)).getReason()).isEqualTo("Máy đã có lượt");
        assertThat(mark(t, at(DAY, 14, 30)).getReason()).isEqualTo("Máy đã có lượt");
        assertThat(mark(t, at(DAY, 15, 0)).isAvailable()).isTrue();
        assertThat(mark(t, at(DAY, 21, 45)).getReason()).contains("giờ đóng");
    }

    @Test
    void everyMarkAgreesWithTheCheckUsedWhenBooking() {
        settings.setAdvanceQuotaPercent(50);
        settings.setMaxAdvanceBookingHours(30);
        book(w1, at(DAY, 12, 0), at(DAY, 13, 0));
        book(w2, at(DAY, 16, 0), at(DAY, 17, 0));
        closures.add(new StoreCalendar.Closure(at(DAY, 18, 0), at(DAY, 19, 0)));
        AvailabilityService service = service();

        for (LocalDate day : List.of(DAY, DAY.plusDays(1))) {
            List<AvailabilityService.MachineMark> marks = service.machineTimeline(w1.getId(), day).getMarks();
            assertThat(marks).isNotEmpty();
            for (AvailabilityService.MachineMark m : marks) {
                AvailabilityService.Option o = service.advance(Order.Service.WASH, m.getStart(), null, null).getWashers()
                        .stream().filter(x -> x.getMachineId().equals(w1.getId())).findFirst().get();
                assertThat(m.isAvailable()).as(m.getStart().toString()).isEqualTo(o.isAvailable());
                assertThat(m.getReason()).isEqualTo(o.getReason());
            }
        }
        // Máy kia đã dùng hết hạn mức đặt trước (50% của 2 máy).
        assertThat(mark(service.machineTimeline(w1.getId(), DAY), at(DAY, 16, 0)).getReason()).contains("hết chỗ đặt trước");
        assertThat(mark(service.machineTimeline(w1.getId(), DAY.plusDays(1)), at(DAY.plusDays(1), 20, 0)).getReason())
                .isEqualTo("Chỉ đặt trước tối đa 30 giờ");
    }

    @Test
    void offlineMachineIsShownButNotBookable() {
        offline = Set.of(w1.getId());
        assertThat(service().machineTimeline(w1.getId(), DAY).getMarks())
                .allSatisfy(m -> assertThat(m.getReason()).isEqualTo("Máy đang mất kết nối"));
        assertThat(service().machineTimeline(w2.getId(), DAY).getMarks().get(0).isAvailable()).isTrue();
    }

    @Test
    void saysWhyAWholeDayHasNothingToBook() {
        settings.setWashEnabled(false);
        AvailabilityService.MachineTimeline off = service().machineTimeline(w1.getId(), DAY);
        assertThat(off.getMessage()).isEqualTo("Cửa hàng đang tạm ngừng nhận đặt giặt");
        assertThat(off.getMarks()).isEmpty();
        assertThat(service().machineTimeline(dryer.getId(), DAY).getMessage()).isNull();

        assertThat(service().machineTimeline(dryer.getId(), DAY.minusDays(1)).getMessage()).isEqualTo("Ngày này không còn giờ mở cửa");

        dryer.setPriceVnd(null);
        assertThat(service().machineTimeline(dryer.getId(), DAY).getMessage()).isEqualTo("Máy này chưa nhận đặt trước");

        ready = false;
        assertThat(service().machineTimeline(w2.getId(), DAY).getMessage()).isEqualTo("Cửa hàng chưa nhận đặt lịch");
    }

    @Test
    void unknownMachineIsNotFound() {
        assertThatThrownBy(() -> service().machineTimeline(UUID.randomUUID(), DAY))
                .isInstanceOf(BusinessException.class).hasMessageContaining("Không tìm thấy máy");
    }
}
