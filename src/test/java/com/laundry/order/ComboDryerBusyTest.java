package com.laundry.order;

import com.laundry.audit.AuditService;
import com.laundry.device.DeviceCommand;
import com.laundry.device.DeviceCommandService;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.machine.MachineReservation;
import com.laundry.notification.NotificationService;
import com.laundry.payment.PaymentService;
import com.laundry.realtime.RealtimePublisher;
import com.laundry.store.StoreCalendar;
import com.laundry.store.StoreService;
import com.laundry.store.StoreSettings;
import com.laundry.user.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * UAT KIO-24: giặt + sấy mà máy sấy đã chọn còn đồ khách trước. Kiosk báo trước lúc máy thật sự trống; giặt xong thì
 * đổi sang máy sấy cùng giá đang trống, không có thì giữ lượt với giờ trống thật; khách trước lấy đồ sớm thì máy mở sớm.
 */
class ComboDryerBusyTest {

    static final Instant NOW = Instant.parse("2026-12-05T03:00:00Z");
    static final OrderPolicy POLICY = new OrderPolicy(10, 3, 15, 5, 5, 10, 20, 1000, 60, 30);
    /** Khách trước trên máy sấy D1 lấy đồ + dọn xong lúc này. */
    static final Instant PREVIOUS_FREE = NOW.plus(Duration.ofMinutes(12));

    final OrderRepository orders = mock(OrderRepository.class);
    final OrderLegRepository legs = mock(OrderLegRepository.class);
    final MachineRepository machines = mock(MachineRepository.class);
    final BookingSupport support = mock(BookingSupport.class);
    final ActivationService activation = mock(ActivationService.class);
    final ReassignmentService reassignment = mock(ReassignmentService.class);
    final DeviceCommandService commands = mock(DeviceCommandService.class);
    final OrderEventLog events = mock(OrderEventLog.class);
    final NotificationService notifications = mock(NotificationService.class);
    final StoreService store = mock(StoreService.class);
    final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    final MachineRunService runs = new MachineRunService(orders, legs, machines, support, mock(BookingService.class),
            activation, reassignment, commands, notifications, events, mock(AuditService.class), store,
            mock(ApplicationEventPublisher.class), mock(RealtimePublisher.class), clock);
    final CheckInService checkIn = new CheckInService(orders, machines, mock(UserRepository.class), support, activation,
            reassignment, mock(PaymentService.class), commands, mock(AuditService.class), mock(FoundItemRepository.class),
            mock(FoundItemLocker.class), events, mock(DrumCheckService.class), clock, com.laundry.machine.TestPricing.flat(),
            new com.laundry.assisted.LockerCodeThrottle(clock), com.laundry.issue.TestRefunds.saying(""));

    final Machine washer = machine("W1", Machine.Type.WASHER, 30, 30_000);
    final Machine d1 = machine("D1", Machine.Type.DRYER, 40, 40_000);
    final Machine d2 = machine("D2", Machine.Type.DRYER, 40, 40_000);
    final Order o = new Order();
    final OrderLeg wash = new OrderLeg();
    final OrderLeg dryer = new OrderLeg();
    final MachineReservation washR = new MachineReservation();
    final MachineReservation dryR = new MachineReservation();
    /** Khoảng giữ của các đơn khác, theo máy. */
    final List<ScheduleSnapshot.Busy> others = new ArrayList<>();

