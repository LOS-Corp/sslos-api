package com.laundry.order;

import com.laundry.common.Money;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceCommandService;
import com.laundry.issue.IssueReport;
import com.laundry.issue.IssueReportRepository;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineReservation;
import com.laundry.machine.MachineRepository;
import com.laundry.payment.PaymentEvents;
import com.laundry.payment.PaymentIntent;
import com.laundry.payment.PaymentService;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Khách tự đổi máy cho một lượt chưa chạy (app, web hoặc kiosk):
 * <ul>
 *   <li>{@code BROKEN} (máy bị hư): miễn phí, chỉ sang máy cùng loại <b>cùng giá hoặc rẻ hơn</b> (rẻ hơn không hoàn chênh
 *       lệch) để không ai khai hư mà lên máy lớn miễn phí; tự tạo ticket "Máy lỗi" để cửa hàng kiểm tra máy cũ.</li>
 *   <li>{@code UPSIZE} (muốn máy lớn hơn): chỉ sang máy cùng loại <b>tải trọng lớn hơn</b>; giá cao hơn thì trả phần chênh
 *       (phiếu thu MACHINE_UPGRADE), tiền về mới chuyển máy. Lúc đó máy không còn trống thì không đổi được, khách gửi báo lỗi Hoàn tiền.</li>
 * </ul>
 * Máy mới phải đang online và trống trong khoảng giữ máy của lượt. Lượt đã kích hoạt trở về chờ kích hoạt: khách quét
 * lại vé ở kiosk để bắt đầu trên máy mới.
 * <p>Lượt <b>bị gián đoạn</b> (máy hỏng khi đang chạy, §12): khách tự chọn <b>chạy lại miễn phí</b> trên máy khác cùng
 * loại đang trống (giá nào cũng được, lỗi của cửa hàng; máy mới được kích hoạt ngay) hoặc <b>bỏ lượt</b> đó (không hoàn tiền).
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
    private final NotificationService notifications;
    private final IssueReportRepository issues;
    private final OrderEventLog events;
    private final BookingService booking;
    private final MachineRunService runs;
    private final java.time.Clock clock;
    private final com.laundry.machine.PriceProfileService pricing;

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
        /** Giá khách trả trên máy này (đã áp khung giờ tại giờ bắt đầu mới của chặng). */
        private final long priceVnd;
        private final long priceDiff;
        /** H7: giá gốc của máy trước khung giờ; bằng {@code priceVnd} khi không có khung. */
        private final Long listPriceVnd;
        /** H7: nhãn khung giờ đang áp (vd "Thấp điểm"); null khi giá gốc. */
        private final String priceLabel;

        public Option(UUID machineId, String code, String displayName, Machine.Type type, BigDecimal capacityKg, int cycleMinutes, long priceVnd, long priceDiff) {
            this(machineId, code, displayName, type, capacityKg, cycleMinutes, priceVnd, priceDiff, priceVnd, null);
        }

        public Option(UUID machineId, String code, String displayName, Machine.Type type, BigDecimal capacityKg, int cycleMinutes, long priceVnd, long priceDiff, Long listPriceVnd, String priceLabel) {
            this.machineId = machineId;
            this.code = code;
            this.displayName = displayName;
            this.type = type;
            this.capacityKg = capacityKg;
            this.cycleMinutes = cycleMinutes;
            this.priceVnd = priceVnd;
            this.priceDiff = priceDiff;
            this.listPriceVnd = listPriceVnd;
            this.priceLabel = priceLabel;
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
        Optional<Order> found = orders.findById(orderId);
        if (!found.isPresent() || !owns(found.get(), who)) {
            throw BusinessException.notFound("đơn");
        }
        Order o = found.get();
        OrderLeg leg = switchableLeg(o, legNo, false, reason);
        if (leg.getStatus() == OrderLeg.Status.INTERRUPTED) {
            return rerunCandidates(o, leg);
        }
        return candidates(o, leg, reason);
    }

    @Transactional
    public Result change(UUID orderId, int legNo, UUID machineId, MachineSwitch.Reason reason, boolean useWallet, Requester who) {
        support.lockSchedule();
        Order o = lockOwnedOrder(orderId, who);
        OrderLeg leg = switchableLeg(o, legNo, true, reason);
        if (leg.getStatus() == OrderLeg.Status.INTERRUPTED) {
            return rerun(o, leg, machineId, who);
        }
        Option target = findOption(candidates(o, leg, reason), machineId);
        if (target == null) {
            String message;
            if (reason == MachineSwitch.Reason.BROKEN) {
                message = "Máy này không đổi được: chọn máy cùng loại, cùng giá hoặc rẻ hơn đang trống";
            } else {
                message = "Máy này không đổi được: chọn máy lớn hơn đang trống";
            }
            throw new BusinessException(ErrorCode.MACHINE_UNAVAILABLE, message);
        }
        // Yêu cầu nâng cấp trước đó của lượt này (chưa trả) không còn dùng.
        reassignment.cancelUpgrades(leg);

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
        if (intent.getStatus() == PaymentIntent.Status.PAID) {
            paid(change, o);   // ví trả đủ
        }
        return new Result(o, change, intent);
    }

    @EventListener
    public void onPaid(PaymentEvents.IntentPaid e) {
        if (e.getPurpose() != PaymentIntent.Purpose.MACHINE_UPGRADE) {
            return;
        }
        Optional<MachineSwitch> found = switches.findByPaymentIntentId(e.getIntentId());
        if (!found.isPresent()) {
            return;
        }
        MachineSwitch s = found.get();
        if (s.getStatus() != MachineSwitch.Status.PENDING_PAYMENT) {
            return;
        }
        support.lockSchedule();
        Order o = orders.lock(e.getOrderId()).get();
        paid(s, o);
    }

    @EventListener
    @Transactional
    public void onExpired(PaymentEvents.IntentExpired e) {
        if (e.getPurpose() != PaymentIntent.Purpose.MACHINE_UPGRADE) {
            return;
        }
        Optional<MachineSwitch> found = switches.findByPaymentIntentId(e.getIntentId());
        if (found.isPresent() && found.get().getStatus() == MachineSwitch.Status.PENDING_PAYMENT) {
            found.get().setStatus(MachineSwitch.Status.EXPIRED);
        }
    }

    /** Tiền chênh đã về: chuyển máy nếu lượt và máy mới vẫn hợp lệ, không thì báo khách (không hoàn tiền). */
    private void paid(MachineSwitch change, Order o) {
        if (change.getStatus() != MachineSwitch.Status.PENDING_PAYMENT) {
            return;
        }
        OrderLeg leg = legs.lock(change.getOrderLegId()).get();
        String problem;
        if (!o.isOpen() || !leg.notStarted()) {
            problem = "Lượt đã chạy hoặc đơn đã kết thúc";
        } else if (!leg.getMachineId().equals(change.getFromMachineId())) {
            problem = "Lượt đã được chuyển sang máy khác";
        } else if (!available(o, leg, machines.findById(change.getToMachineId()).get())) {
            problem = "Máy đã có người dùng";
        } else {
            problem = null;
        }
        if (problem != null) {
            change.setStatus(MachineSwitch.Status.FAILED);
            change.setNote(problem);
            // Không hoàn tiền tự động. Đơn còn nợ thì phần chênh đã trả được trừ vào nợ; chỉ phần dư mới cần báo lỗi Hoàn tiền.
            long extra = Math.min(change.getPriceDiff(), Math.max(0, o.getPaidAmount() - o.getTotalAmount()));
            long usedForDebt = change.getPriceDiff() - extra;
            if (usedForDebt > 0) payments.cancelOrderPayments(o.getId());
            String money = (usedForDebt > 0 ? Money.format(usedForDebt) + " vừa trả đã trừ vào phần còn phải trả của đơn. " : "")
                    + (extra > 0 ? CancellationRules.MONEY_HELP + "." : "");
            notifications.order(o, Notification.Type.MACHINE_REASSIGNED, "Đơn " + o.getCode() + ": chưa đổi được máy",
                    "Không đổi được máy: " + problem + ". " + money.trim(), null,
                    "SWITCH_FAILED:" + change.getId());
            events.record(o.getId(), "MACHINE_SWITCH_FAILED", o.getStatus(), o.getStatus(), Map.of("why", problem));
            orders.saveAndFlush(o);
            return;
        }
        o.setTotalAmount(o.getTotalAmount() + change.getPriceDiff());
        // P4: giá mới = giá đã chốt + tiền chênh khách vừa trả (giá máy mới theo khung giờ lúc chọn), khớp tổng đơn.
        leg.setPriceAmount(leg.getPriceAmount() + change.getPriceDiff());
        apply(o, leg, change);
    }

    private void apply(Order o, OrderLeg leg, MachineSwitch change) {
        Machine target = machines.findById(change.getToMachineId()).get();
        String from = machineCode(leg.getMachineId());
        MachineReservation r = support.reservation(leg);
        Instant now = clock.instant();
        Instant start = r.getStartsAt().isBefore(now) ? now : r.getStartsAt();
        change.setStatus(MachineSwitch.Status.APPLIED);
        reassignment.releaseStart(leg, "Đổi sang máy " + target.getCode());
        support.move(leg, target.getId(), start, reassignment.endOn(o, leg, target, r.getEndsAt(), now));
        reassignment.applyMachine(o, leg, target, now);
        change.setAppliedAt(now);
        orders.saveAndFlush(o);
        events.record(o.getId(), "MACHINE_SWITCHED_BY_CUSTOMER", o.getStatus(), o.getStatus(), Map.of(
                "legNo", leg.getLegNo(), "from", from, "to", target.getCode(), "reason", change.getReason().name(),
                "paid", change.getPriceDiff()));
        if (change.getReason() == MachineSwitch.Reason.BROKEN) {
            reportBroken(o, change, from);
        }
    }

    /** Khách báo máy hư khi đổi: tạo ticket "Máy lỗi" tới cửa hàng để kiểm tra máy cũ. */
    private void reportBroken(Order o, MachineSwitch change, String fromCode) {
        IssueReport r = new IssueReport();
        r.setReporterId(change.getRequestedBy());
        r.setKioskId(change.getKioskId());
        r.setReporterRole(IssueReport.ReporterRole.CUSTOMER);
        r.setCategory(IssueReport.Category.MACHINE_ERROR);
        // Khách được hứa "Cửa hàng sẽ được báo": gửi tới cửa hàng, không theo định tuyến báo lỗi kỹ thuật (UAT G73).
        r.setTarget(IssueReport.Target.STORE);
        r.setMachineId(change.getFromMachineId());
        r.setOrderId(o.getId());
        r.setDescription("Khách đổi máy vì máy " + fromCode + " bị hư (đơn " + o.getCode() + "). Kiểm tra lại máy.");
        issues.save(r);
    }

    private List<Option> candidates(Order o, OrderLeg leg, MachineSwitch.Reason reason) {
        long current = leg.getPriceAmount();
        List<Machine> sameType = machines.findByMachineTypeOrderByDisplayOrderAscCodeAsc(leg.getMachineType());
        // P4: giá máy mới theo khung giờ tại giờ bắt đầu mới của chặng (như apply: bây giờ hoặc giờ đã giữ, cái nào muộn hơn).
        MachineReservation r = support.reservation(leg);
        Instant now = clock.instant();
        Instant startAt = r == null || r.getStartsAt().isBefore(now) ? now : r.getStartsAt();
        com.laundry.machine.PriceProfileService.Pricer pricer = pricing.pricer();
        List<Option> result = new ArrayList<>();
        for (Machine m : sameType) {
            if (!m.usableNow()) {
                continue;
            }
            if (m.getId().equals(leg.getMachineId())) {
                continue;
            }
            com.laundry.machine.TimePricing.Applied quote = pricer.quote(m, startAt);
            long price = quote.getPriceVnd();
            boolean allowed;
            if (reason == MachineSwitch.Reason.BROKEN) {
                allowed = price <= current;
            } else {
                allowed = m.getCapacityKg().compareTo(leg.getCapacityKg()) > 0;
            }
            if (!allowed) {
                continue;
            }
            if (!available(o, leg, m)) {
                continue;
            }
            result.add(new Option(m.getId(), m.getCode(), m.getDisplayName(), m.getMachineType(), m.getCapacityKg(),
                    m.getCycleMinutes(), price, price - current, quote.getListPriceVnd(), quote.getLabel()));
        }
        // Máy hư: cùng giá trước. Lớn hơn: rẻ nhất (gần nhất) trước.
        Comparator<Option> order;
        if (reason == MachineSwitch.Reason.BROKEN) {
            order = new Comparator<Option>() {
                @Override
                public int compare(Option a, Option b) {
                    int byDiff = Long.compare(-a.getPriceDiff(), -b.getPriceDiff());
                    if (byDiff != 0) {
                        return byDiff;
                    }
                    return a.getCode().compareTo(b.getCode());
                }
            };
        } else {
            order = new Comparator<Option>() {
                @Override
                public int compare(Option a, Option b) {
                    int byDiff = Long.compare(a.getPriceDiff(), b.getPriceDiff());
                    if (byDiff != 0) {
                        return byDiff;
                    }
                    int byCapacity = a.getCapacityKg().compareTo(b.getCapacityKg());
                    if (byCapacity != 0) {
                        return byCapacity;
                    }
                    return a.getCode().compareTo(b.getCode());
                }
            };
        }
        Collections.sort(result, order);
        return result;
    }

    /** Máy chạy lại được cho lượt bị gián đoạn: cùng loại, online, khác máy vừa hỏng, trống từ bây giờ tới hết khung chạy lại. */
    private List<Option> rerunCandidates(Order o, OrderLeg leg) {
        Instant now = clock.instant();
        List<Machine> sameType = machines.findByMachineTypeOrderByDisplayOrderAscCodeAsc(leg.getMachineType());
        List<Option> result = new ArrayList<>();
        for (Machine m : sameType) {
            if (!m.usableNow()) {
                continue;
            }
            // Máy vừa hỏng thì loại; máy chỉ mất điện, hoặc khách lỡ bấm START ở đó thì chọn lại được.
            if (m.getId().equals(leg.getMachineId()) && !leg.canRerunOnSameMachine()) {
                continue;
            }
            if (!devices.isOnline(m.getId())) {
                continue;
            }
            Instant end = rerunEnd(o, leg, m, now);
            ScheduleSnapshot snap = support.snapshot(List.of(m.getId()), now, end);
            if (!snap.free(m.getId(), now, end, o.getId())) {
                continue;
            }
            com.laundry.machine.TimePricing.Applied quote = pricing.quote(m, now);
            result.add(new Option(m.getId(), m.getCode(), m.getDisplayName(), m.getMachineType(), m.getCapacityKg(),
                    m.getCycleMinutes(), quote.getPriceVnd(), 0, quote.getListPriceVnd(), quote.getLabel()));
        }
        // Máy nhỏ trước, cùng tải trọng thì theo mã máy.
        Collections.sort(result, new Comparator<Option>() {
            @Override
            public int compare(Option a, Option b) {
                int byCapacity = a.getCapacityKg().compareTo(b.getCapacityKg());
                if (byCapacity != 0) {
                    return byCapacity;
                }
                return a.getCode().compareTo(b.getCode());
            }
        });
        return result;
    }

    /** Tính cả phút sấy khách đã mua thêm: máy chạy đủ số phút đó (UAT G28). */
    private Instant rerunEnd(Order o, OrderLeg leg, Machine m, Instant now) {
        OrderPolicy p = support.policy(o);
        return now.plus(Duration.ofMinutes(p.getStartWindowMinutes() + m.getCycleMinutes() + leg.getExtraMinutes()
                + p.getUnloadMinutes() + p.getCleanupMinutes()));
    }

    /** Máy hỏng giữa chừng: chạy lại miễn phí trên máy khác ngay bây giờ (như nhân viên làm ở §12), kích hoạt luôn. */
    private Result rerun(Order o, OrderLeg leg, UUID machineId, Requester who) {
        Option target = findOption(rerunCandidates(o, leg), machineId);
        if (target == null) {
            throw new BusinessException(ErrorCode.MACHINE_UNAVAILABLE, "Máy này không còn trống, chọn máy khác");
        }
        Machine m = machines.findById(target.getMachineId()).get();
        UUID fromId = leg.getMachineId();
        String from = machineCode(fromId);
        OrderPolicy p = support.policy(o);
        Instant now = clock.instant();
        support.moveReleased(leg, m.getId(), now, rerunEnd(o, leg, m, now));
        leg.setStatus(OrderLeg.Status.SCHEDULED);
        leg.setCycleMinutes(m.getCycleMinutes());
        leg.setCapacityKg(m.getCapacityKg());
        leg.clearLastRun();
        leg.setStartDeadlineAt(now.plus(Duration.ofMinutes(p.getStartWindowMinutes())));
        legs.flush();
        com.laundry.device.DeviceCommand.Source source;
        if (who.getKioskId() != null) {
            source = com.laundry.device.DeviceCommand.Source.KIOSK;
        } else {
            source = com.laundry.device.DeviceCommand.Source.SYSTEM;
        }
        ActivationService.Result r = booking.activateCurrentLeg(o, source, who.getKioskId(),
                "Khách chạy lại sau sự cố máy " + from);
        if (!r.isOk()) {
            throw new BusinessException(ErrorCode.DEVICE_NOT_CONNECTED, r.getProblem());
        }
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

    /**
     * Lượt bị gián đoạn: khách không chạy lại mà bỏ lượt đó. Không hoàn tiền; khách cần thì gửi báo lỗi loại Hoàn tiền.
     */
    @Transactional
    public Order cancelInterrupted(UUID orderId, int legNo, Requester who) {
        support.lockSchedule();
        Order o = lockOwnedOrder(orderId, who);
        OrderLeg leg = findLeg(o, legNo, true);
        if (leg.getStatus() != OrderLeg.Status.INTERRUPTED) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Chỉ bỏ được lượt bị gián đoạn do máy hỏng");
        }
        String from = machineCode(leg.getMachineId());
        booking.cancelLeg(o, leg, "Bỏ lượt sau sự cố máy " + from);
        runs.openDryerAfterDroppedWash(o, leg);
        events.record(o.getId(), "LEG_CANCELLED_BY_CUSTOMER", o.getStatus(), o.getStatus(),
                Map.of("legNo", leg.getLegNo(), "machine", from));
        return o;
    }

    /**
     * "Không sấy nữa" (HT3-03): máy giặt đã chạy, máy sấy chưa chạy. Bấm đúng lúc máy sấy vừa chạy hoặc lượt sấy đã hết hạn thì
     * báo lỗi, không đổi gì.
     */
    @Transactional
    public Order skipDryer(UUID orderId, int legNo, Requester who) {
        support.lockSchedule();
        Order o = lockOwnedOrder(orderId, who);
        // Khóa thẳng, không đọc thường trước: bo có thể vừa báo máy sấy chạy.
        OrderLeg dryer = legs.lockByOrderAndLegNo(orderId, legNo).orElseThrow(() -> BusinessException.notFound("lượt"));
        if (!o.isOpen()) throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn đã kết thúc");
        if (!BookingSupport.comboDryer(o, dryer)) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Chỉ bỏ được lượt sấy của đơn giặt + sấy");
        }
        String code = machineCode(dryer.getMachineId());
        if (dryer.getStatus() == OrderLeg.Status.CANCELLED) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Lượt sấy này đã kết thúc rồi, không cần bỏ nữa");
        }
        if (!dryer.notStarted()) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Máy sấy " + code + " đã chạy nên không bỏ lượt sấy được nữa");
        }
        if (dryer.awaitingRerun()) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Lượt sấy đang chờ chạy lại sau sự cố. Bấm START để sấy tiếp, hoặc chờ"
                    + " hết giờ rồi chọn bỏ lượt");
        }
        OrderLeg washer = null;
        for (OrderLeg l : support.legs(orderId)) {
            if (l.getLegNo() == 1) washer = l;
        }
        if (washer == null || washer.notStarted()) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Máy giặt chưa chạy. Không muốn dùng nữa thì hủy cả đơn");
        }
        if (washer.getStatus() == OrderLeg.Status.INTERRUPTED || washer.getStatus() == OrderLeg.Status.CANCELLED) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Lượt giặt đang gặp sự cố nên chưa bỏ lượt sấy được");
        }
        reassignment.cancelUpgrades(dryer);
        // Máy sấy đang lỗi mà khách không chờ nữa: lỗi cửa hàng, có yêu cầu hoàn tiền lượt sấy (L4-07).
        if (support.faultHoldUntil(dryer) != null) {
            booking.cancelDryerForStoreFault(o, dryer, "Máy sấy " + code + " đang gặp sự cố, khách bỏ lượt sấy");
        } else {
            booking.skipDryer(o, dryer, code);
        }
        runs.dryerSkipped(o, washer, dryer, code);
        return o;
    }

    /** Khóa lịch rồi khóa đơn: người gọi khóa trước mọi dòng khác, cùng thứ tự với các luồng của đơn. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void lockOrder(UUID orderId) {
        support.lockSchedule();
        orders.lock(orderId);
    }

    /**
     * Chủ cửa hàng đã ghi khoản hoàn cho đơn: bỏ mọi lượt đang bị gián đoạn, để khách không vừa nhận tiền vừa chạy lại miễn phí
     * (HT6-12). Người gọi đã khóa đơn ({@link #lockOrder}).
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void dropInterruptedAfterRefund(UUID orderId) {
        Order o = orders.lock(orderId).orElseThrow(() -> BusinessException.notFound("đơn"));
        if (!o.isOpen()) return;
        for (OrderLeg leg : support.legs(orderId)) {
            if (leg.getStatus() != OrderLeg.Status.INTERRUPTED) continue;
            String from = machineCode(leg.getMachineId());
            booking.cancelLeg(o, leg, "Lượt ở máy " + from + " gặp sự cố, cửa hàng đã hoàn tiền", true);
            runs.openDryerAfterDroppedWash(o, leg);
        }
    }

    private boolean available(Order o, OrderLeg leg, Machine m) {
        UUID machineId = m.getId();
        if (m.drumBlocked() || !devices.isOnline(machineId)) {
            return false;
        }
        MachineReservation r = support.reservation(leg);
        Instant now = clock.instant();
        Instant start = r.getStartsAt().isBefore(now) ? now : r.getStartsAt();
        Instant end = reassignment.endOn(o, leg, m, r.getEndsAt(), now);
        return support.snapshot(List.of(machineId), start, end).free(machineId, start, end, o.getId());
    }

    private OrderLeg switchableLeg(Order o, int legNo, boolean lock, MachineSwitch.Reason reason) {
        if (o.getStatus() != Order.Status.CONFIRMED && o.getStatus() != Order.Status.IN_PROGRESS) {
            throw new BusinessException(ErrorCode.ORDER_STATE, o.getStatus() == Order.Status.HOLD
                    ? "Đơn chưa thanh toán" : "Đơn đã kết thúc");
        }
        OrderLeg leg = findLeg(o, legNo, lock);
        if (leg.getStatus() == OrderLeg.Status.INTERRUPTED) {
            if (reason != MachineSwitch.Reason.BROKEN) {
                throw new BusinessException(ErrorCode.ORDER_STATE, "Lượt bị gián đoạn chỉ chạy lại miễn phí trên máy khác hoặc bỏ lượt");
            }
            return leg;
        }
        if (!leg.notStarted()) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Chỉ đổi được máy cho lượt chưa chạy");
        }
        return leg;
    }

    /** Lượt số legNo của đơn (khóa nếu {@code lock}); không có thì báo không tìm thấy "lượt". */
    private OrderLeg findLeg(Order o, int legNo, boolean lock) {
        OrderLeg match = null;
        for (OrderLeg l : legs.findByOrderIdOrderByLegNo(o.getId())) {
            if (l.getLegNo() == legNo) {
                match = l;
                break;
            }
        }
        if (match == null) {
            throw BusinessException.notFound("lượt");
        }
        if (!lock) {
            return match;
        }
        Optional<OrderLeg> locked = legs.lock(match.getId());
        if (!locked.isPresent()) {
            throw BusinessException.notFound("lượt");
        }
        return locked.get();
    }

    /** Khóa đơn; không có hoặc không thuộc người yêu cầu thì báo không tìm thấy. */
    private Order lockOwnedOrder(UUID orderId, Requester who) {
        Optional<Order> found = orders.lock(orderId);
        if (!found.isPresent() || !owns(found.get(), who)) {
            throw BusinessException.notFound("đơn");
        }
        return found.get();
    }

    /** Lựa chọn đầu tiên đúng máy machineId; null nếu không có. */
    private static Option findOption(List<Option> options, UUID machineId) {
        for (Option c : options) {
            if (c.getMachineId().equals(machineId)) {
                return c;
            }
        }
        return null;
    }

    /** Mã máy để hiển thị; "?" nếu không tìm thấy máy. */
    private String machineCode(UUID machineId) {
        Optional<Machine> machine = machines.findById(machineId);
        if (!machine.isPresent()) {
            return "?";
        }
        String code = machine.get().getCode();
        if (code == null) {
            return "?";
        }
        return code;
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
