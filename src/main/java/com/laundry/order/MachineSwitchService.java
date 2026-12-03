package com.laundry.order;

import com.laundry.common.Money;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceCommandService;
import com.laundry.issue.IssueReport;
import com.laundry.issue.IssueReportRepository;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.payment.PaymentEvents;
import com.laundry.payment.PaymentIntent;
import com.laundry.payment.PaymentService;
import com.laundry.refund.Refund;
import com.laundry.refund.RefundService;
import com.laundry.store.StoreSettings;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Khách tự đổi máy cho một lượt chưa chạy (app, web hoặc kiosk):
 * <ul>
 *   <li>{@code BROKEN} (máy bị hư): miễn phí, chỉ sang máy cùng loại <b>cùng giá hoặc rẻ hơn</b> (rẻ hơn thì hoàn chênh
 *       vào ví) để không ai khai hư mà lên máy lớn miễn phí; tự tạo ticket "Máy lỗi" để cửa hàng kiểm tra máy cũ.</li>
 *   <li>{@code UPSIZE} (muốn máy lớn hơn): chỉ sang máy cùng loại <b>tải trọng lớn hơn</b>; giá cao hơn thì trả phần chênh
 *       (phiếu thu MACHINE_UPGRADE), tiền về mới chuyển máy. Lúc đó máy không còn trống thì hoàn phần chênh.</li>
 * </ul>
 * Máy mới phải đang online và trống trong khoảng giữ máy của lượt. Lượt đã kích hoạt trở về chờ kích hoạt: khách quét
 * lại vé ở kiosk để bắt đầu trên máy mới.
 * <p>Lượt <b>bị gián đoạn</b> (máy hỏng khi đang chạy, §12): khách tự chọn <b>chạy lại miễn phí</b> trên máy khác cùng
 * loại đang trống (giá nào cũng được, lỗi của cửa hàng; máy mới được kích hoạt ngay) hoặc <b>hoàn 100%</b> lượt đó.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class MachineSwitchService {

    private final MachineSwitchRepository switches;
    private final OrderRepository orders;
    private final OrderLegRepository legs;
    private final MachineRepository machines;
    private final BookingSupport support;
    private final ReassignmentService reassignment;
    private final DeviceCommandService devices;
    private final PaymentService payments;
    private final RefundService refunds;
    private final IssueReportRepository issues;
    private final OrderEventLog events;
    private final BookingService booking;
    private final java.time.Clock clock;

    /** Một máy đổi sang được; {@code priceDiff} > 0 là khách trả thêm, < 0 là được hoàn. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Option {
        private final UUID machineId;
        private final String code;
        private final String displayName;
        private final Machine.Type type;
        private final BigDecimal capacityKg;
        private final int cycleMinutes;
        private final long priceVnd;
        private final long priceDiff;

        public Option(UUID machineId, String code, String displayName, Machine.Type type, BigDecimal capacityKg, int cycleMinutes, long priceVnd, long priceDiff) {
            this.machineId = machineId;
            this.code = code;
            this.displayName = displayName;
            this.type = type;
            this.capacityKg = capacityKg;
            this.cycleMinutes = cycleMinutes;
            this.priceVnd = priceVnd;
            this.priceDiff = priceDiff;
        }
    }

    /** Kết quả đổi: đã đổi ngay ({@code intent} null) hoặc chờ khách trả phần chênh qua {@code intent}. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Result {
        private final Order order;
        private final MachineSwitch change;
        private final PaymentIntent intent;

        public Result(Order order, MachineSwitch change, PaymentIntent intent) {
            this.order = order;
            this.change = change;
            this.intent = intent;
        }
    }

    /** Ai yêu cầu: khách có tài khoản ({@code customerId}) hoặc kiosk ({@code kioskId}). */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Requester {
        private final UUID customerId;
        private final UUID kioskId;

        public Requester(UUID customerId, UUID kioskId) {
            this.customerId = customerId;
            this.kioskId = kioskId;
        }
    }

    @Transactional(readOnly = true)
    public List<Option> options(UUID orderId, int legNo, MachineSwitch.Reason reason, Requester who) {
        Order o = orders.findById(orderId).filter(x -> owns(x, who)).orElseThrow(() -> BusinessException.notFound("đơn"));
        OrderLeg leg = switchableLeg(o, legNo, false, reason);
        return leg.getStatus() == OrderLeg.Status.INTERRUPTED ? rerunCandidates(o, leg) : candidates(o, leg, reason);
    }

    @Transactional
    public Result change(UUID orderId, int legNo, UUID machineId, MachineSwitch.Reason reason, boolean useWallet, Requester who) {
        support.lockSchedule();
        Order o = orders.lock(orderId).filter(x -> owns(x, who)).orElseThrow(() -> BusinessException.notFound("đơn"));
        OrderLeg leg = switchableLeg(o, legNo, true, reason);
        if (leg.getStatus() == OrderLeg.Status.INTERRUPTED) return rerun(o, leg, machineId, who);
        Option target = candidates(o, leg, reason).stream().filter(c -> c.getMachineId().equals(machineId)).findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.MACHINE_UNAVAILABLE,
                        reason == MachineSwitch.Reason.BROKEN
                                ? "Máy này không đổi được: chọn máy cùng loại, cùng giá hoặc rẻ hơn đang trống"
                                : "Máy này không đổi được: chọn máy lớn hơn đang trống"));
        // Yêu cầu nâng cấp trước đó của lượt này (chưa trả) không còn dùng.
        switches.findByOrderLegIdAndStatus(leg.getId(), MachineSwitch.Status.PENDING_PAYMENT)
                .forEach(s -> s.setStatus(MachineSwitch.Status.EXPIRED));

        MachineSwitch change = new MachineSwitch();
        change.setOrderId(o.getId());
        change.setOrderLegId(leg.getId());
        change.setReason(reason);
        change.setFromMachineId(leg.getMachineId());
        change.setToMachineId(machineId);
        change.setPriceDiff(Math.max(0, target.getPriceDiff()));
        change.setKioskId(who.getKioskId());
        change.setRequestedBy(who.getCustomerId());

        if (target.getPriceDiff() <= 0) {
            apply(o, leg, change);
            switches.saveAndFlush(change);
            return new Result(o, change, null);
        }
        change.setStatus(MachineSwitch.Status.PENDING_PAYMENT);
        switches.saveAndFlush(change);
        PaymentIntent intent = payments.create(o, PaymentIntent.Purpose.MACHINE_UPGRADE, target.getPriceDiff(), useWallet,
                clock.instant().plus(Duration.ofMinutes(StoreSettings.PAYMENT_HOLD_MINUTES)));
        change.setPaymentIntentId(intent.getId());
        if (intent.getStatus() == PaymentIntent.Status.PAID) paid(change, o);   // ví trả đủ
        return new Result(o, change, intent);
    }

    @EventListener
    public void onPaid(PaymentEvents.IntentPaid e) {
        if (e.getPurpose() != PaymentIntent.Purpose.MACHINE_UPGRADE) return;
        switches.findByPaymentIntentId(e.getIntentId()).filter(s -> s.getStatus() == MachineSwitch.Status.PENDING_PAYMENT)
                .ifPresent(s -> {
                    support.lockSchedule();
                    paid(s, orders.lock(e.getOrderId()).orElseThrow());
                });
    }

    @EventListener
    @Transactional
    public void onExpired(PaymentEvents.IntentExpired e) {
        if (e.getPurpose() != PaymentIntent.Purpose.MACHINE_UPGRADE) return;
        switches.findByPaymentIntentId(e.getIntentId()).filter(s -> s.getStatus() == MachineSwitch.Status.PENDING_PAYMENT)
                .ifPresent(s -> s.setStatus(MachineSwitch.Status.EXPIRED));
    }

    /** Tiền chênh đã về: chuyển máy nếu lượt và máy mới vẫn hợp lệ, không thì hoàn phần chênh. */
    private void paid(MachineSwitch change, Order o) {
        if (change.getStatus() != MachineSwitch.Status.PENDING_PAYMENT) return;
        OrderLeg leg = legs.lock(change.getOrderLegId()).orElseThrow();
        o.setTotalAmount(o.getTotalAmount() + change.getPriceDiff());
        String problem = !o.isOpen() || !leg.notStarted() ? "Lượt đã chạy hoặc đơn đã kết thúc"
                : !leg.getMachineId().equals(change.getFromMachineId()) ? "Lượt đã được chuyển sang máy khác"
                : !available(o, leg, change.getToMachineId()) ? "Máy đã có người dùng" : null;
        if (problem != null) {
            change.setStatus(MachineSwitch.Status.FAILED);
            change.setNote(problem);
            o.setTotalAmount(o.getTotalAmount() - change.getPriceDiff());
            refunds.auto(o, change.getPriceDiff(), Refund.Reason.EXCEPTION, "Không đổi được máy: " + problem);
            events.record(o.getId(), "MACHINE_SWITCH_FAILED", o.getStatus(), o.getStatus(), Map.of("why", problem));
            orders.saveAndFlush(o);
            return;
        }
        Machine target = machines.findById(change.getToMachineId()).orElseThrow();
        leg.setPriceAmount(target.getPriceVnd());
        apply(o, leg, change);
    }

    private void apply(Order o, OrderLeg leg, MachineSwitch change) {
        Machine target = machines.findById(change.getToMachineId()).orElseThrow();
        String from = machines.findById(leg.getMachineId()).map(Machine::getCode).orElse("?");
        var r = support.reservation(leg);
        Instant now = clock.instant();
        Instant start = r.getStartsAt().isBefore(now) ? now : r.getStartsAt();
        support.move(leg, target.getId(), start, r.getEndsAt());
        long refund = reassignment.applyMachine(o, leg, target);
        change.setStatus(MachineSwitch.Status.APPLIED);
        change.setAppliedAt(now);
        orders.saveAndFlush(o);
        events.record(o.getId(), "MACHINE_SWITCHED_BY_CUSTOMER", o.getStatus(), o.getStatus(), Map.of(
                "legNo", leg.getLegNo(), "from", from, "to", target.getCode(), "reason", change.getReason().name(),
                "paid", change.getPriceDiff(), "refund", refund));
        if (change.getReason() == MachineSwitch.Reason.BROKEN) reportBroken(o, change, from);
    }

    /** Khách báo máy hư khi đổi: tạo ticket "Máy lỗi" tới cửa hàng để kiểm tra máy cũ. */
    private void reportBroken(Order o, MachineSwitch change, String fromCode) {
        IssueReport r = new IssueReport();
        r.setReporterId(change.getRequestedBy());
        r.setKioskId(change.getKioskId());
        r.setReporterRole(IssueReport.ReporterRole.CUSTOMER);
        r.setCategory(IssueReport.Category.MACHINE_ERROR);
        r.setTarget(IssueReport.routeFor(IssueReport.Category.MACHINE_ERROR, IssueReport.ReporterRole.CUSTOMER));
        r.setMachineId(change.getFromMachineId());
        r.setOrderId(o.getId());
        r.setDescription("Khách đổi máy vì máy " + fromCode + " bị hư (đơn " + o.getCode() + "). Kiểm tra lại máy.");
        issues.save(r);
    }

    private List<Option> candidates(Order o, OrderLeg leg, MachineSwitch.Reason reason) {
        long current = leg.getPriceAmount();
        return machines.findByMachineTypeOrderByDisplayOrderAscCodeAsc(leg.getMachineType()).stream()
                .filter(Machine::sellable).filter(m -> !m.getId().equals(leg.getMachineId()))
                .filter(m -> reason == MachineSwitch.Reason.BROKEN
                        ? m.getPriceVnd() <= current
                        : m.getCapacityKg().compareTo(leg.getCapacityKg()) > 0)
                .filter(m -> available(o, leg, m.getId()))
                .map(m -> new Option(m.getId(), m.getCode(), m.getDisplayName(), m.getMachineType(), m.getCapacityKg(),
                        m.getCycleMinutes(), m.getPriceVnd(), m.getPriceVnd() - current))
                // Máy hư: cùng giá trước. Lớn hơn: rẻ nhất (gần nhất) trước.
                .sorted(reason == MachineSwitch.Reason.BROKEN
                        ? Comparator.comparingLong((Option x) -> -x.getPriceDiff()).thenComparing(Option::getCode)
                        : Comparator.comparingLong(Option::getPriceDiff).thenComparing(Option::getCapacityKg).thenComparing(Option::getCode))
                .toList();
    }

    /** Máy chạy lại được cho lượt bị gián đoạn: cùng loại, online, khác máy vừa hỏng, trống từ bây giờ tới hết khung chạy lại. */
    private List<Option> rerunCandidates(Order o, OrderLeg leg) {
        Instant now = clock.instant();
        return machines.findByMachineTypeOrderByDisplayOrderAscCodeAsc(leg.getMachineType()).stream()
                .filter(Machine::sellable).filter(m -> !m.getId().equals(leg.getMachineId()))
                .filter(m -> devices.isOnline(m.getId()))
                .filter(m -> support.snapshot(List.of(m.getId()), now, rerunEnd(o, m, now)).free(m.getId(), now, rerunEnd(o, m, now), o.getId()))
                .map(m -> new Option(m.getId(), m.getCode(), m.getDisplayName(), m.getMachineType(), m.getCapacityKg(),
                        m.getCycleMinutes(), m.getPriceVnd(), 0))
                .sorted(Comparator.comparing(Option::getCapacityKg).thenComparing(Option::getCode))
                .toList();
    }

    private Instant rerunEnd(Order o, Machine m, Instant now) {
        OrderPolicy p = support.policy(o);
        return now.plus(Duration.ofMinutes(p.getStartWindowMinutes() + m.getCycleMinutes() + p.getUnloadMinutes() + p.getCleanupMinutes()));
    }

    /** Máy hỏng giữa chừng: chạy lại miễn phí trên máy khác ngay bây giờ (như nhân viên làm ở §12), kích hoạt luôn. */
    private Result rerun(Order o, OrderLeg leg, UUID machineId, Requester who) {
        Option target = rerunCandidates(o, leg).stream().filter(c -> c.getMachineId().equals(machineId)).findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.MACHINE_UNAVAILABLE, "Máy này không còn trống, chọn máy khác"));
        Machine m = machines.findById(target.getMachineId()).orElseThrow();
        UUID fromId = leg.getMachineId();
        String from = machines.findById(fromId).map(Machine::getCode).orElse("?");
        OrderPolicy p = support.policy(o);
        Instant now = clock.instant();
        support.reservation(leg).setActive(true);
        support.move(leg, m.getId(), now, rerunEnd(o, m, now));
        leg.setStatus(OrderLeg.Status.SCHEDULED);
        leg.setCycleMinutes(m.getCycleMinutes());
        leg.setCapacityKg(m.getCapacityKg());
        leg.setStartedAt(null);
        leg.setFinishedAt(null);
        leg.setStartDeadlineAt(now.plus(Duration.ofMinutes(p.getStartWindowMinutes())));
        legs.flush();
        ActivationService.Result r = booking.activateCurrentLeg(o,
                who.getKioskId() != null ? com.laundry.device.DeviceCommand.Source.KIOSK : com.laundry.device.DeviceCommand.Source.SYSTEM,
                who.getKioskId(), "Khách chạy lại sau sự cố máy " + from);
        if (!r.isOk()) throw new BusinessException(ErrorCode.DEVICE_NOT_CONNECTED, r.getProblem());
        MachineSwitch change = new MachineSwitch();
        change.setOrderId(o.getId());
        change.setOrderLegId(leg.getId());
        change.setReason(MachineSwitch.Reason.BROKEN);
        change.setFromMachineId(fromId);
        change.setToMachineId(m.getId());
        change.setKioskId(who.getKioskId());
        change.setRequestedBy(who.getCustomerId());
        change.setNote("Chạy lại sau sự cố máy " + from);
        change.setAppliedAt(now);
        switches.saveAndFlush(change);
        events.record(o.getId(), "LEG_RERUN_BY_CUSTOMER", o.getStatus(), o.getStatus(),
                Map.of("legNo", leg.getLegNo(), "from", from, "to", m.getCode()));
        return new Result(o, change, null);
    }

    /** Lượt bị gián đoạn: khách chọn hoàn 100% giá lượt đó thay vì chạy lại (lỗi của cửa hàng). */
    @Transactional
    public Order refundInterrupted(UUID orderId, int legNo, Requester who) {
        Order o = orders.lock(orderId).filter(x -> owns(x, who)).orElseThrow(() -> BusinessException.notFound("đơn"));
        OrderLeg leg = legs.findByOrderIdOrderByLegNo(o.getId()).stream().filter(l -> l.getLegNo() == legNo).findFirst()
                .flatMap(l -> legs.lock(l.getId())).orElseThrow(() -> BusinessException.notFound("lượt"));
        if (leg.getStatus() != OrderLeg.Status.INTERRUPTED) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Chỉ hoàn tiền tự động cho lượt bị gián đoạn do máy hỏng");
        }
        String from = machines.findById(leg.getMachineId()).map(Machine::getCode).orElse("?");
        booking.cancelLeg(o, leg, leg.getPriceAmount(), Refund.Reason.STORE_FAULT, "Khách chọn hoàn tiền sau sự cố máy " + from);
        events.record(o.getId(), "LEG_REFUNDED_BY_CUSTOMER", o.getStatus(), o.getStatus(),
                Map.of("legNo", leg.getLegNo(), "machine", from, "amount", leg.getPriceAmount()));
        return o;
    }

    private boolean available(Order o, OrderLeg leg, UUID machineId) {
        if (!devices.isOnline(machineId)) return false;
        var r = support.reservation(leg);
        Instant now = clock.instant();
        Instant start = r.getStartsAt().isBefore(now) ? now : r.getStartsAt();
        return support.snapshot(List.of(machineId), start, r.getEndsAt()).free(machineId, start, r.getEndsAt(), o.getId());
    }

    private OrderLeg switchableLeg(Order o, int legNo, boolean lock, MachineSwitch.Reason reason) {
        if (o.getStatus() != Order.Status.CONFIRMED && o.getStatus() != Order.Status.IN_PROGRESS) {
            throw new BusinessException(ErrorCode.ORDER_STATE, o.getStatus() == Order.Status.HOLD
                    ? "Đơn chưa thanh toán" : "Đơn đã kết thúc");
        }
        OrderLeg leg = legs.findByOrderIdOrderByLegNo(o.getId()).stream().filter(l -> l.getLegNo() == legNo).findFirst()
                .flatMap(l -> lock ? legs.lock(l.getId()) : java.util.Optional.of(l))
                .orElseThrow(() -> BusinessException.notFound("lượt"));
        if (leg.getStatus() == OrderLeg.Status.INTERRUPTED) {
            if (reason != MachineSwitch.Reason.BROKEN) {
                throw new BusinessException(ErrorCode.ORDER_STATE, "Lượt bị gián đoạn chỉ chạy lại miễn phí trên máy khác hoặc hoàn tiền");
            }
            return leg;
        }
        if (!leg.notStarted()) throw new BusinessException(ErrorCode.ORDER_STATE, "Chỉ đổi được máy cho lượt chưa chạy");
        return leg;
    }

    private static boolean owns(Order o, Requester who) {
        return who.getCustomerId() == null || who.getCustomerId().equals(o.getCustomerId());
    }

    /** Câu báo kết quả cho khách. */
    public static String summary(Result r, String toCode) {
        if (r.getIntent() != null && r.getChange().getStatus() == MachineSwitch.Status.PENDING_PAYMENT) {
            return "Trả thêm " + Money.format(r.getChange().getPriceDiff()) + " để đổi sang máy " + toCode;
        }
        return "Đã đổi sang máy " + toCode;
    }
}