    ComboDryerBusyTest() {
        o.setCode("KIO024");
        o.setChannel(Order.Channel.KIOSK);
        o.setService(Order.Service.WASH_DRY);
        o.setStatus(Order.Status.IN_PROGRESS);
        o.setCheckinOpensAt(NOW.minus(Duration.ofMinutes(40)));
        o.setCheckinDeadlineAt(NOW.minus(Duration.ofMinutes(20)));
        leg(wash, 1, washer);
        leg(dryer, 2, d1);
        wash.setStatus(OrderLeg.Status.RUNNING);
        wash.setStartedAt(NOW.minus(Duration.ofMinutes(30)));
        dryer.setStatus(OrderLeg.Status.SCHEDULED);
        washR.setStartsAt(NOW.minus(Duration.ofMinutes(35)));
        washR.setEndsAt(NOW.plus(Duration.ofMinutes(20)));
        // Khoảng giữ bi quan: máy sấy giữ từ lúc giặt xong muộn nhất.
        dryR.setStartsAt(NOW.plus(Duration.ofMinutes(20)));
        dryR.setEndsAt(NOW.plus(Duration.ofMinutes(85)));
        others.add(new ScheduleSnapshot.Busy(UUID.randomUUID(), d1.getId(), NOW.minus(Duration.ofMinutes(50)),
                PREVIOUS_FREE, UUID.randomUUID(), false));

        when(orders.lock(o.getId())).thenReturn(Optional.of(o));
        when(orders.findById(o.getId())).thenReturn(Optional.of(o));
        when(legs.lock(dryer.getId())).thenReturn(Optional.of(dryer));
        when(legs.findByOrderIdOrderByLegNo(o.getId())).thenReturn(List.of(wash, dryer));
        when(support.legs(o.getId())).thenReturn(List.of(wash, dryer));
        when(support.policy(o)).thenReturn(POLICY);
        when(support.reservation(wash)).thenReturn(washR);
        when(support.reservation(dryer)).thenReturn(dryR);
        for (Machine m : List.of(washer, d1, d2)) {
            when(machines.findById(m.getId())).thenReturn(Optional.of(m));
            when(commands.link(m.getId())).thenReturn(DeviceCommandService.Link.ONLINE);
            when(commands.isOnline(m.getId())).thenReturn(true);
        }
        when(support.snapshot(any(), any(), any())).thenAnswer(i -> new ScheduleSnapshot(withOwn()));
        // Khoảng giữ dời được khi không chạm khoảng của đơn khác.
        when(support.tryResize(eq(dryer), any(), any())).thenAnswer(i -> {
            Instant s = i.getArgument(1);
            Instant e = i.getArgument(2);
            if (!new ScheduleSnapshot(others).free(dryer.getMachineId(), s, e, null)) return false;
            dryR.setStartsAt(s);
            dryR.setEndsAt(e);
            return true;
        });
        when(activation.activate(any(), any(), any(), any(), any(), anyInt()))
                .thenAnswer(i -> new ActivationService.Result(true, "D?", NOW.plusSeconds(300), null));
        when(store.settings()).thenReturn(new StoreSettings());
    }

    private List<ScheduleSnapshot.Busy> withOwn() {
        List<ScheduleSnapshot.Busy> all = new ArrayList<>(others);
        all.add(new ScheduleSnapshot.Busy(dryR.getId(), dryer.getMachineId(), dryR.getStartsAt(), dryR.getEndsAt(),
                o.getId(), false));
        return all;
    }

    private static Machine machine(String code, Machine.Type type, int cycle, long price) {
        Machine m = new Machine();
        m.setCode(code);
        m.setMachineType(type);
        m.setCycleMinutes(cycle);
        m.setPriceVnd(price);
        m.setCapacityKg(BigDecimal.TEN);
        m.setDeploymentStatus(Machine.DeploymentStatus.ACTIVE);
        return m;
    }

    private void leg(OrderLeg l, int no, Machine m) {
        l.setOrderId(o.getId());
        l.setLegNo(no);
        l.setMachineId(m.getId());
        l.setMachineType(m.getMachineType());
        l.setCycleMinutes(m.getCycleMinutes());
        l.setCapacityKg(m.getCapacityKg());
        l.setPriceAmount(m.getPriceVnd());
    }

    /** Giặt xong, máy sấy đã chọn còn đồ khách trước, có máy cùng giá trống: đổi sang máy đó và mở ngay. */
    @Test
    void washDoneMovesToAFreeDryerOfTheSamePrice() {
        when(reassignment.moveSamePrice(eq(o), eq(dryer), anyString())).thenAnswer(i -> {
            dryer.setMachineId(d2.getId());
            dryR.setStartsAt(NOW);
            dryR.setEndsAt(NOW.plus(Duration.ofMinutes(85)));
            return true;
        });

        runs.finish(wash);

        assertThat(dryer.getMachineId()).isEqualTo(d2.getId());
        assertThat(dryer.getStartDeadlineAt()).isEqualTo(NOW.plus(Duration.ofMinutes(5)));
        verify(activation).activate(eq(o), eq(dryer), eq(DeviceCommand.Source.SYSTEM), any(), any(), eq(5));
        verify(events, never()).record(eq(o.getId()), eq("DRYER_BUSY"), any(), any(), any());
    }

    /** Không có máy cùng giá trống: giữ lượt chờ, giờ dự kiến là lúc máy thật sự trống, khách được báo. */
    @Test
    void washDoneWithoutAnotherDryerWaitsForTheRealFreeTime() {
        runs.finish(wash);

        assertThat(dryer.getStatus()).isEqualTo(OrderLeg.Status.SCHEDULED);
        assertThat(dryer.getMachineId()).isEqualTo(d1.getId());
        assertThat(dryer.getPlannedStartAt()).isEqualTo(PREVIOUS_FREE);
        assertThat(dryR.getStartsAt()).isEqualTo(PREVIOUS_FREE);
        assertThat(dryer.getStartDeadlineAt()).isEqualTo(PREVIOUS_FREE.plus(Duration.ofMinutes(5)));
        verify(events).record(eq(o.getId()), eq("DRYER_BUSY"), any(), any(),
                eq(Map.of("legNo", 2, "machine", "D1", "freeAt", PREVIOUS_FREE.toString())));
        verify(notifications).order(eq(o), any(), anyString(),
                eq("Máy sấy D1 đang có đồ khách trước, dự kiến rảnh 10:12. Tới giờ máy tự mở; hoặc tới kiosk quét vé"
                        + " để chọn máy khác."), any(), anyString());
        verify(activation, never()).activate(any(), any(), any(), any(), any(), anyInt());
    }

