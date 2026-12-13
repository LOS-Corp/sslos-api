package com.laundry.order;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceCommandService;
import com.laundry.machine.Machine;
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

    static final int SLOT_MINUTES = 15;
    static final String OFFLINE_REASON = "Máy đang mất kết nối";

    private final MachineRepository machines;
    private final StoreService store;
    private final BookingSupport support;
    private final DeviceCommandService devices;
    private final Clock clock;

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

        public Option(UUID machineId, String code, String displayName, Machine.Type type, BigDecimal capacityKg, int cycleMinutes, Long priceVnd, boolean available, String reason, Instant availableAt, boolean availableNow) {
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

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Slot {
        private final Instant start;
        private final int washers;
        private final int dryers;
        private final boolean bookable;

        public Slot(Instant start, int washers, int dryers, boolean bookable) {
            this.start = start;
            this.washers = washers;
            this.dryers = dryers;
            this.bookable = bookable;
        }
    }

    /** Một giờ bắt đầu đặt được cùng máy đề xuất (combo: máy sấy tính theo đúng máy giặt đó). */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Suggestion {
        private final Instant start;
        private final Option washer;
        private final Option dryer;
        private final long totalVnd;

        public Suggestion(Instant start, Option washer, Option dryer, long totalVnd) {
            this.start = start;
            this.washer = washer;
            this.dryer = dryer;
            this.totalVnd = totalVnd;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class SuggestResult {
        private final Instant from;
        private final Instant to;
        private final List<Suggestion> suggestions;
        private final String message;

        public SuggestResult(Instant from, Instant to, List<Suggestion> suggestions, String message) {
            this.from = from;
            this.to = to;
            this.suggestions = suggestions;
            this.message = message;
        }
    }

    /** Một máy và giờ sớm nhất nó còn trống trong khoảng khách chọn; {@code start} null = không còn (lý do ở {@code machine.reason}). */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class MachineSlot {
        private final Option machine;
        private final Instant start;

        public MachineSlot(Option machine, Instant start) {
            this.machine = machine;
            this.start = start;
        }
    }

    /** Một mốc 15 phút của một máy; {@code reason} null = đặt được. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class MachineMark {
        private final Instant start;
        private final boolean available;
        private final String reason;

        public MachineMark(Instant start, boolean available, String reason) {
            this.start = start;
            this.available = available;
            this.reason = reason;
        }
    }

    /** Lịch một ngày của một máy. {@code message} khác null: cả ngày không đặt được máy này (vì sao), {@code marks} rỗng. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class MachineTimeline {
        private final UUID machineId;
        private final LocalDate date;
        private final int cycleMinutes;
        private final Long priceVnd;
        private final String message;
        private final List<MachineMark> marks;

        public MachineTimeline(UUID machineId, LocalDate date, int cycleMinutes, Long priceVnd, String message, List<MachineMark> marks) {
            this.machineId = machineId;
            this.date = date;
            this.cycleMinutes = cycleMinutes;
            this.priceVnd = priceVnd;
            this.message = message;
            this.marks = marks;
        }
    }

    /** Khoảng giờ khách chọn tối đa 24 giờ (quét từng mốc 15 phút như {@link #slots}). */
    static final int MAX_SUGGEST_HOURS = 24;

    /** Máy tốt nhất ở cùng giờ: rẻ nhất, rồi chạy nhanh nhất, rồi theo số hiệu. */
    private static final Comparator<Option> BEST = new Comparator<Option>() {
        @Override
        public int compare(Option a, Option b) {
            // Giá: máy chưa có giá xếp cuối
            Long priceA = a.getPriceVnd() == null ? Long.MAX_VALUE : a.getPriceVnd();
            Long priceB = b.getPriceVnd() == null ? Long.MAX_VALUE : b.getPriceVnd();
            int byPrice = priceA.compareTo(priceB);
            if (byPrice != 0) {
                return byPrice;
            }
            int byCycle = Integer.compare(a.getCycleMinutes(), b.getCycleMinutes());
            if (byCycle != 0) {
                return byCycle;
            }
            return a.getCode().compareTo(b.getCode());
        }
    };

    /** Máy trong khoảng giờ: giờ trống sớm nhất, rồi tải trọng, rồi số hiệu. */
    private static final Comparator<MachineSlot> BY_START_CAPACITY_CODE = new Comparator<MachineSlot>() {
        @Override
        public int compare(MachineSlot a, MachineSlot b) {
            int byStart = a.getStart().compareTo(b.getStart());
            if (byStart != 0) {
                return byStart;
            }
            int byCapacity = a.getMachine().getCapacityKg().compareTo(b.getMachine().getCapacityKg());
            if (byCapacity != 0) {
                return byCapacity;
            }
            return a.getMachine().getCode().compareTo(b.getMachine().getCode());
        }
    };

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

    @Transactional(readOnly = true)
    public AdvanceResult advance(Order.Service service, Instant start, UUID washerHint, UUID ignoreOrderId) {
        return advance(service, start, washerHint, ignoreOrderId, null);
    }

    /** {@code offline} null = đọc trạng thái kết nối ngay; {@link #slots} đọc một lần cho cả ngày. */
    private AdvanceResult advance(Order.Service service, Instant start, UUID washerHint, UUID ignoreOrderId,
                                  Set<UUID> offline) {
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
        if (offline == null) offline = devices.offlineMachines(idsOf(sellable), OrderJobs.OFFLINE_GRACE);
        StoreCalendar cal = store.calendar();
        String timeProblem = timeProblem(s, start);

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
                w.add(option(m, win, timeProblem, cal, snap, washers, s.getAdvanceQuotaPercent(), ignoreOrderId, offline));
            }
        }
        if (needs(service, Machine.Type.DRYER)) {
            for (Machine m : dryers) {
                Timeline.Window win = service == Order.Service.WASH_DRY
                        ? Timeline.dryerAfterWash(start, washCycle, m.getCycleMinutes(), p)
                        : Timeline.firstLeg(start, m.getCycleMinutes(), p);
                d.add(option(m, win, timeProblem, cal, snap, dryers, s.getAdvanceQuotaPercent(), ignoreOrderId, offline));
            }
        }
        return new AdvanceResult(start, w, d);
    }

    /** Các khung 15 phút của một ngày (giờ cửa hàng) còn đặt được. */
    @Transactional(readOnly = true)
    public List<Slot> slots(Order.Service service, LocalDate day) {
        StoreCalendar cal = store.calendar();
        Instant now = clock.instant();
        List<UUID> inService = new ArrayList<>();
        for (Machine m : machines.listInService()) {
            inService.add(m.getId());
        }
        Set<UUID> offline = devices.offlineMachines(inService, OrderJobs.OFFLINE_GRACE);
        List<Slot> out = new ArrayList<>();
        for (Instant[] window : cal.openWindows(day)) {
            Instant t = roundUp(window[0].isBefore(now) ? now : window[0]);
            while (t.isBefore(window[1])) {
                AdvanceResult r = advance(service, t, null, null, offline);
                int wc = countAvailable(r.getWashers());
                int dc = countAvailable(r.getDryers());
                boolean ok;
                switch (service) {
                    case WASH:
                        ok = wc > 0;
                        break;
                    case DRY:
                        ok = dc > 0;
                        break;
                    case WASH_DRY:
                        ok = wc > 0 && dc > 0;
                        break;
                    case LAUNDRY:
                        ok = false;
                        break;
                    default:
                        throw new IllegalStateException("Unexpected value: " + service);
                }
                out.add(new Slot(t, wc, dc, ok));
                t = t.plus(Duration.ofMinutes(SLOT_MINUTES));
            }
        }
        return out;
    }

    /**
     * Lịch một ngày (giờ cửa hàng) của một máy theo mốc 15 phút, để khách xem rồi đặt đúng máy đó (một chặng, không tính giặt
     * + sấy). Cùng điều kiện với {@link #advance} nên mốc "đặt được" ở đây là mốc tạo đơn được; đọc lượt giữ máy một lần cho
     * cả ngày.
     */
    @Transactional(readOnly = true)
    public MachineTimeline machineTimeline(UUID machineId, LocalDate day) {
        Machine machine = null;
        List<Machine> inService = machines.listInService();
        for (Machine m : inService) {
            if (m.getId().equals(machineId)) machine = m;
        }
        if (machine == null) throw new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy máy");
        StoreSettings s = store.settings();
        boolean washer = machine.getMachineType() == Machine.Type.WASHER;
        String message = null;
        if (!store.readiness().isReady()) message = "Cửa hàng chưa nhận đặt lịch";
        else if (!machine.sellable()) message = "Máy này chưa nhận đặt trước";
        else if (!(washer ? s.isWashEnabled() : s.isDryEnabled())) {
            message = washer ? "Cửa hàng đang tạm ngừng nhận đặt giặt" : "Cửa hàng đang tạm ngừng nhận đặt sấy";
        }
        List<MachineMark> marks = new ArrayList<>();
        if (message != null) return timeline(machine, day, message, marks);

        List<Machine> sameType = new ArrayList<>();
        for (Machine m : inService) {
            if (m.sellable() && m.getMachineType() == machine.getMachineType()) sameType.add(m);
        }
        StoreCalendar cal = store.calendar();
        OrderPolicy p = OrderPolicy.from(s, s.getDepositPercent());
        Instant now = clock.instant();
        Set<UUID> offline = devices.offlineMachines(idsOf(sameType), OrderJobs.OFFLINE_GRACE);
        for (Instant[] window : cal.openWindows(day)) {
            Instant from = roundUp(window[0].isBefore(now) ? now : window[0]);
            if (!from.isBefore(window[1])) continue;
            ScheduleSnapshot snap = support.snapshot(idsOf(sameType), from.minus(Duration.ofHours(1)),
                    window[1].plus(Duration.ofHours(8)));
            for (Instant t = from; t.isBefore(window[1]); t = t.plus(Duration.ofMinutes(SLOT_MINUTES))) {
                Option o = option(machine, Timeline.firstLeg(t, machine.getCycleMinutes(), p), timeProblem(s, t), cal, snap,
                        sameType, s.getAdvanceQuotaPercent(), null, offline);
                marks.add(new MachineMark(t, o.isAvailable(), o.getReason()));
            }
        }
        return timeline(machine, day, marks.isEmpty() ? "Ngày này không còn giờ mở cửa" : null, marks);
    }

    private static MachineTimeline timeline(Machine m, LocalDate day, String message, List<MachineMark> marks) {
        return new MachineTimeline(m.getId(), day, m.getCycleMinutes(), m.getPriceVnd(), message, marks);
    }

    /**
     * Khách chọn khoảng giờ có thể đến [{@code from}, {@code to}]; trả các giờ bắt đầu sớm nhất (mốc 15 phút) còn đủ máy,
     * mỗi giờ kèm máy tốt nhất, không trùng lượt khác (cùng kiểm tra với {@link #advance}). Tối đa {@code limit} giờ.
     */
    @Transactional(readOnly = true)
    public SuggestResult suggest(Order.Service service, Instant from, Instant to, int limit) {
        return suggest(service, from, to, limit, null, null, null);
    }

    /**
     * Như trên nhưng chỉ xét đúng máy {@code washerId}/{@code dryerId} khi có (đổi giờ giữ nguyên máy), và bỏ qua lượt
     * của đơn {@code ignoreOrderId} (lượt cũ sẽ được nhả khi đổi).
     */
    @Transactional(readOnly = true)
    public SuggestResult suggest(Order.Service service, Instant from, Instant to, int limit, UUID washerId, UUID dryerId,
                                 UUID ignoreOrderId) {
        if (service == Order.Service.LAUNDRY) throw new BusinessException(ErrorCode.SERVICE_DISABLED);
        if (from == null || to == null || to.isBefore(from)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Giờ kết thúc phải sau giờ bắt đầu");
        }
        if (Duration.between(from, to).toHours() > MAX_SUGGEST_HOURS) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Chọn khoảng giờ tối đa " + MAX_SUGGEST_HOURS + " giờ");
        }
        Instant now = clock.instant();
        List<Suggestion> out = new ArrayList<>();
        int max = Math.max(1, Math.min(limit, 10));
        for (Instant t = roundUp(from.isBefore(now) ? now : from); !t.isAfter(to) && out.size() < max;
             t = t.plus(Duration.ofMinutes(SLOT_MINUTES))) {
            Suggestion s = bestAt(service, t, washerId, dryerId, ignoreOrderId);
            if (s != null) out.add(s);
        }
        String message = out.isEmpty() ? "Không còn máy trống trong khoảng giờ này; thử khoảng khác hoặc ngày khác" : null;
        return new SuggestResult(from, to, out, message);
    }

    /**
     * Khách chọn khoảng giờ có thể đến rồi tự chọn máy: mỗi máy cần cho dịch vụ kèm giờ sớm nhất (mốc 15 phút) nó còn trống
     * trong khoảng, không trùng lượt khác. Combo giặt + sấy: máy giặt chỉ tính là trống khi lúc đó còn máy sấy cho nó
     * (máy sấy chọn sau, theo giờ của máy giặt). Máy trống xếp trước theo giờ, rồi tải trọng.
     */
    @Transactional(readOnly = true)
    public List<MachineSlot> machineWindow(Order.Service service, Instant from, Instant to) {
        if (service == Order.Service.LAUNDRY) throw new BusinessException(ErrorCode.SERVICE_DISABLED);
        if (from == null || to == null || to.isBefore(from)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Giờ kết thúc phải sau giờ bắt đầu");
        }
        if (Duration.between(from, to).toHours() > MAX_SUGGEST_HOURS) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Chọn khoảng giờ tối đa " + MAX_SUGGEST_HOURS + " giờ");
        }
        Machine.Type type = service == Order.Service.DRY ? Machine.Type.DRYER : Machine.Type.WASHER;
        java.util.Map<UUID, MachineSlot> found = new java.util.LinkedHashMap<>();
        java.util.Map<UUID, Option> lastSeen = new java.util.LinkedHashMap<>();
        Instant now = clock.instant();
        for (Instant t = roundUp(from.isBefore(now) ? now : from); !t.isAfter(to); t = t.plus(Duration.ofMinutes(SLOT_MINUTES))) {
            AdvanceResult r = advance(service, t, null, null);
            List<Option> list = type == Machine.Type.DRYER ? r.getDryers() : r.getWashers();
            for (Option o : list) {
                if (found.containsKey(o.getMachineId())) continue;
                lastSeen.put(o.getMachineId(), o);
                if (!o.isAvailable()) continue;
                if (service == Order.Service.WASH_DRY
                        && !anyAvailable(advance(service, t, o.getMachineId(), null).getDryers())) {
                    continue;
                }
                found.put(o.getMachineId(), new MachineSlot(o, t));
            }
            if (!lastSeen.isEmpty() && found.size() == lastSeen.size()) break;
        }
        List<MachineSlot> out = new ArrayList<>(found.values());
        Collections.sort(out, BY_START_CAPACITY_CODE);
        for (Option o : lastSeen.values()) {
            if (found.containsKey(o.getMachineId())) continue;
            String reason = o.getReason() != null && !o.isAvailable() && (o.getReason().startsWith("Chỉ đặt") || OFFLINE_REASON.equals(o.getReason())) ? o.getReason()
                    : service == Order.Service.WASH_DRY ? "Không còn máy giặt + máy sấy trống trong khoảng giờ này"
                    : "Không còn trống trong khoảng giờ này";
            out.add(new MachineSlot(new Option(o.getMachineId(), o.getCode(), o.getDisplayName(), o.getType(), o.getCapacityKg(), o.getCycleMinutes(),
                    o.getPriceVnd(), false, reason, null, false), null));
        }
        return out;
    }

    private Suggestion bestAt(Order.Service service, Instant t, UUID washerId, UUID dryerId, UUID ignoreOrderId) {
        AdvanceResult r = advance(service, t, washerId, ignoreOrderId);
        switch (service) {
            case WASH: {
                Option w = bestOf(r.getWashers(), washerId);
                if (w == null) {
                    return null;
                }
                return new Suggestion(t, w, null, price(w));
            }
            case DRY: {
                Option d = bestOf(r.getDryers(), dryerId);
                if (d == null) {
                    return null;
                }
                return new Suggestion(t, null, d, price(d));
            }
            case WASH_DRY: {
                // Thử từng máy giặt theo thứ tự tốt nhất; máy sấy tính theo đúng máy giặt đó
                List<Option> washerCandidates = usable(r.getWashers(), washerId);
                Collections.sort(washerCandidates, BEST);
                for (Option w : washerCandidates) {
                    List<Option> dryersForWasher = advance(service, t, w.getMachineId(), ignoreOrderId).getDryers();
                    Option d = bestOf(dryersForWasher, dryerId);
                    if (d != null) {
                        return new Suggestion(t, w, d, price(w) + price(d));
                    }
                }
                return null;
            }
            case LAUNDRY:
                return null;
            default:
                throw new IllegalStateException("Unexpected value: " + service);
        }
    }

    /** Máy còn trống và đúng máy yêu cầu (nếu có), giữ nguyên thứ tự. */
    private static List<Option> usable(List<Option> options, UUID wantedId) {
        List<Option> out = new ArrayList<>();
        for (Option o : options) {
            if (o.isAvailable() && (wantedId == null || o.getMachineId().equals(wantedId))) {
                out.add(o);
            }
        }
        return out;
    }

    /** Máy tốt nhất (theo {@link #BEST}) trong các máy dùng được; hòa thì giữ máy đứng trước; null = không có. */
    private static Option bestOf(List<Option> options, UUID wantedId) {
        Option best = null;
        for (Option o : usable(options, wantedId)) {
            if (best == null || BEST.compare(best, o) > 0) {
                best = o;
            }
        }
        return best;
    }

    private static int countAvailable(List<Option> options) {
        int count = 0;
        for (Option o : options) {
            if (o.isAvailable()) {
                count++;
            }
        }
        return count;
    }

    private static boolean anyAvailable(List<Option> options) {
        for (Option o : options) {
            if (o.isAvailable()) {
                return true;
            }
        }
        return false;
    }

    private static List<UUID> idsOf(List<Machine> list) {
        List<UUID> ids = new ArrayList<>();
        for (Machine m : list) {
            ids.add(m.getId());
        }
        return ids;
    }

    private static long price(Option o) {
        return o.getPriceVnd() == null ? 0 : o.getPriceVnd();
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
        for (Machine m : sellable) {
            if (service != Order.Service.WASH_DRY || m.getMachineType() != Machine.Type.WASHER) continue;
            if (m.getId().equals(washerId)) {
                washMinutes = m.getCycleMinutes();
                Instant at = snap.earliestFree(m.getId(), now, latest, walkInLength(m.getCycleMinutes(), p));
                if (at != null && at.isAfter(now.plusSeconds(30))) washStart = at;
                break;
            }
            washMinutes = Math.max(washMinutes, m.getCycleMinutes());
        }
        List<Option> out = new ArrayList<>();
        for (Machine m : sellable) {
            if (!devices.isOnline(m.getId())) {
                out.add(new Option(m.getId(), m.getCode(), m.getDisplayName(), m.getMachineType(), m.getCapacityKg(), m.getCycleMinutes(),
                        m.getPriceVnd(), false, "Máy đang mất kết nối", null, false));
                continue;
            }
            if (service == Order.Service.WASH_DRY && m.getMachineType() == Machine.Type.DRYER) {
                Timeline.Window w = Timeline.dryerAfterWash(washStart, washMinutes, m.getCycleMinutes(), p);
                String busy = null;
                if (!snap.free(m.getId(), w.getStart(), w.getEnd(), null)) busy = "Máy đã có lượt khác lúc giặt xong";
                else if (!cal.fitsOpen(w.getStart(), w.getUnloadEnd())) busy = "Không kịp xong trước giờ đóng cửa";
                out.add(new Option(m.getId(), m.getCode(), m.getDisplayName(), m.getMachineType(), m.getCapacityKg(), m.getCycleMinutes(),
                        m.getPriceVnd(), busy == null, busy, busy == null ? w.getStart() : null, busy == null));
                continue;
            }
            Duration length = walkInLength(m.getCycleMinutes(), p);
            Instant at = snap.earliestFree(m.getId(), now, latest, length);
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
            out.add(new Option(m.getId(), m.getCode(), m.getDisplayName(), m.getMachineType(), m.getCapacityKg(), m.getCycleMinutes(),
                    m.getPriceVnd(), ok, reason, startAt, startsNow));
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
                          List<Machine> sameType, int quotaPercent, UUID ignoreOrderId, Set<UUID> offline) {
        String reason = timeProblem;
        if (reason == null && offline.contains(m.getId())) reason = OFFLINE_REASON;
        if (reason == null && !cal.fitsOpen(win.getStart(), win.getUnloadEnd())) reason = "Ngoài giờ mở cửa hoặc không kịp xong trước giờ đóng";
        if (reason == null && !snap.free(m.getId(), win.getStart(), win.getEnd(), ignoreOrderId)) reason = "Máy đã có lượt";
        if (reason == null) {
            int cap = Math.max(1, sameType.size() * quotaPercent / 100);
            int busy = snap.advanceBusyMachines(idsOf(sameType), win.getStart(), win.getEnd(), ignoreOrderId);
            if (busy >= cap) reason = "Đã hết chỗ đặt trước khung giờ này (dành cho khách tại cửa hàng)";
        }
        return new Option(m.getId(), m.getCode(), m.getDisplayName(), m.getMachineType(), m.getCapacityKg(), m.getCycleMinutes(),
                m.getPriceVnd(), reason == null, reason, reason == null ? win.getStart() : null, false);
    }

    private static Instant roundUp(Instant t) {
        Instant floor = t.truncatedTo(ChronoUnit.HOURS);
        while (floor.isBefore(t)) floor = floor.plus(Duration.ofMinutes(SLOT_MINUTES));
        return floor;
    }
}
