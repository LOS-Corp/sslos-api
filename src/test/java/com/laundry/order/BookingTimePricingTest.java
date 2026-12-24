package com.laundry.order;

import com.laundry.audit.AuditService;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.machine.MachineReservation;
import com.laundry.machine.PriceProfileSlot;
import com.laundry.machine.TestPricing;
import com.laundry.notification.NotificationService;
import com.laundry.payment.PaymentService;
import com.laundry.store.StoreService;
import com.laundry.store.StoreSettings;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P4: giá lượt chốt theo khung giờ của profile giá tại giờ bắt đầu dự kiến của từng chặng (chặng sấy sau giặt lấy giờ
 * bắt đầu sấy); đổi giờ sang khung có giá khác bị từ chối, đổi trong cùng giá thì giữ giá đã chốt.
 */
class BookingTimePricingTest {

    static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");
    /** 07:00 thứ Hai 21/12/2026 giờ Việt Nam. */
    static final Instant NOW = vn("2026-12-21T07:00");

    static Instant vn(String local) {
        return LocalDateTime.parse(local).atZone(VN).toInstant();
    }

    final UUID washerProfile = UUID.randomUUID();
    final UUID dryerProfile = UUID.randomUUID();
    final List<PriceProfileSlot> slots = List.of(
            TestPricing.slot(washerProfile, 1, "06:00", "09:00", 80, "Sáng sớm"),
            TestPricing.slot(dryerProfile, null, "09:00", "12:00", 120, "Cao điểm"));

    final OrderRepository orders = mock(OrderRepository.class);
    final OrderLegRepository legs = mock(OrderLegRepository.class);
    final MachineRepository machines = mock(MachineRepository.class);
    final BookingSupport support = mock(BookingSupport.class);
    final AvailabilityService availability = mock(AvailabilityService.class);
    final StoreService store = mock(StoreService.class);
    final QrCodes qr = mock(QrCodes.class);
    final StoreSettings settings = new StoreSettings();
    final BookingService booking = new BookingService(orders, legs, machines, support, availability,
            mock(ActivationService.class), store, mock(PaymentService.class), mock(NotificationService.class),
            mock(OrderEventLog.class), mock(AuditService.class), qr, mock(com.laundry.user.UserRepository.class),
            mock(com.laundry.assisted.LaundryService.class), mock(com.laundry.assisted.LockerAllocator.class),
            mock(VoucherService.class), mock(com.laundry.device.DeviceCommandService.class), Clock.fixed(NOW, ZoneOffset.UTC),
            TestPricing.with(slots, "Asia/Ho_Chi_Minh"), com.laundry.issue.TestRefunds.saying(""),
            mock(DrumCheckService.class));

    final Machine washer = machine("W1", Machine.Type.WASHER, 30_000L, washerProfile);
    final Machine dryer = machine("D1", Machine.Type.DRYER, 40_000L, dryerProfile);

    BookingTimePricingTest() {
        settings.setTimezone("Asia/Ho_Chi_Minh");
        settings.setWashDryEnabled(true);
        settings.setWashEnabled(true);
        settings.setGraceMinutes(10);
        settings.setStartWindowMinutes(3);
        settings.setTransferMinutes(5);
        settings.setUnloadMinutes(15);
        settings.setCleanupMinutes(5);
        settings.setDepositPercent(20);
        settings.setDepositRoundingVnd(1000);
        settings.setViolationThreshold(3);
        settings.setViolationWindowDays(30);
        settings.setViolationPenaltyDays(7);
        settings.setRescheduleBeforeMinutes(30);
        when(store.settings()).thenReturn(settings);
        when(qr.orderToken(any())).thenReturn("token");
        when(machines.findById(washer.getId())).thenReturn(Optional.of(washer));
        when(machines.findById(dryer.getId())).thenReturn(Optional.of(dryer));
        when(support.reserve(any(), any(), any())).thenAnswer(inv -> new MachineReservation());
        when(support.policy(any())).thenReturn(OrderPolicy.from(settings, 20));
    }

    private static Machine machine(String code, Machine.Type type, long price, UUID profile) {
        Machine m = new Machine();
        m.setCode(code);
        m.setMachineType(type);
        m.setPriceVnd(price);
        m.setCycleMinutes(30);
        m.setCapacityKg(new BigDecimal("9"));
        m.setPriceProfileId(profile);
        return m;
    }

    private static AvailabilityService.Option option(Machine m) {
        return new AvailabilityService.Option(m.getId(), m.getCode(), null, m.getMachineType(), m.getCapacityKg(),
                m.getCycleMinutes(), m.getPriceVnd(), true, null, null, false, null, false);
    }

    private void available(Instant start) {
        when(availability.advance(eq(Order.Service.WASH_DRY), eq(start), any(), any()))
                .thenReturn(new AvailabilityService.AdvanceResult(start, List.of(option(washer)), List.of(option(dryer))));
    }