    /** Khách trước lấy đồ sớm, máy sấy trống trước giờ dự kiến: job kéo khoảng giữ lên và mở máy ngay. */
    @Test
    void waitingDryerOpensAsSoonAsTheMachineIsFree() {
        wash.setStatus(OrderLeg.Status.AWAITING_UNLOAD);
        dryR.setStartsAt(PREVIOUS_FREE);
        dryR.setEndsAt(PREVIOUS_FREE.plus(Duration.ofMinutes(65)));
        dryer.setStartDeadlineAt(PREVIOUS_FREE.plus(Duration.ofMinutes(5)));
        others.clear();

        runs.activateDryerIfDue(dryer.getId());

        assertThat(dryR.getStartsAt()).isEqualTo(NOW);
        assertThat(dryer.getStartDeadlineAt()).isEqualTo(NOW.plus(Duration.ofMinutes(5)));
        verify(activation).activate(eq(o), eq(dryer), eq(DeviceCommand.Source.SYSTEM), any(), any(), eq(5));
    }

    /** Máy vẫn còn đồ khách trước: job chờ, không mở. */
    @Test
    void waitingDryerStaysClosedWhileTheMachineIsBusy() {
        wash.setStatus(OrderLeg.Status.AWAITING_UNLOAD);
        dryR.setStartsAt(PREVIOUS_FREE);
        dryR.setEndsAt(PREVIOUS_FREE.plus(Duration.ofMinutes(65)));
        dryer.setStartDeadlineAt(PREVIOUS_FREE.plus(Duration.ofMinutes(5)));

        runs.activateDryerIfDue(dryer.getId());

        assertThat(dryR.getStartsAt()).isEqualTo(PREVIOUS_FREE);
        verify(activation, never()).activate(any(), any(), any(), any(), any(), anyInt());
    }

    /** Quét vé khi máy sấy còn bận: giờ rảnh là lúc máy thật sự trống, không phải mốc giữ bi quan. */
    @Test
    void checkInOnABusyDryerTellsTheRealFreeTime() {
        wash.setStatus(OrderLeg.Status.AWAITING_UNLOAD);
        dryR.setStartsAt(NOW.plus(Duration.ofMinutes(30)));
        dryR.setEndsAt(NOW.plus(Duration.ofMinutes(95)));
        dryer.setStartDeadlineAt(NOW.plus(Duration.ofMinutes(35)));
        when(reassignment.samePriceFree(o, dryer)).thenReturn(List.of(d2));

        CheckInService.Result r = checkIn.staffActivate(o.getId(), "Kiosk lỗi, khách tới quầy");

        assertThat(r.getOutcome()).isEqualTo(CheckInService.Outcome.MACHINE_BUSY);
        assertThat(r.getUntil()).isEqualTo(PREVIOUS_FREE);
        assertThat(r.getMessage()).isEqualTo("Máy số D1 đang bận, rảnh lúc 10:12");
        assertThat(r.getAlternatives()).extracting(CheckInService.Alternative::getCode).containsExactly("D2");
        // Không khung giờ: giá gốc = giá áp, không nhãn (H7).
        assertThat(r.getAlternatives().get(0).getPriceVnd()).isEqualTo(40_000);
        assertThat(r.getAlternatives().get(0).getListPriceVnd()).isEqualTo(40_000L);
        assertThat(r.getAlternatives().get(0).getPriceLabel()).isNull();
        verify(activation, never()).activate(any(), any(), any(), any(), any(), anyInt());
    }

