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

/**
 * Giờ đặt được của một máy trong ngày: "đặt ngay" theo phút hiện tại, các giờ khác xếp khít nhau từ lúc lượt trước hết giờ
 * tối đa, không làm tròn lên mốc nào. Lượt giữ 19 phút = check-in 10 + bấm chạy 3 + chu trình 1 + lấy đồ 2 + dọn máy 3.
 */
class MachineTimelineTest {

    static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");
    static final LocalDate DAY = LocalDate.of(2026, 12, 10);
    /** 12:00:40 ngày 10/12 giờ cửa hàng, mở cửa 08:00 - 22:00. */
    Instant now = at(DAY, 12, 0).plusSeconds(40);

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
        settings.setGraceMinutes(10);
        settings.setStartWindowMinutes(3);
        settings.setUnloadMinutes(2);
        settings.setCleanupMinutes(3);
        settings.setTransferMinutes(2);
        settings.setWashEnabled(true);
        settings.setDryEnabled(true);
        settings.setWashDryEnabled(true);
    }

    static Machine machine(String code, Machine.Type type) {
        Machine m = new Machine();
        m.setCode(code);
        m.setMachineType(type);
        m.setDeploymentStatus(Machine.DeploymentStatus.ACTIVE);
        m.setPriceVnd(30_000L);
        m.setCapacityKg(new BigDecimal("8"));
        m.setCycleMinutes(1);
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
        return new AvailabilityService(machines, store, support, devices, Clock.fixed(now, ZoneOffset.UTC),
                com.laundry.machine.TestPricing.flat());
    }

    void book(Machine m, Instant from, Instant to) {
        busy.add(new ScheduleSnapshot.Busy(UUID.randomUUID(), m.getId(), from, to, UUID.randomUUID(), true));
    }

    AvailabilityService.MachineDay day(Machine m) {
        return service().machineDay(m.getId(), DAY);
    }

    static List<Instant> starts(AvailabilityService.MachineDay d) {
        return d.getStarts().stream().map(AvailabilityService.Start::getStart).toList();
    }

    @Test
    void aFreeMachineCanBeBookedThisVeryMinuteAndSaysWhenToBeThere() {
        now = at(DAY, 13, 3).plusSeconds(40);
        AvailabilityService.MachineDay d = day(w1);

        assertThat(d.getMessage()).isNull();
        assertThat(d.getHoldMinutes()).isEqualTo(19);
        assertThat(d.getNow().getStart()).isEqualTo(at(DAY, 13, 3));
        assertThat(d.getNow().getCheckInBy()).isEqualTo(at(DAY, 13, 13));
        assertThat(d.getNow().getFreeUntil()).isEqualTo(at(DAY, 22, 0));
        assertThat(starts(d)).allMatch(t -> t.isAfter(at(DAY, 13, 3)));
    }

    @Test
    void theNextTurnStartsTheMinuteThePreviousOneRunsOut() {
        book(w1, at(DAY, 12, 0), at(DAY, 12, 19));
        AvailabilityService.MachineDay d = day(w1);

        assertThat(d.getNow()).isNull();
        assertThat(starts(d)).startsWith(at(DAY, 12, 19), at(DAY, 12, 38), at(DAY, 12, 57));
        assertThat(d.getFree()).singleElement()
                .isEqualTo(new AvailabilityService.Free(at(DAY, 12, 19), at(DAY, 22, 0)));
    }

    @Test
    void aGapShorterThanAWholeTurnIsNotOffered() {
        book(w1, at(DAY, 12, 0), at(DAY, 12, 19));
        book(w1, at(DAY, 12, 30), at(DAY, 12, 49));

        assertThat(starts(day(w1)).get(0)).isEqualTo(at(DAY, 12, 49));
        assertThat(day(w1).getFree().get(0).getFrom()).isEqualTo(at(DAY, 12, 49));
    }

    /** Khe vừa khít một lượt thì nhận; khe dài hơn có thêm giờ sát ngay trước lượt sau để không bỏ phí khoảng cuối. */
    @Test
    void offersTheTurnThatEndsExactlyWhenTheNextCustomerStarts() {
        book(w1, at(DAY, 12, 0), at(DAY, 12, 19));
        book(w1, at(DAY, 12, 38), at(DAY, 12, 57));
        book(w1, at(DAY, 13, 40), at(DAY, 13, 59));

        assertThat(starts(day(w1))).startsWith(at(DAY, 12, 19), at(DAY, 12, 57), at(DAY, 13, 16), at(DAY, 13, 21),
                at(DAY, 13, 59));
        assertThat(day(w1).getStarts().get(1).getFreeUntil()).isEqualTo(at(DAY, 13, 40));
    }

    /** Lượt trước nhả lúc 12:19:37: phút 12:19 còn chạm lượt cũ nên giờ đầu là 12:20. */
    @Test
    void aTurnEndingMidMinuteFreesTheNextWholeMinute() {
        book(w1, at(DAY, 12, 0), at(DAY, 12, 19).plusSeconds(37));
        assertThat(starts(day(w1)).get(0)).isEqualTo(at(DAY, 12, 20));

        now = at(DAY, 12, 19).plusSeconds(45);
        assertThat(day(w1).getNow().getStart()).isEqualTo(at(DAY, 12, 20));
    }

    /** Danh sách giờ neo vào lúc lượt trước hết giờ, không trôi theo đồng hồ; máy xong sớm thì lùi về ngay. */
    @Test
    void offeredTimesDoNotDriftWithTheClockAndMoveBackWhenTheMachineIsReleasedEarly() {
        book(w1, at(DAY, 12, 0), at(DAY, 12, 19));
        now = at(DAY, 12, 25);
        List<Instant> before = starts(day(w1));
        now = at(DAY, 12, 31);
        assertThat(before).startsWith(at(DAY, 12, 38));
        assertThat(starts(day(w1))).isEqualTo(before);

        now = at(DAY, 12, 7);
        book(w1, at(DAY, 14, 0), at(DAY, 14, 19));
        assertThat(day(w1).getNow()).isNull();
        busy.remove(0);
        assertThat(day(w1).getNow().getStart()).isEqualTo(at(DAY, 12, 7));
        assertThat(day(w1).getNow().getFreeUntil()).isEqualTo(at(DAY, 14, 0));
    }

    @Test
    void everyOfferedTimeAgreesWithTheCheckUsedWhenBooking() {
        settings.setAdvanceQuotaPercent(50);
        settings.setMaxAdvanceBookingHours(30);
        book(w1, at(DAY, 12, 20), at(DAY, 13, 0));
        book(w2, at(DAY, 16, 0), at(DAY, 17, 0));
        closures.add(new StoreCalendar.Closure(at(DAY, 18, 0), at(DAY, 19, 0)));
        AvailabilityService service = service();

        for (LocalDate date : List.of(DAY, DAY.plusDays(1))) {
            List<Instant> starts = starts(service.machineDay(w1.getId(), date));
            assertThat(starts).isNotEmpty().doesNotHaveDuplicates().isSorted();
            for (Instant t : starts) {
                AvailabilityService.Option o = service.advance(Order.Service.WASH, t, null, null).getWashers()
                        .stream().filter(x -> x.getMachineId().equals(w1.getId())).findFirst().get();
                assertThat(o.getReason()).as(t.toString()).isNull();
            }
        }
        List<Instant> today = starts(service.machineDay(w1.getId(), DAY));
        // Máy kia đã dùng hết hạn mức đặt trước (50% của 2 máy) tới 17:00, và cửa hàng nghỉ 18:00 - 19:00.
        assertThat(today).noneMatch(t -> t.isAfter(at(DAY, 15, 41)) && t.isBefore(at(DAY, 17, 0)));
        assertThat(today).contains(at(DAY, 17, 0), at(DAY, 19, 0));
        assertThat(starts(service.machineDay(w1.getId(), DAY.plusDays(1)))).noneMatch(t -> t.isAfter(at(DAY.plusDays(1), 18, 0).plusSeconds(40)));
    }

    /** Giặt + sấy: giờ của máy giặt chỉ có khi còn máy sấy từ lúc giặt xong muộn nhất (bắt đầu + 14 phút). */
    @Test
    void washAndDryOffersTheWasherOnlyWhenADryerFollows() {
        now = at(DAY, 12, 0);
        book(dryer, at(DAY, 12, 10), at(DAY, 12, 40));

        AvailabilityService.MachineDay d = service().daySchedule(Order.Service.WASH_DRY, DAY).stream()
                .filter(x -> x.getMachine().getMachineId().equals(w1.getId())).findFirst().get();

        assertThat(d.getNow()).isNull();
        assertThat(starts(d).get(0)).isEqualTo(at(DAY, 12, 26));
        assertThat(service().daySchedule(Order.Service.WASH_DRY, DAY)).hasSize(2);
    }

    /** Đổi giờ: lượt đang giữ của chính đơn đó không chặn, và chỉ xét đúng máy của đơn. */
    @Test
    void reschedulingIgnoresTheOrdersOwnTurn() {
        UUID own = UUID.randomUUID();
        busy.add(new ScheduleSnapshot.Busy(UUID.randomUUID(), w1.getId(), at(DAY, 12, 0), at(DAY, 12, 19), own, true));
        assertThat(day(w1).getNow()).isNull();
        assertThat(service().rescheduleDay(Order.Service.WASH, DAY, w1.getId(), null, own).getNow().getStart())
                .isEqualTo(at(DAY, 12, 0));
    }

    @Test
    void offlineMachineIsShownButNotBookable() {
        offline = Set.of(w1.getId());
        assertThat(day(w1).getMessage()).isEqualTo("Máy đang mất kết nối");
        assertThat(day(w1).getNow()).isNull();
        assertThat(day(w1).getStarts()).isEmpty();
        assertThat(day(w2).getNow()).isNotNull();
    }

    /** HT7-08: mọi máy sấy mất kết nối thì giặt + sấy nói lý do đó, không nói "không còn máy sấy trống". */
    @Test
    void washAndDrySaysTheDryersAreOffline() {
        offline = Set.of(dryer.getId());
        for (AvailabilityService.MachineDay d : service().daySchedule(Order.Service.WASH_DRY, DAY)) {
            assertThat(d.getMessage()).isEqualTo("Máy sấy đang mất kết nối");
        }
        assertThat(day(w1).getNow()).isNotNull();
    }

    @Test
    void saysWhyAWholeDayHasNothingToBook() {
        settings.setWashEnabled(false);
        assertThat(day(w1).getMessage()).isEqualTo("Cửa hàng đang tạm ngừng nhận đặt giặt");
        assertThat(day(w1).getStarts()).isEmpty();
        assertThat(day(dryer).getMessage()).isNull();

        assertThat(service().machineDay(dryer.getId(), DAY.minusDays(1)).getMessage()).isEqualTo("Ngày này không còn giờ mở cửa");
        assertThat(service().machineDay(dryer.getId(), DAY.plusDays(5)).getMessage()).isEqualTo("Chỉ đặt trước tối đa 72 giờ");

        book(dryer, at(DAY, 11, 0), at(DAY, 21, 50));
        assertThat(day(dryer).getMessage()).isEqualTo("Không còn giờ trống trong ngày này");

        dryer.setPriceVnd(null);
        assertThat(day(dryer).getMessage()).isEqualTo("Máy này chưa nhận đặt trước");

        ready = false;
        assertThat(day(w2).getMessage()).isEqualTo("Cửa hàng chưa nhận đặt lịch");
    }

    @Test
    void unknownMachineIsNotFound() {
        assertThatThrownBy(() -> service().machineDay(UUID.randomUUID(), DAY))
                .isInstanceOf(BusinessException.class).hasMessageContaining("Không tìm thấy máy");
    }
}