    @Test
    void eachLegIsPricedAtItsOwnPlannedStart() {
        // Giặt 08:30 (khung "Sáng sớm" thứ Hai, 80%); sấy bắt đầu 08:30 + 10' + 3' + 30' = 09:13 (khung "Cao điểm", 120%).
        Instant start = vn("2026-12-21T08:30");
        available(start);

        Order o = booking.createAdvance(UUID.randomUUID(), Order.Service.WASH_DRY, start, washer.getId(), dryer.getId(), 72_000L);

        assertThat(o.getTotalAmount()).isEqualTo(24_000 + 48_000);
        ArgumentCaptor<OrderLeg> saved = ArgumentCaptor.forClass(OrderLeg.class);
        verify(legs, times(2)).save(saved.capture());
        assertThat(saved.getAllValues().get(0).getPriceAmount()).isEqualTo(24_000);
        assertThat(saved.getAllValues().get(1).getPriceAmount()).isEqualTo(48_000);
        assertThat(saved.getAllValues().get(1).getPlannedStartAt()).isEqualTo(vn("2026-12-21T09:13"));
    }

    @Test
    void expectedTotalAtListPriceIsRefusedWhenTheSlotChangesThePrice() {
        Instant start = vn("2026-12-21T08:30");
        available(start);
        BusinessException e = catchThrowableOfType(BusinessException.class, () -> booking.createAdvance(UUID.randomUUID(),
                Order.Service.WASH_DRY, start, washer.getId(), dryer.getId(), 70_000L));
        assertThat(e.code()).isEqualTo(ErrorCode.PRICE_CHANGED);
        verify(legs, never()).save(any());
    }

    /** Đơn giặt đã đặt 08:30 với giá 24.000 đ (khung "Sáng sớm"). */
    private Order bookedWash(OrderLeg leg) {
        Order o = new Order();
        o.setChannel(Order.Channel.APP);
        o.setService(Order.Service.WASH);
        o.setStatus(Order.Status.CONFIRMED);
        UUID customer = UUID.randomUUID();
        o.setCustomerId(customer);
        o.setScheduledStartAt(vn("2026-12-21T08:30"));
        leg.setOrderId(o.getId());
        leg.setLegNo(1);
        leg.setMachineType(Machine.Type.WASHER);
        leg.setMachineId(washer.getId());
        leg.setStatus(OrderLeg.Status.SCHEDULED);
        leg.setPriceAmount(24_000);
        leg.setPlannedStartAt(vn("2026-12-21T08:30"));
        when(orders.lock(o.getId())).thenReturn(Optional.of(o));
        when(orders.findById(o.getId())).thenReturn(Optional.of(o));
        when(support.legs(o.getId())).thenReturn(List.of(leg));
        return o;
    }

    private void availableWash(Instant start) {
        when(availability.advance(eq(Order.Service.WASH), eq(start), any(), any()))
                .thenReturn(new AvailabilityService.AdvanceResult(start, List.of(option(washer)), List.of()));
    }

    @Test
    void rescheduleIntoADifferentPriceSlotIsRefused() {
        OrderLeg leg = new OrderLeg();
        Order o = bookedWash(leg);
        Instant later = vn("2026-12-21T10:00"); // ngoài khung "Sáng sớm": giá 30.000 đ
        availableWash(later);

        BusinessException e = catchThrowableOfType(BusinessException.class,
                () -> booking.reschedule(o.getCustomerId(), o.getId(), later, null, null));

        assertThat(e.code()).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(e.getMessage()).isEqualTo("Giờ mới có giá khác giá đã chốt nên không đổi được. "
                + "Lưu ý: hủy đơn thì tiền đã trả không tự hoàn");
        verify(support, never()).move(any(), any(), any(), any());
        assertThat(leg.getPriceAmount()).isEqualTo(24_000);
    }

    @Test
    void rescheduleWithinTheSamePriceKeepsTheLockedPrice() {
        OrderLeg leg = new OrderLeg();
        Order o = bookedWash(leg);
        Instant earlier = vn("2026-12-21T08:00"); // vẫn trong khung "Sáng sớm"
        availableWash(earlier);

        booking.reschedule(o.getCustomerId(), o.getId(), earlier, null, null);

        verify(support).move(eq(leg), eq(washer.getId()), eq(earlier), any());
        assertThat(leg.getPriceAmount()).isEqualTo(24_000);
        assertThat(o.getScheduledStartAt()).isEqualTo(earlier);
    }

    @Test
    void ownerChangingTheListPriceAfterBookingDoesNotBlockRescheduleOnTheSameMachine() {
        // UAT G32: đơn chốt 30.000 đ lúc 10:00 (ngoài khung); chủ tăng giá gốc lên 35.000 đ; đổi sang 11:00 cùng máy vẫn được.
        OrderLeg leg = new OrderLeg();
        Order o = bookedWash(leg);
        leg.setPriceAmount(30_000);
        leg.setPlannedStartAt(vn("2026-12-21T10:00"));
        o.setScheduledStartAt(vn("2026-12-21T10:00"));
        washer.setPriceVnd(35_000L);
        Instant later = vn("2026-12-21T11:00");
        availableWash(later);

        booking.reschedule(o.getCustomerId(), o.getId(), later, null, null);

        assertThat(leg.getPriceAmount()).isEqualTo(30_000);
        verify(support).move(eq(leg), eq(washer.getId()), eq(later), any());
    }