    /** H7: máy thay thế đang trong khung giờ giảm giá: giá áp lúc này, giá gốc và nhãn khung. */
    @Test
    void alternativesCarryTheListPriceAndLabelOfTheTimeSlot() {
        UUID offPeak = UUID.randomUUID();
        d2.setPriceProfileId(offPeak);
        CheckInService priced = new CheckInService(orders, machines, mock(UserRepository.class), support, activation,
                reassignment, mock(PaymentService.class), commands, mock(AuditService.class), mock(FoundItemRepository.class),
                mock(FoundItemLocker.class), events, mock(DrumCheckService.class), clock,
                com.laundry.machine.TestPricing.with(List.of(
                        com.laundry.machine.TestPricing.slot(offPeak, null, "08:00", "12:00", 50, "Thấp điểm")),
                        "Asia/Ho_Chi_Minh"), new com.laundry.assisted.LockerCodeThrottle(clock),
                com.laundry.issue.TestRefunds.saying(""));
        wash.setStatus(OrderLeg.Status.AWAITING_UNLOAD);
        dryR.setStartsAt(NOW.plus(Duration.ofMinutes(30)));
        dryR.setEndsAt(NOW.plus(Duration.ofMinutes(95)));
        dryer.setStartDeadlineAt(NOW.plus(Duration.ofMinutes(35)));
        when(reassignment.samePriceFree(o, dryer)).thenReturn(List.of(d2));

        CheckInService.Result r = priced.staffActivate(o.getId(), "Kiosk lỗi, khách tới quầy");

        assertThat(r.getAlternatives()).hasSize(1);
        CheckInService.Alternative a = r.getAlternatives().get(0);
        assertThat(a.getPriceVnd()).isEqualTo(20_000);
        assertThat(a.getListPriceVnd()).isEqualTo(40_000L);
        assertThat(a.getPriceLabel()).isEqualTo("Thấp điểm");
    }

    /** Quét vé khi máy sấy đã trống sớm: kéo khoảng giữ lên và mở luôn, đủ giờ chuyển đồ. */
    @Test
    void checkInOnADryerThatFreedEarlyOpensIt() {
        wash.setStatus(OrderLeg.Status.AWAITING_UNLOAD);
        dryR.setStartsAt(NOW.plus(Duration.ofMinutes(30)));
        dryR.setEndsAt(NOW.plus(Duration.ofMinutes(95)));
        dryer.setStartDeadlineAt(NOW.plus(Duration.ofMinutes(35)));
        others.clear();

        CheckInService.Result r = checkIn.staffActivate(o.getId(), "Kiosk lỗi, khách tới quầy");

        assertThat(r.getOutcome()).isEqualTo(CheckInService.Outcome.ACTIVATED);
        assertThat(dryR.getStartsAt()).isEqualTo(NOW);
        assertThat(dryer.getStartDeadlineAt()).isEqualTo(NOW.plus(Duration.ofMinutes(5)));
        verify(activation).activate(eq(o), eq(dryer), any(), any(), any(), eq(5));
    }

    /** Kiosk chọn máy sấy cho giặt + sấy: máy còn đồ khách trước lúc giặt xong sớm nhất vẫn chọn được, nhưng không "trống ngay". */
    @Test
    void walkInMarksADryerStillHoldingThePreviousLoad() {
        StoreSettings s = new StoreSettings();
        s.setGraceMinutes(10);
        s.setStartWindowMinutes(3);
        s.setUnloadMinutes(15);
        s.setCleanupMinutes(5);
        s.setTransferMinutes(5);
        s.setKioskMaxWaitMinutes(30);
        when(store.settings()).thenReturn(s);
        StoreCalendar cal = mock(StoreCalendar.class);
        when(cal.fitsOpen(any(), any())).thenReturn(true);
        when(store.calendar()).thenReturn(cal);
        when(machines.listInService()).thenReturn(List.of(washer, d1, d2));
        Instant previousEnd = NOW.plus(Duration.ofMinutes(40));
        others.clear();
        others.add(new ScheduleSnapshot.Busy(UUID.randomUUID(), d1.getId(), NOW.minus(Duration.ofMinutes(30)), previousEnd,
                UUID.randomUUID(), false));
        when(support.snapshot(any(), any(), any())).thenAnswer(i -> new ScheduleSnapshot(others));
        AvailabilityService availability = new AvailabilityService(machines, store, support, commands, clock, com.laundry.machine.TestPricing.flat());

        Map<String, AvailabilityService.Option> byCode = new java.util.HashMap<>();
        for (AvailabilityService.Option x : availability.walkIn(Order.Service.WASH_DRY, washer.getId())) {
            byCode.put(x.getCode(), x);
        }

        // Máy giặt 30': giặt xong sớm nhất NOW+30, máy D1 còn khách trước tới NOW+40.
        assertThat(byCode.get("D1").isAvailable()).isTrue();
        assertThat(byCode.get("D1").isAvailableNow()).isFalse();
        assertThat(byCode.get("D1").getAvailableAt()).isEqualTo(previousEnd);
        assertThat(byCode.get("D2").isAvailable()).isTrue();
        assertThat(byCode.get("D2").isAvailableNow()).isTrue();
    }
}
