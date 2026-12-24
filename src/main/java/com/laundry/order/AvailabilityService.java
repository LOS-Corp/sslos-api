package com.laundry.order;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceCommandService;
import com.laundry.machine.Machine;
import com.laundry.machine.TimePricing;
import com.laundry.machine.MachineRepository;
import com.laundry.store.StoreCalendar;
import com.laundry.store.StoreService;
import com.laundry.store.StoreSettings;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Lịch trống.
 * <ul>
 *   <li>Đặt trước (§5, §7.1): máy trống trong cả khoảng giữ máy, nằm trong giờ mở cửa (xong lấy đồ trước giờ đóng),
 *       còn trong hạn mức đặt trước (70% số máy mỗi loại, làm tròn xuống, tối thiểu 1), và máy không mất kết nối quá
 *       {@link OrderJobs#OFFLINE_GRACE} (UAT A1: trước đây chỉ kiosk kiểm, web vẫn cho giữ chỗ máy mất kết nối).</li>
 *   <li>Kiosk (§8.2): máy online, không lỗi, lượt mới xong trước lượt đặt trước kế tiếp; rảnh ngay hoặc rảnh lúc
 *       HH:MM (chờ tối đa 30 phút).</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class AvailabilityService {

    static final String OFFLINE_REASON = "Máy đang mất kết nối";
    /** Giặt + sấy: máy giặt dùng được nhưng mọi máy sấy đang mất kết nối. */
    static final String DRYER_OFFLINE_REASON = "Máy sấy đang mất kết nối";
    static final String NO_DRYER_REASON = "Không còn máy sấy trống lúc giặt xong";
    static final String DRUM_ITEMS_REASON = "Lồng còn đồ, chờ nhân viên";
    static final String BUSY_REASON = "Máy đã có lượt";
    static final String HOURS_REASON = "Ngoài giờ mở cửa hoặc không kịp xong trước giờ đóng";

    private final MachineRepository machines;
    private final StoreService store;
    private final BookingSupport support;
    private final DeviceCommandService devices;
    private final Clock clock;
    private final com.laundry.machine.PriceProfileService pricing;

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Option {
        private final UUID machineId;
        private final String code;
        /** Tên khách thấy (vd. "Máy giặt số 1"); null = chưa đặt, hiện số hiệu. */
        private final String displayName;
        private final Machine.Type type;
        private final BigDecimal capacityKg;
        private final int cycleMinutes;
        private final Long priceVnd;
        private final boolean available;
        private final String reason;
        private final Instant availableAt;
        private final boolean availableNow;
        /** Kiosk: máy trống tới lúc này nếu dùng từ {@code availableAt}; null = còn lâu hoặc không tính. */
        private final Instant freeUntil;
        /** Khách trước hết giờ lấy đồ mà chưa ai xem lồng: vẫn dùng được, khách mở cửa xem lồng trước khi trả tiền. */
        private final boolean needsDrumCheck;
        /** P4: giá gốc của máy (không khung giờ); bằng {@code priceVnd} khi giờ này không rơi vào khung nào. */
        private final Long listPriceVnd;
        /** P4: nhãn khung giờ đang áp cho {@code priceVnd} (vd. "Thấp điểm"); null = giá gốc. */
        private final String priceLabel;

        public Option(UUID machineId, String code, String displayName, Machine.Type type, BigDecimal capacityKg, int cycleMinutes, Long priceVnd, boolean available, String reason, Instant availableAt, boolean availableNow, Instant freeUntil, boolean needsDrumCheck) {
            this(machineId, code, displayName, type, capacityKg, cycleMinutes, priceVnd, available, reason, availableAt, availableNow,
                    freeUntil, needsDrumCheck, priceVnd, null);
        }

        /** {@code priceVnd} là giá đã áp khung giờ tại {@code availableAt} (hoặc giờ được hỏi); xem {@link #listPriceVnd}. */
        public Option(UUID machineId, String code, String displayName, Machine.Type type, BigDecimal capacityKg, int cycleMinutes, Long priceVnd, boolean available, String reason, Instant availableAt, boolean availableNow, Instant freeUntil, boolean needsDrumCheck, Long listPriceVnd, String priceLabel) {
            this.machineId = machineId;
            this.code = code;
            this.displayName = displayName;
            this.type = type;
            this.capacityKg = capacityKg;
            this.cycleMinutes = cycleMinutes;
            this.priceVnd = priceVnd;
            this.available = available;
            this.reason = reason;
            this.availableAt = availableAt;
            this.availableNow = availableNow;
            this.freeUntil = freeUntil;
            this.needsDrumCheck = needsDrumCheck;
            this.listPriceVnd = listPriceVnd;
            this.priceLabel = priceLabel;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class AdvanceResult {
        private final Instant start;
        private final List<Option> washers;
        private final List<Option> dryers;

        public AdvanceResult(Instant start, List<Option> washers, List<Option> dryers) {
            this.start = start;
            this.washers = washers;
            this.dryers = dryers;
        }
    }

    /** Một giờ bắt đầu đặt được: khách phải có mặt trước {@code checkInBy}; máy trống tới {@code freeUntil} (null = còn lâu). */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Start {
        private final Instant start;
        private final Instant checkInBy;
        private final Instant freeUntil;
        /** P4: giá một lượt bắt đầu đúng giờ này (đã áp khung giờ); null = không tính. */
        private final Long priceVnd;
        /** P4: giá gốc của máy; khác {@code priceVnd} khi giờ này rơi vào khung giờ. */
        private final Long listPriceVnd;
        /** P4: nhãn khung giờ đang áp; null = giá gốc. */
        private final String priceLabel;
        /**
         * Hạ-2 (A1): chỉ {@code GET /api/orders/{id}/reschedule-options} đặt; true = đổi đơn sang giờ này sẽ bị từ chối vì
         * giá khác giá đã chốt (cùng quy tắc với {@link BookingService#priceChanges}). Các API khác luôn false.
         */
        private final boolean priceDiffers;

        public Start(Instant start, Instant checkInBy, Instant freeUntil) {
            this(start, checkInBy, freeUntil, null, null, null);
        }

        public Start(Instant start, Instant checkInBy, Instant freeUntil, Long priceVnd, Long listPriceVnd, String priceLabel) {
            this(start, checkInBy, freeUntil, priceVnd, listPriceVnd, priceLabel, false);
        }

        public Start(Instant start, Instant checkInBy, Instant freeUntil, Long priceVnd, Long listPriceVnd, String priceLabel,
                     boolean priceDiffers) {
            this.start = start;
            this.checkInBy = checkInBy;
            this.freeUntil = freeUntil;
            this.priceVnd = priceVnd;
            this.listPriceVnd = listPriceVnd;
            this.priceLabel = priceLabel;
            this.priceDiffers = priceDiffers;
        }

        /** Bản sao với cờ {@link #priceDiffers}. */
        public Start withPriceDiffers(boolean differs) {
            return differs == priceDiffers ? this
                    : new Start(start, checkInBy, freeUntil, priceVnd, listPriceVnd, priceLabel, differs);
        }
    }

    /** Một khoảng máy trống trong ngày mà còn đặt được ít nhất một lượt. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Free {
        private final Instant from;
        private final Instant to;

        public Free(Instant from, Instant to) {
            this.from = from;
            this.to = to;
        }
    }

    /**
     * Giờ đặt được của một máy trong một ngày (giờ cửa hàng). {@code now} khác null: đặt ngay được (gửi đơn không kèm giờ để
     * máy chủ lấy phút hiện tại). {@code starts}: các giờ khác, xếp khít nhau. {@code message} khác null: cả ngày không đặt
     * được máy này, vì sao.
     */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class MachineDay {
        private final Option machine;
        private final LocalDate date;
        /** Thời gian tối đa một lượt giữ máy: check-in + bấm chạy + chu trình + lấy đồ + dọn máy. */
        private final int holdMinutes;
        private final String message;
        private final Start now;
        private final List<Start> starts;
        private final List<Free> free;

        public MachineDay(Option machine, LocalDate date, int holdMinutes, String message, Start now, List<Start> starts, List<Free> free) {
            this.machine = machine;
            this.date = date;
            this.holdMinutes = holdMinutes;
            this.message = message;
            this.now = now;
            this.starts = starts;
            this.free = free;
        }
    }

    /** Máy cần cho dịch vụ. */
    public static boolean needs(Order.Service service, Machine.Type type) {
        switch (service) {
            case WASH:
                return type == Machine.Type.WASHER;
            case DRY:
                return type == Machine.Type.DRYER;
            case WASH_DRY:
                return true;
            case LAUNDRY:
                return false;
            default:
                throw new IllegalStateException("Unexpected value: " + service);
        }
    }

    /** Máy còn đặt được cho giờ bắt đầu {@code start}; null = ngay bây giờ. */
    @Transactional(readOnly = true)
    public AdvanceResult advance(Order.Service service, Instant start, UUID washerHint, UUID ignoreOrderId) {
        if (start == null) start = floorMinute(clock.instant());
        StoreSettings s = store.settings();
        OrderPolicy p = OrderPolicy.from(s, s.getDepositPercent());
        List<Machine> sellable = new ArrayList<>();
        for (Machine m : machines.listInService()) {
            if (m.sellable()) {
                sellable.add(m);
            }
        }
        ScheduleSnapshot snap = support.snapshot(idsOf(sellable),
                start.minus(Duration.ofHours(1)), start.plus(Duration.ofHours(8)));
        Set<UUID> offline = devices.offlineMachines(idsOf(sellable), OrderJobs.OFFLINE_GRACE);
        Set<UUID> unchecked = support.drumUnchecked(idsOf(sellable));
        StoreCalendar cal = store.calendar();
        String timeProblem = timeProblem(s, start);
        com.laundry.machine.PriceProfileService.Pricer pricer = pricing.pricer();

        List<Machine> washers = new ArrayList<>();
        List<Machine> dryers = new ArrayList<>();
        for (Machine m : sellable) {
            if (m.getMachineType() == Machine.Type.WASHER) {
                washers.add(m);
            }
        }
        for (Machine m : sellable) {
            if (m.getMachineType() == Machine.Type.DRYER) {
                dryers.add(m);
            }
        }
        // Chu kỳ giặt: của máy giặt khách gợi ý; không có thì lấy chu kỳ dài nhất; không có máy giặt nào thì 0
        Machine hinted = null;
        for (Machine m : washers) {
            if (m.getId().equals(washerHint)) {
                hinted = m;
                break;
            }
        }
        int washCycle;
        if (hinted != null) {
            washCycle = hinted.getCycleMinutes();
        } else {
            Machine longest = null;
            for (Machine m : washers) {
                if (longest == null || m.getCycleMinutes() > longest.getCycleMinutes()) {
                    longest = m;
                }
            }
            washCycle = longest == null ? 0 : longest.getCycleMinutes();
        }

        List<Option> w = new ArrayList<>();
        List<Option> d = new ArrayList<>();
        if (needs(service, Machine.Type.WASHER)) {
            for (Machine m : washers) {
                Timeline.Window win = Timeline.firstLeg(start, m.getCycleMinutes(), p);
                w.add(option(m, win, timeProblem, cal, snap, washers, s.getAdvanceQuotaPercent(), ignoreOrderId, offline, unchecked, pricer));
            }
        }
        if (needs(service, Machine.Type.DRYER)) {
            for (Machine m : dryers) {
                Timeline.Window win = service == Order.Service.WASH_DRY
                        ? Timeline.dryerAfterWash(start, washCycle, m.getCycleMinutes(), p)
                        : Timeline.firstLeg(start, m.getCycleMinutes(), p);
                d.add(option(m, win, timeProblem, cal, snap, dryers, s.getAdvanceQuotaPercent(), ignoreOrderId, offline, unchecked, pricer));
            }
        }
        return new AdvanceResult(start, w, d);
    }

    /** Giờ đặt được trong ngày của mọi máy khách chọn được cho dịch vụ (giặt + sấy: máy giặt; máy sấy chọn sau). */
    @Transactional(readOnly = true)
    public List<MachineDay> daySchedule(Order.Service service, LocalDate day) {
        if (service == Order.Service.LAUNDRY) throw new BusinessException(ErrorCode.SERVICE_DISABLED);
        return days(service, day, null, null, null);
    }

    /** Giờ đặt được trong ngày của một máy (một chặng, không tính giặt + sấy). */
    @Transactional(readOnly = true)
    public MachineDay machineDay(UUID machineId, LocalDate day) {
        for (Machine m : machines.listInService()) {
            if (!m.getId().equals(machineId)) continue;
            Order.Service service = m.getMachineType() == Machine.Type.WASHER ? Order.Service.WASH : Order.Service.DRY;
            return days(service, day, machineId, null, null).get(0);
        }
        throw new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy máy");
    }

    /**
     * Đổi giờ, giữ nguyên máy của đơn: giờ đặt được của {@code machineId} (giặt + sấy: máy giặt, cùng máy sấy
     * {@code dryerId}); bỏ qua lượt đang giữ của chính đơn vì đổi xong thì nhả.
     */
    @Transactional(readOnly = true)
    public MachineDay rescheduleDay(Order.Service service, LocalDate day, UUID machineId, UUID dryerId, UUID orderId) {
        List<MachineDay> found = days(service, day, machineId, dryerId, orderId);
        if (found.isEmpty()) throw new BusinessException(ErrorCode.MACHINE_UNAVAILABLE, "Máy của đơn đang không dùng được");
        return found.get(0);
    }

    /** Dữ liệu chung để tính giờ của mọi máy trong một ngày, đọc một lần. */
    @RequiredArgsConstructor
    private static final class DayContext {
        final Order.Service service;
        final StoreSettings settings;
        final OrderPolicy policy;
        final StoreCalendar calendar;
        final ScheduleSnapshot snapshot;
        final List<Machine> sameType;
        final List<Machine> dryers;
        final UUID dryerId;
        final UUID ignoreOrderId;
        final Set<UUID> offline;
        final Set<UUID> unchecked;
        final com.laundry.machine.PriceProfileService.Pricer pricer;
    }

    private List<MachineDay> days(Order.Service service, LocalDate day, UUID machineId, UUID dryerId, UUID ignoreOrderId) {
        StoreSettings s = store.settings();
        StoreCalendar cal = store.calendar();
        Machine.Type type = service == Order.Service.DRY ? Machine.Type.DRYER : Machine.Type.WASHER;
        List<Machine> shown = new ArrayList<>();
        List<Machine> sameType = new ArrayList<>();
        List<Machine> dryers = new ArrayList<>();
        for (Machine m : machines.listInService()) {
            if (m.getMachineType() == type && (machineId == null ? m.sellable() : m.getId().equals(machineId))) shown.add(m);
            if (!m.sellable()) continue;
            if (m.getMachineType() == type) sameType.add(m);
            if (service == Order.Service.WASH_DRY && m.getMachineType() == Machine.Type.DRYER) dryers.add(m);
        }
        List<UUID> ids = idsOf(sameType);
        ids.addAll(idsOf(dryers));
        Instant dayStart = day.atStartOfDay(cal.zone()).toInstant();
        Instant dayEnd = day.plusDays(1).atStartOfDay(cal.zone()).toInstant();
        DayContext c = new DayContext(service, s, OrderPolicy.from(s, s.getDepositPercent()), cal,
                support.snapshot(ids, dayStart, dayEnd.plus(Duration.ofHours(24))), sameType, dryers, dryerId, ignoreOrderId,
                devices.offlineMachines(ids, OrderJobs.OFFLINE_GRACE), support.drumUnchecked(ids), pricing.pricer());
        boolean enabled = service == Order.Service.WASH ? s.isWashEnabled()
                : service == Order.Service.DRY ? s.isDryEnabled() : s.isWashDryEnabled();
        String closed = !store.readiness().isReady() ? "Cửa hàng chưa nhận đặt lịch"
                : enabled ? null
                : service == Order.Service.WASH ? "Cửa hàng đang tạm ngừng nhận đặt giặt"
                : service == Order.Service.DRY ? "Cửa hàng đang tạm ngừng nhận đặt sấy"
                : "Cửa hàng đang tạm ngừng nhận đặt giặt + sấy";
        List<MachineDay> out = new ArrayList<>();
        for (Machine m : shown) {
            String message = closed != null ? closed
                    : !m.sellable() ? "Máy này chưa nhận đặt trước"
                    : c.offline.contains(m.getId()) ? OFFLINE_REASON : null;
            out.add(message != null ? machineDay(m, day, c, message, null, List.of(), List.of()) : openDay(m, day, c));
        }
        return out;
    }

    /**
     * Giờ khít nhau của một máy: mỗi khoảng trống bắt đầu đúng lúc lượt trước hết giờ tối đa (hoặc giờ mở cửa), các giờ sau
     * cách nhau một lượt, thêm giờ vừa khít trước lượt kế tiếp. Danh sách không trôi theo đồng hồ; muốn dùng liền thì có
     * {@code now}. Giờ nào cũng qua đúng phép kiểm của lúc tạo đơn ({@link #blockedReason}).
     */
    private MachineDay openDay(Machine m, LocalDate day, DayContext c) {
        Instant now = floorMinute(clock.instant());
        Duration hold = hold(m, c.policy);
        List<ScheduleSnapshot.Busy> blocks = blocksOf(m, c);
        List<Instant> resume = resumeTimes(m, c);
        Start nowStart = null;
        List<Start> starts = new ArrayList<>();
        List<Free> free = new ArrayList<>();
        String reason = null;
        boolean openLater = false;
        for (Instant[] window : c.calendar.openWindows(day)) {
            if (!window[1].isAfter(now)) continue;
            openLater = true;
            Instant cursor = window[0];
            for (int i = 0; i <= blocks.size() && cursor.isBefore(window[1]); i++) {
                ScheduleSnapshot.Busy next = i < blocks.size() ? blocks.get(i) : null;
                Instant end = next == null ? null : next.getStart();
                if (end == null || end.isAfter(cursor)) {
                    Instant anchor = ceilMinute(cursor);
                    // Đặt ngay: phút hiện tại, hoặc phút kế tiếp khi lượt trước vừa hết giữa phút này.
                    Instant first = anchor.isAfter(now) ? anchor : now;
                    boolean current = !first.isAfter(now.plusSeconds(60)) && first.isBefore(window[1])
                            && (end == null || end.isAfter(first));
                    Start immediate = null;
                    if (nowStart == null && current) {
                        String why = blockedReason(m, first, c);
                        if (why == null) immediate = start(m, first, end, c);
                        else if (reason == null) reason = why;
                    }
                    if (immediate != null) nowStart = immediate;
                    Instant after = nowStart == null ? now : nowStart.getStart();
                    int before = starts.size();
                    Instant last = end == null ? null : floorMinute(end.minus(hold));
                    for (Instant t = anchor; t != null && t.isBefore(window[1]) && (last == null || !t.isAfter(last)); ) {
                        if (!t.isAfter(after)) {
                            t = t.plus(hold);
                            continue;
                        }
                        String why = blockedReason(m, t, c);
                        if (why == null) {
                            starts.add(start(m, t, end, c));
                            t = t.plus(hold);
                        } else {
                            if (reason == null) reason = why;
                            t = firstAfter(resume, t);
                        }
                    }
                    // Giờ vừa khít trước lượt sau: không để lại khoảng cuối ngắn hơn một lượt.
                    Instant latest = starts.size() > before ? starts.get(starts.size() - 1).getStart() : after;
                    if (last != null && !last.isBefore(anchor) && last.isAfter(latest) && last.isBefore(window[1])
                            && blockedReason(m, last, c) == null) {
                        starts.add(start(m, last, end, c));
                    }
                    if (immediate != null || starts.size() > before) {
                        free.add(new Free(first, end == null || end.isAfter(window[1]) ? window[1] : end));
                    }
                }
                if (next != null && next.getEnd().isAfter(cursor)) cursor = next.getEnd();
            }
        }
        String message = null;
        if (nowStart == null && starts.isEmpty()) {
            message = !openLater ? "Ngày này không còn giờ mở cửa"
                    : reason == null || reason.equals(BUSY_REASON) || reason.equals(HOURS_REASON)
                            ? "Không còn giờ trống trong ngày này" : reason;
        }
        return machineDay(m, day, c, message, nowStart, starts, free);
    }

    private MachineDay machineDay(Machine m, LocalDate day, DayContext c, String message, Start now, List<Start> starts,
                                  List<Free> free) {
        Instant availableAt = now != null ? now.getStart() : starts.isEmpty() ? null : starts.get(0).getStart();
        // Giá trên thẻ máy: giá của giờ sớm nhất đặt được; không còn giờ nào thì giá lúc này.
        TimePricing.Applied price = c.pricer.quote(m, availableAt != null ? availableAt : clock.instant());
        Option o = option(m, price, message == null, message, availableAt, now != null, null, c.unchecked.contains(m.getId()));
        return new MachineDay(o, day, (int) hold(m, c.policy).toMinutes(), message, now, starts, free);
    }

    private static Duration hold(Machine m, OrderPolicy p) {
        Timeline.Window w = Timeline.firstLeg(Instant.EPOCH, m.getCycleMinutes(), p);
        return Duration.between(w.getStart(), w.getEnd());
    }

    private static Start start(Machine m, Instant t, Instant end, DayContext c) {
        TimePricing.Applied price = c.pricer.quote(m, t);
        return new Start(t, t.plus(Timeline.minutes(c.policy.getGraceMinutes())), freeUntil(t, end, c.calendar),
                price.getPriceVnd(), price.getListPriceVnd(), price.getLabel());
    }

    /** Lựa chọn của máy với giá đã áp khung giờ. */
    private static Option option(Machine m, TimePricing.Applied price, boolean available, String reason, Instant availableAt,
                                 boolean availableNow, Instant freeUntil, boolean needsDrumCheck) {
        return new Option(m.getId(), m.getCode(), m.getDisplayName(), m.getMachineType(), m.getCapacityKg(), m.getCycleMinutes(),
                price.getPriceVnd(), available, reason, availableAt, availableNow, freeUntil, needsDrumCheck,
                price.getListPriceVnd(), price.getLabel());
    }

    /** Máy trống từ {@code t} tới lượt sau hoặc giờ đóng cửa, cái nào đến trước; null = hơn 24 giờ nữa mới hết trống. */
    private static Instant freeUntil(Instant t, Instant nextTurn, StoreCalendar cal) {
        Instant closing = cal.closingAfter(t);
        Instant until = nextTurn == null || (closing != null && closing.isBefore(nextTurn)) ? closing : nextTurn;
        return until == null || until.isAfter(t.plus(Duration.ofHours(24))) ? null : until;
    }

    /** Vì sao giờ {@code t} không đặt được máy này; null = được. Giặt + sấy: còn phải có máy sấy từ lúc giặt xong. */
    private String blockedReason(Machine m, Instant t, DayContext c) {
        String timeProblem = timeProblem(c.settings, t);
        int quota = c.settings.getAdvanceQuotaPercent();
        Option o = option(m, Timeline.firstLeg(t, m.getCycleMinutes(), c.policy), timeProblem, c.calendar, c.snapshot,
                c.sameType, quota, c.ignoreOrderId, c.offline, c.unchecked, c.pricer);
        if (!o.isAvailable() || c.service != Order.Service.WASH_DRY) return o.getReason();
        for (Machine d : c.dryers) {
            if (c.dryerId != null && !c.dryerId.equals(d.getId())) continue;
            if (option(d, Timeline.dryerAfterWash(t, m.getCycleMinutes(), d.getCycleMinutes(), c.policy), timeProblem, c.calendar,
                    c.snapshot, c.dryers, quota, c.ignoreOrderId, c.offline, c.unchecked, c.pricer).isAvailable()) return null;
        }
        // Mọi máy sấy mất kết nối thì đổi ngày không giúp gì: nói đúng lý do đó (HT7-08).
        boolean offline = false;
        for (Machine d : c.dryers) {
            if (c.dryerId != null && !c.dryerId.equals(d.getId())) continue;
            if (!c.offline.contains(d.getId())) return NO_DRYER_REASON;
            offline = true;
        }
        return offline ? DRYER_OFFLINE_REASON : NO_DRYER_REASON;
    }

    /** Những lúc máy không nhận lượt: lượt đang giữ và lịch nghỉ, theo giờ bắt đầu. */
    private static List<ScheduleSnapshot.Busy> blocksOf(Machine m, DayContext c) {
        List<ScheduleSnapshot.Busy> out = c.snapshot.of(m.getId(), c.ignoreOrderId);
        for (StoreCalendar.Closure x : c.calendar.closures()) {
            out.add(new ScheduleSnapshot.Busy(null, m.getId(), x.getStartsAt(), x.getEndsAt(), null, false));
        }
        out.sort(Comparator.comparing(ScheduleSnapshot.Busy::getStart));
        return out;
    }

    /**
     * Giờ bị chặn vì máy khác (hết hạn mức đặt trước, không còn máy sấy) chỉ mở lại khi một lượt nào đó kết thúc: các phút
     * cần thử tiếp, đã sắp thứ tự.
     */
    private static List<Instant> resumeTimes(Machine m, DayContext c) {
        Duration washed = Duration.between(Instant.EPOCH,
                Timeline.dryerAfterWash(Instant.EPOCH, m.getCycleMinutes(), 0, c.policy).getStart());
        List<Instant> out = new ArrayList<>();
        for (Machine x : c.sameType) {
            for (ScheduleSnapshot.Busy b : c.snapshot.of(x.getId(), c.ignoreOrderId)) out.add(ceilMinute(b.getEnd()));
        }
        for (Machine x : c.dryers) {
            for (ScheduleSnapshot.Busy b : c.snapshot.of(x.getId(), c.ignoreOrderId)) out.add(ceilMinute(b.getEnd().minus(washed)));
        }
        Collections.sort(out);
        return out;
    }

    private static Instant firstAfter(List<Instant> sorted, Instant t) {
        for (Instant x : sorted) {
            if (x.isAfter(t)) return x;
        }
        return null;
    }

    private static List<UUID> idsOf(List<Machine> list) {
        List<UUID> ids = new ArrayList<>();
        for (Machine m : list) {
            ids.add(m.getId());
        }
        return ids;
    }

    /**
     * Kiosk: mỗi máy rảnh ngay hay rảnh lúc nào (trong {@code kioskMaxWaitMinutes}). Giặt + sấy: máy sấy xét theo lúc giặt
     * xong muộn nhất, đúng khoảng sẽ giữ khi tạo đơn (UAT G31); {@code washerId} null = chưa chọn máy giặt.
     */
    @Transactional(readOnly = true)
    public List<Option> walkIn(Order.Service service, UUID washerId) {
        StoreSettings s = store.settings();
        OrderPolicy p = OrderPolicy.from(s, 100);
        Instant now = clock.instant();
        Instant latest = now.plus(Duration.ofMinutes(s.getKioskMaxWaitMinutes()));
        List<Machine> sellable = new ArrayList<>();
        for (Machine m : machines.listInService()) {
            if (m.sellable() && needs(service, m.getMachineType())) {
                sellable.add(m);
            }
        }
        ScheduleSnapshot snap = support.snapshot(idsOf(sellable), now.minusSeconds(3600),
                latest.plus(Duration.ofHours(8)));
        StoreCalendar cal = store.calendar();
        // Giặt + sấy: lúc bắt đầu giặt muộn nhất và chu kỳ của máy giặt đã chọn (chưa chọn: máy giặt lâu nhất, chạy ngay).
        Instant washStart = now.plus(Duration.ofMinutes(com.laundry.store.StoreSettings.PAYMENT_HOLD_MINUTES));
        int washMinutes = 0;
        // Lúc giặt xong sớm nhất (máy giặt đã chọn, chưa chọn thì máy giặt nhanh nhất): máy sấy chưa trống lúc đó là đang
        // có đồ khách trước, khách có thể phải chờ (UAT KIO-24).
        Instant washReady = now;
        int quickestWash = Integer.MAX_VALUE;
        for (Machine m : sellable) {
            if (service != Order.Service.WASH_DRY || m.getMachineType() != Machine.Type.WASHER) continue;
            if (m.getId().equals(washerId)) {
                washMinutes = m.getCycleMinutes();
                quickestWash = m.getCycleMinutes();
                Instant at = snap.earliestFree(m.getId(), now, latest, walkInLength(m.getCycleMinutes(), p));
                if (at != null && at.isAfter(now.plusSeconds(30))) {
                    washStart = at;
                    washReady = at;
                }
                break;
            }
            washMinutes = Math.max(washMinutes, m.getCycleMinutes());
            quickestWash = Math.min(quickestWash, m.getCycleMinutes());
        }
        Set<UUID> unchecked = support.drumUnchecked(idsOf(sellable));
        com.laundry.machine.PriceProfileService.Pricer pricer = pricing.pricer();
        List<Option> out = new ArrayList<>();
        for (Machine m : sellable) {
            boolean online = devices.isOnline(m.getId());
            if (!online || m.drumBlocked()) {
                out.add(option(m, pricer.quote(m, now), false, online ? DRUM_ITEMS_REASON : OFFLINE_REASON, null, false, null, false));
                continue;
            }
            if (service == Order.Service.WASH_DRY && m.getMachineType() == Machine.Type.DRYER) {
                Timeline.Window w = Timeline.dryerAfterWash(washStart, washMinutes, m.getCycleMinutes(), p);
                String busy = null;
                if (!snap.free(m.getId(), w.getStart(), w.getEnd(), null)) busy = "Máy đã có lượt khác lúc giặt xong";
                else if (!cal.fitsOpen(w.getStart(), w.getUnloadEnd())) busy = "Không kịp xong trước giờ đóng cửa";
                Instant at = busy == null ? w.getStart() : null;
                boolean freeWhenWashed = true;
                if (busy == null && quickestWash != Integer.MAX_VALUE) {
                    Instant washed = washReady.plus(Duration.ofMinutes(quickestWash));
                    Duration length = Duration.ofMinutes(p.getTransferMinutes() + m.getCycleMinutes() + p.getUnloadMinutes()
                            + p.getCleanupMinutes());
                    if (!snap.free(m.getId(), washed, washed.plus(length), null)) {
                        // Vẫn chọn được (khoảng giữ bi quan trống), nhưng báo lúc máy thật sự trống.
                        freeWhenWashed = false;
                        Instant freeAt = snap.earliestFree(m.getId(), washed, w.getStart(), length);
                        at = freeAt != null ? freeAt : w.getStart();
                    }
                }
                // Giá chặng sấy: tại giờ bắt đầu dự kiến của chặng sấy, như lúc tạo đơn (BookingService.createWalkIn).
                out.add(option(m, pricer.quote(m, w.getStart()), busy == null, busy, at, busy == null && freeWhenWashed, null,
                        unchecked.contains(m.getId())));
                continue;
            }
            Duration length = walkInLength(m.getCycleMinutes(), p);
            Instant at = snap.earliestFree(m.getId(), now, latest, length);
            // Phải chờ: hẹn phút tròn kế tiếp, để giờ in trên vé đúng là lúc check-in được.
            if (at != null && at.isAfter(now.plusSeconds(30)) && snap.free(m.getId(), ceilMinute(at), ceilMinute(at).plus(length), null)) {
                at = ceilMinute(at);
            }
            String reason = null;
            if (at == null) reason = "Máy đã có lượt khác, phải chờ hơn " + s.getKioskMaxWaitMinutes() + " phút";
            else if (!cal.fitsOpen(at, at.plus(length).minus(Timeline.minutes(p.getCleanupMinutes())))) {
                reason = "Không kịp xong trước giờ đóng cửa";
            }
            boolean ok = reason == null;
            Instant startAt = null;
            boolean startsNow = false;
            if (ok && at != null) {
                startAt = at;
                startsNow = !at.isAfter(now.plusSeconds(30));
            }
            // Bận quá giờ chờ: không chọn được nhưng vẫn báo lúc rảnh, để kiosk phân biệt máy bận với máy tạm ngưng (HT2-07).
            if (at == null) {
                Instant later = snap.earliestFree(m.getId(), latest, latest.plus(Duration.ofHours(6)), length);
                startAt = later == null ? null : ceilMinute(later);
            }
            // Dùng ngay: giá lúc này; phải chờ: giá tại giờ hẹn.
            Instant priceAt = startAt == null || startsNow ? now : startAt;
            out.add(option(m, pricer.quote(m, priceAt), ok, reason, startAt, startsNow,
                    !ok || startAt == null ? null : freeUntil(startAt, snap.nextStartAfter(m.getId(), startAt, null), cal),
                    unchecked.contains(m.getId())));
        }
        return out;
    }

    /** Đơn đặt ngay: thanh toán ≤ 5' + ân hạn + bấm START + chạy + lấy đồ + dọn. */
    public static Duration walkInLength(int cycleMinutes, OrderPolicy p) {
        return Timeline.minutes(com.laundry.store.StoreSettings.PAYMENT_HOLD_MINUTES + p.getGraceMinutes()
                + p.getStartWindowMinutes() + cycleMinutes + p.getUnloadMinutes() + p.getCleanupMinutes());
    }

    /** Lý do giờ T không đặt trước được (quá khứ, quá xa); null = được. */
    public String timeProblem(StoreSettings s, Instant start) {
        Instant now = clock.instant();
        if (start.isBefore(now.minusSeconds(60))) return "Giờ bắt đầu đã qua";
        if (start.isAfter(now.plus(Duration.ofHours(s.getMaxAdvanceBookingHours())))) {
            return "Chỉ đặt trước tối đa " + s.getMaxAdvanceBookingHours() + " giờ";
        }
        return null;
    }

    public void requireBookable(Option o) {
        if (!o.isAvailable()) throw new BusinessException(ErrorCode.MACHINE_UNAVAILABLE, "Máy " + o.getCode() + ": " + o.getReason());
    }

    private Option option(Machine m, Timeline.Window win, String timeProblem, StoreCalendar cal, ScheduleSnapshot snap,
                          List<Machine> sameType, int quotaPercent, UUID ignoreOrderId, Set<UUID> offline,
                          Set<UUID> unchecked, com.laundry.machine.PriceProfileService.Pricer pricer) {
        String reason = timeProblem;
        if (reason == null && offline.contains(m.getId())) reason = OFFLINE_REASON;
        // Nhân viên cất đồ trong ngày: chỉ đóng hôm nay, lịch các ngày sau vẫn nhận.
        if (reason == null && m.drumBlocked() && !win.getStart().atZone(cal.zone()).toLocalDate()
                .isAfter(clock.instant().atZone(cal.zone()).toLocalDate())) reason = DRUM_ITEMS_REASON;
        if (reason == null && !cal.fitsOpen(win.getStart(), win.getUnloadEnd())) reason = HOURS_REASON;
        if (reason == null && !snap.free(m.getId(), win.getStart(), win.getEnd(), ignoreOrderId)) reason = BUSY_REASON;
        if (reason == null) {
            int cap = Math.max(1, sameType.size() * quotaPercent / 100);
            int busy = snap.advanceBusyMachines(idsOf(sameType), win.getStart(), win.getEnd(), ignoreOrderId);
            if (busy >= cap) reason = "Đã hết chỗ đặt trước khung giờ này (dành cho khách tại cửa hàng)";
        }
        // Giá tại giờ bắt đầu dự kiến của chặng (chặng sấy sau giặt: giờ bắt đầu sấy).
        return option(m, pricer.quote(m, win.getStart()), reason == null, reason, reason == null ? win.getStart() : null, false, null,
                unchecked.contains(m.getId()));
    }

    static Instant floorMinute(Instant t) {
        return t.truncatedTo(ChronoUnit.MINUTES);
    }

    /** Phút tròn đầu tiên không sớm hơn {@code t}. */
    static Instant ceilMinute(Instant t) {
        Instant floor = floorMinute(t);
        return floor.equals(t) ? floor : floor.plusSeconds(60);
    }
}