    // ---------------------------------------------------------------------------------------------
    // Hạ-2 (A1): priceChanges dùng chung cho requireSamePrice và cờ priceDiffers của reschedule-options
    // ---------------------------------------------------------------------------------------------

    private final com.laundry.machine.PriceProfileService pricing = TestPricing.with(slots, "Asia/Ho_Chi_Minh");

    /** Chặng giặt đã chốt 24.000 đ lúc 08:30 (khung "Sáng sớm" 80%). */
    private OrderLeg lockedWashLeg() {
        OrderLeg leg = new OrderLeg();
        leg.setLegNo(1);
        leg.setMachineType(Machine.Type.WASHER);
        leg.setMachineId(washer.getId());
        leg.setPriceAmount(24_000);
        leg.setPlannedStartAt(vn("2026-12-21T08:30"));
        return leg;
    }

    @Test
    void priceChangesIsFalseWithinTheSamePriceSlot() {
        assertThat(BookingService.priceChanges(lockedWashLeg(), washer, vn("2026-12-21T08:00"), pricing::priceAt)).isFalse();
    }

    @Test
    void priceChangesIsTrueWhenTheNewTimeFallsIntoADifferentPrice() {
        assertThat(BookingService.priceChanges(lockedWashLeg(), washer, vn("2026-12-21T10:00"), pricing::priceAt)).isTrue();
    }

    @Test
    void priceChangesIgnoresAListPriceChangeOnTheSameMachine() {
        // UAT G32: chốt 30.000 đ lúc 10:00; chủ tăng giá gốc lên 35.000 đ; 11:00 cùng máy vẫn coi là cùng giá.
        OrderLeg leg = lockedWashLeg();
        leg.setPriceAmount(30_000);
        leg.setPlannedStartAt(vn("2026-12-21T10:00"));
        washer.setPriceVnd(35_000L);
        assertThat(BookingService.priceChanges(leg, washer, vn("2026-12-21T11:00"), pricing::priceAt)).isFalse();
        // ... nhưng sang khung "Sáng sớm" (28.000 đ) thì khác giá.
        assertThat(BookingService.priceChanges(leg, washer, vn("2026-12-21T08:00"), pricing::priceAt)).isTrue();
    }

    @Test
    void priceChangesIsTrueForAnotherMachineWithADifferentPrice() {
        Machine other = machine("W2", Machine.Type.WASHER, 35_000L, null);
        OrderLeg leg = lockedWashLeg();
        leg.setPriceAmount(30_000);
        leg.setPlannedStartAt(vn("2026-12-21T10:00"));
        assertThat(BookingService.priceChanges(leg, other, vn("2026-12-21T11:00"), pricing::priceAt)).isTrue();
    }

    @Test
    void rescheduleOptionsFlagTimesWhoseWashOrDryLegChangesPrice() {
        // Đơn giặt + sấy chốt lúc 07:30: giặt 24.000 đ (Sáng sớm), sấy bắt đầu 08:13 giá gốc 40.000 đ.
        Order o = new Order();
        o.setService(Order.Service.WASH_DRY);
        OrderLeg wash = lockedWashLeg();
        wash.setPlannedStartAt(vn("2026-12-21T07:30"));
        OrderLeg dry = new OrderLeg();
        dry.setLegNo(2);
        dry.setMachineType(Machine.Type.DRYER);
        dry.setMachineId(dryer.getId());
        dry.setPriceAmount(40_000);
        dry.setPlannedStartAt(vn("2026-12-21T08:13"));
        AvailabilityService.Start same = start(vn("2026-12-21T07:00"));   // sấy 07:43: giá gốc -> cùng giá
        AvailabilityService.Start dryPeak = start(vn("2026-12-21T08:30")); // sấy 09:13: "Cao điểm" -> khác giá
        AvailabilityService.Start washList = start(vn("2026-12-21T10:00")); // giặt ngoài "Sáng sớm" -> khác giá
        AvailabilityService.MachineDay day = new AvailabilityService.MachineDay(option(washer), NOW.atZone(VN).toLocalDate(),
                63, null, same, List.of(dryPeak, washList), List.of());

        AvailabilityService.MachineDay marked = booking.markPriceChanges(o, List.of(wash, dry), day);

        assertThat(marked.getNow().isPriceDiffers()).isFalse();
        assertThat(marked.getStarts()).extracting(AvailabilityService.Start::isPriceDiffers).containsExactly(true, true);
        assertThat(marked.getStarts()).extracting(AvailabilityService.Start::getStart)
                .containsExactly(dryPeak.getStart(), washList.getStart());
        assertThat(day.getStarts().get(0).isPriceDiffers()).isFalse();
    }

    private static AvailabilityService.Start start(Instant t) {
        return new AvailabilityService.Start(t, t.plusSeconds(600), null);
    }
}
