package com.laundry.order;

import com.laundry.device.DeviceCommandService;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineAvailabilityChanged;
import com.laundry.machine.MachineReservation;
import com.laundry.machine.MachineRepository;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Sự cố từ phía cửa hàng (§12): không tính vi phạm.
 * Máy được gán bị lỗi / mất kết nối / bảo trì trước giờ khách dùng: tự chuyển sang máy cùng loại, sức chứa không
 * nhỏ hơn, đang rảnh trong khoảng giữ máy; giá lượt giữ nguyên; không có máy thì hủy, đơn đã thu tiền có yêu cầu hoàn tiền tự tạo.
 * Riêng khi bo của máy tự báo lỗi, đơn còn xa giờ được giữ chờ sửa máy ({@link FaultHold}).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ReassignmentService {

    private static final java.time.format.DateTimeFormatter HHMM = java.time.format.DateTimeFormatter.ofPattern("HH:mm")
            .withZone(java.time.ZoneId.of("Asia/Ho_Chi_Minh"));

    private final OrderRepository orders;
    private final OrderLegRepository legs;
    private final MachineRepository machines;
    private final BookingSupport support;
    private final BookingService booking;
    private final ActivationService activation;
    private final NotificationService notifications;
    private final DeviceCommandService devices;
    private final OrderEventLog events;
    private final MachineSwitchRepository switches;
    private final com.laundry.payment.PaymentService payments;
    private final Clock clock;
    private final com.laundry.machine.PriceProfileService pricing;
    private final com.laundry.issue.RefundTickets refunds;

    @EventListener
    @Transactional
    public void onMachineUnavailable(MachineAvailabilityChanged e) {
        support.lockSchedule();
        if (e.isAvailable()) {
            faultOver(e.getMachineId());
            return;
        }
        for (OrderLeg leg : affectedBy(e.getMachineId())) {
            Order o = orders.lock(leg.getOrderId()).get();
            if (!o.isOpen()) {
                continue;
            }
            if (e.isBoardFault() && moveOrHoldForFault(o, leg, e.getReason())) {
                continue;
            }
            reassign(o, leg, e.getReason());
        }
    }

    /**
     * Bo báo lỗi (L4-07): có máy thay thì chuyển ngay; không có mà lượt còn cách giờ hơn {@link FaultHold#MINUTES} phút thì giữ đơn, báo
     * khách một lần cho mỗi lần máy lỗi. Đơn mới giữ chỗ, chưa trả tiền thì không giữ: hủy ngay và báo khách (L7-02). false = phải xử lý ngay (sát giờ, hoặc khách đã được mở máy).
     */
    private boolean moveOrHoldForFault(Order o, OrderLeg leg, String reason) {
        if (o.getStatus() == Order.Status.HOLD) {
            String code = machineCode(leg.getMachineId());
            if (!reassign(o, leg, reason)) {
                notifications.order(o, Notification.Type.ORDER_CANCELLED, "Đã hủy lượt giữ chỗ", FaultHold.unpaidNotice(o, code), null);
            }
            return true;
        }
        Instant now = clock.instant();
        Instant until = FaultHold.until(support.reservation(leg).getStartsAt());
        if (leg.getStatus() != OrderLeg.Status.SCHEDULED || !until.isAfter(now)) return false;
        if (moveToFree(o, leg, reason)) return true;
        Machine m = machines.findById(leg.getMachineId()).get();
        boolean dryer = BookingSupport.comboDryer(o, leg);
        notifications.order(o, Notification.Type.MACHINE_REASSIGNED, "Máy " + m.getCode() + " đang gặp sự cố",
                FaultHold.notice(o, dryer, dryer && support.washRan(o), until, now), null, "FAULT_HOLD:" + leg.getLegNo() + ":" + m.getId()
                        + ":" + (m.getStatusChangedAt() == null ? 0 : m.getStatusChangedAt().getEpochSecond()));
        if (!support.faultHeld(leg)) {
            events.record(o.getId(), FaultHold.HELD, o.getStatus(), o.getStatus(), Map.of("legNo", leg.getLegNo(), "machine", m.getCode(),
                    "machineId", m.getId().toString(), "until", until.toString()));
        }
        return true;
    }

    /** Máy hoạt động lại: các đơn đang giữ vì máy này lỗi giữ nguyên giờ, khách được báo. */
    private void faultOver(UUID machineId) {
        Machine m = machines.findById(machineId).orElse(null);
        // Nhân viên chuyển máy về "đang dùng" mà chưa self-test thì máy vẫn chưa nhận khách.
        if (m == null || !m.inService()) return;
        for (OrderLeg leg : affectedBy(machineId)) {
            Order o = orders.lock(leg.getOrderId()).get();
            if (!o.isOpen() || !support.faultHeld(leg)) continue;
            events.record(o.getId(), FaultHold.OVER, o.getStatus(), o.getStatus(),
                    Map.of("legNo", leg.getLegNo(), "machine", m.getCode(), "machineId", m.getId().toString()));
            notifications.order(o, Notification.Type.MACHINE_REASSIGNED, "Máy " + m.getCode() + " đã hoạt động lại", "Máy " + m.getCode()
                    + " đã hoạt động lại, đơn " + o.getCode() + " giữ nguyên giờ đã đặt.", null,
                    "FAULT_OVER:" + leg.getLegNo() + ":" + m.getId() + ":" + clock.instant().getEpochSecond());
        }
    }

    /**
     * Lượt đang giữ vì máy lỗi đã tới mốc mà máy chưa hoạt động lại: chuyển máy, không có thì hủy và gửi yêu cầu hoàn tiền. Gọi lặp lại
     * không đổi gì thêm. Quá hạn check-in mà chưa lượt nào chạy thì để {@link BookingService#noShow} đóng.
     */
    @Transactional
    public void faultHoldDue(UUID legId) {
        support.lockSchedule();
        Optional<UUID> orderId = legs.orderIdOf(legId);
        if (!orderId.isPresent()) return;
        Order o = orders.lock(orderId.get()).get();
        OrderLeg leg = legs.lock(legId).get();
        if (!o.isOpen() || leg.getStatus() != OrderLeg.Status.SCHEDULED) return;
        Instant until = support.faultHoldUntil(leg);
        Instant now = clock.instant();
        if (until == null || until.isAfter(now)) return;
        boolean untouched = true;
        for (OrderLeg l : support.legs(o.getId())) {
            if (!l.notStarted()) untouched = false;
        }
        if (untouched && now.isAfter(o.getCheckinDeadlineAt())) return;
        reassign(o, leg, "Máy " + machineCode(leg.getMachineId()) + " báo lỗi");
    }

    /** " Còn N đơn đặt trước đang được giữ…" nối vào tin máy lỗi cho nhân viên; rỗng khi không giữ đơn nào. */
    @Transactional(readOnly = true)
    public String faultHoldSummary(UUID machineId) {
        int held = 0;
        Instant nearest = null;
        for (LockImpact i : lockImpact(machineId)) {
            Instant until = i.getFaultHoldUntil();
            if (until == null) continue;
            held++;
            if (nearest == null || until.isBefore(nearest)) nearest = until;
        }
        return held == 0 ? "" : " " + FaultHold.staffNote(held, nearest, clock.instant());
    }

    /**
     * Chuyển một chặng chưa chạy sang máy khác. Trả false khi không có máy thay thế (đơn / lượt đã được hủy).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean reassign(Order o, OrderLeg leg, String reason) {
        if (moveToFree(o, leg, reason)) {
            return true;
        }
        log.warn("[REASSIGN] {} leg {}: no replacement for {}; leg cancelled", o.getCode(), leg.getLegNo(),
                machineCode(leg.getMachineId()));
        if (losesOnlyThisLeg(o, leg)) {
            // Combo: đã giặt xong, máy sấy hỏng -> hủy chặng sấy, tạo yêu cầu hoàn tiền chặng sấy.
            booking.cancelDryerForStoreFault(o, leg, reason + CancellationRules.NO_REPLACEMENT);
        } else {
            booking.cancelForLostMachine(o, leg, reason + CancellationRules.NO_REPLACEMENT);
        }
        return false;
    }

    /**
     * Hết máy cho chặng {@code leg} thì đơn mất riêng chặng này (true: chặng khác đã dùng máy) hay mất cả đơn (false). Nơi duy
     * nhất giữ luật này: {@link #reassign} hủy theo nó, {@link #lockImpact} báo trước theo nó.
     */
    private boolean losesOnlyThisLeg(Order o, OrderLeg leg) {
        for (OrderLeg l : legs.findByOrderIdOrderByLegNo(o.getId())) {
            if (!l.getId().equals(leg.getId()) && !l.notStarted() && l.getStatus() != OrderLeg.Status.CANCELLED) return true;
        }
        return false;
    }

    /** Phần của đơn bị mất nếu khóa máy mà không có máy thay thế. */
    public enum LostPart {
        /** Cả đơn. */
        ORDER,
        /** Chỉ lượt sấy của đơn giặt + sấy. */
        DRY_LEG
    }

    /** Một đơn còn lượt chưa chạy trên máy: khóa máy thì đơn được chuyển sang máy khác, hết máy thì mất {@code lost}. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class LockImpact {
        private final UUID id;
        private final String code;
        private final LostPart lost;
        /** Tiền của phần bị mất, đúng số phiếu hoàn tiền sẽ đề nghị; 0 khi chưa thu hoặc đã hoàn hết. */
        private final long lostAmount;
        /** Đơn đang được giữ vì máy báo lỗi: máy phải hoạt động lại trước lúc này; null = không phải (L4-07). */
        private final Instant faultHoldUntil;

        public LockImpact(UUID id, String code, LostPart lost, long lostAmount, Instant faultHoldUntil) {
            this.faultHoldUntil = faultHoldUntil;
            this.id = id;
            this.code = code;
            this.lost = lost;
            this.lostAmount = lostAmount;
        }
    }

    /** Các đơn {@link #onMachineUnavailable} sẽ xử lý nếu khóa máy lúc này (HT6-09), sớm trước. */
    @Transactional(readOnly = true)
    public List<LockImpact> lockImpact(UUID machineId) {
        List<LockImpact> out = new ArrayList<>();
        for (OrderLeg leg : affectedBy(machineId)) {
            Order o = orders.findById(leg.getOrderId()).get();
            if (!o.isOpen()) continue;
            boolean dryOnly = losesOnlyThisLeg(o, leg);
            out.add(new LockImpact(o.getId(), o.getCode(), dryOnly ? LostPart.DRY_LEG : LostPart.ORDER,
                    dryOnly ? refunds.refundableForDryer(o, leg.getPriceAmount()) : refunds.refundableForOrder(o),
                    support.faultHoldUntil(leg)));
        }
        return out;
    }

    private List<OrderLeg> affectedBy(UUID machineId) {
        return legs.onMachine(machineId, List.of(OrderLeg.Status.SCHEDULED, OrderLeg.Status.ACTIVATED));
    }

    /** Lượt chưa chạy mà cửa hàng phải chịu nếu hết hạn, vì lồng máy còn đồ của khách trước ({@link BookingService#heldForDrum}). */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean heldForDrum(Order o, OrderLeg leg) {
        return booking.heldForDrum(o, leg);
    }

    /**
     * Máy mất kết nối quá {@link DeviceCommandService#RECONNECT_GRACE} (UAT G3): có máy khác trống thì chuyển, không có thì
     * giữ nguyên đơn chờ máy nối lại và báo khách một lần. Quá hạn check-in mà máy vẫn mất kết nối thì
     * {@link BookingService#noShow} đóng là lỗi cửa hàng.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean moveOrHold(Order o, OrderLeg leg) {
        String code = machineCode(leg.getMachineId());
        if (moveToFree(o, leg, "Máy " + code + " mất kết nối")) {
            return true;
        }
        announceOfflineHold(o, leg);
        return false;
    }

    /**
     * Báo khách một lần (theo chặng + máy) rằng lượt vẫn được giữ trong lúc máy mất kết nối; đơn có thêm event
     * MACHINE_OFFLINE_HOLD nếu chưa có. Gọi lại không báo trùng.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void announceOfflineHold(Order o, OrderLeg leg) {
        String code = machineCode(leg.getMachineId());
        boolean comboDryer = o.getService() == Order.Service.WASH_DRY && leg.getLegNo() == 2;
        String body = comboDryer
                ? "Lượt sấy của đơn " + o.getCode() + " vẫn được giữ. Máy tự mở khi có mạng lại hoặc khi có máy sấy khác trống."
                : "Đơn " + o.getCode() + " vẫn được giữ tới " + HHMM.format(o.getCheckinDeadlineAt()) + ". Bạn cứ đến đúng giờ:"
                        + " máy có mạng lại hoặc có máy khác trống là dùng được. Nếu tới hết giờ máy vẫn mất kết nối, đơn không"
                        + " tính vi phạm và hệ thống tự gửi yêu cầu hoàn tiền cho cửa hàng.";
        notifications.order(o, Notification.Type.MACHINE_REASSIGNED, "Máy " + code + " đang mất kết nối", body, null,
                "OFFLINE:" + leg.getLegNo() + ":" + leg.getMachineId());
        if (!events.has(o.getId(), "MACHINE_OFFLINE_HOLD")) {
            events.record(o.getId(), "MACHINE_OFFLINE_HOLD", o.getStatus(), o.getStatus(),
                    Map.of("legNo", leg.getLegNo(), "machine", code));
        }
    }

    /** Khách đã tới mà lồng còn đồ, không có máy khác: đơn được giữ chờ nhân viên dọn tối đa bấy nhiêu phút. */
    static final int DRUM_WAIT_MINUTES = 15;
    /** Đơn đã phải giữ chờ dọn lồng sau khi khách tới: hết hạn là lỗi cửa hàng, không phải "không đến". */
    static final String DRUM_ITEMS_HOLD = "DRUM_ITEMS_HOLD";
    /** Như trên cho máy sấy của giặt + sấy: mỗi chặng được giữ thêm một lần. */
    static final String DRYER_DRUM_ITEMS_HOLD = "DRYER_DRUM_ITEMS_HOLD";

    /**
     * Lồng máy của lượt còn đồ của khách trước ({@link Machine#drumBlocked}): chuyển sang máy trống, khách không trả thêm.
     * Hết máy thì giữ đơn chờ nhân viên dọn; khách đã tới được thêm tối đa {@link #DRUM_WAIT_MINUTES} phút, một lần, không
     * lấn lượt sau. {@code present}: khách đang đứng ở kiosk; không thì máy mới chờ đủ thời gian để khách quay lại.
     * false = chưa chuyển được.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean moveOrHoldForDrum(Order o, OrderLeg leg, boolean present) {
        String code = machineCode(leg.getMachineId());
        String reason = "Lồng máy " + code + " còn đồ của khách trước";
        Instant now = clock.instant();
        OrderPolicy p = support.policy(o);
        boolean dryer = BookingSupport.comboDryer(o, leg);
        Instant deadline = leg.getStartDeadlineAt();
        boolean waiting = o.getCheckedInAt() != null && deadline != null;
        Instant comeBack = now.plus(Timeline.minutes(dryer ? p.getTransferMinutes() : p.getGraceMinutes()));
        boolean moved = false;
        if (waiting && !present && deadline.isBefore(comeBack)) {
            leg.setStartDeadlineAt(comeBack);
            moved = moveToFree(o, leg, reason);
            if (!moved) leg.setStartDeadlineAt(deadline);
        }
        if (moved || moveToFree(o, leg, reason)) {
            if (leg.getStartDeadlineAt() != null) BookingSupport.startBefore(o, leg, leg.getStartDeadlineAt());
            return true;
        }
        // Máy sấy của giặt + sấy chưa tới lượt: chưa cần giữ gì.
        if (deadline == null) {
            return false;
        }
        if (leg.getStatus() == OrderLeg.Status.ACTIVATED) {
            releaseStart(leg, reason);
            leg.setStatus(OrderLeg.Status.SCHEDULED);
            leg.setActivationExpiresAt(null);
        }
        String hold = dryer ? DRYER_DRUM_ITEMS_HOLD : DRUM_ITEMS_HOLD;
        if (waiting && !events.has(o.getId(), hold)) {
            for (int minutes = DRUM_WAIT_MINUTES; minutes > 0; minutes--) {
                if (support.extendStart(o, leg, now.plus(Timeline.minutes(minutes)))) break;
            }
            events.record(o.getId(), hold, o.getStatus(), o.getStatus(),
                    Map.of("legNo", leg.getLegNo(), "machine", code, "until", leg.getStartDeadlineAt().toString()));
            notifications.order(o, Notification.Type.MACHINE_REASSIGNED, "Máy " + code + " đang chờ dọn lồng",
                    "Lồng máy " + code + " còn đồ của khách trước và chưa có máy khác trống. Đơn " + o.getCode()
                            + " được giữ tới " + HHMM.format(leg.getStartDeadlineAt()) + "; có máy là bạn nhận được tin. Nếu tới"
                            + " hết giờ vẫn chưa có máy, đơn không tính vi phạm và hệ thống tự gửi yêu cầu hoàn tiền cho cửa hàng.", null,
                    "DRUM_HOLD:" + leg.getLegNo());
        } else if (!waiting) {
            notifications.order(o, Notification.Type.MACHINE_REASSIGNED, "Máy " + code + " đang chờ dọn lồng",
                    "Lồng máy " + code + " còn đồ của khách trước, nhân viên sẽ cất đi. Đơn " + o.getCode() + " vẫn được giữ, bạn"
                            + " cứ đến đúng giờ. Có máy khác trống thì đơn tự chuyển sang máy đó.", null,
                    "DRUM_BLOCKED:" + leg.getLegNo() + ":" + leg.getMachineId());
        }
        return false;
    }

    /** Chuyển sang máy tốt nhất còn trống; false = không có máy nào, đơn giữ nguyên. */
    private boolean moveToFree(Order o, OrderLeg leg, String reason) {
        Instant now = clock.instant();
        MachineReservation r = support.reservation(leg);
        Instant start = r.getStartsAt().isBefore(now) ? now : r.getStartsAt();
        Instant currentEnd = r.getEndsAt().isAfter(start) ? r.getEndsAt() : start.plusSeconds(60);
        Instant end = currentEnd;
        List<Machine> sameType = machines.findByMachineTypeOrderByDisplayOrderAscCodeAsc(leg.getMachineType());
        List<Machine> candidates = new ArrayList<>();
        for (Machine m : sameType) {
            if (!m.usableNow()) {
                continue;
            }
            if (m.getId().equals(leg.getMachineId())) {
                continue;
            }
            if (m.getCapacityKg().compareTo(leg.getCapacityKg()) < 0) {
                continue;
            }
            if (!devices.isOnline(m.getId())) {
                continue;
            }
            candidates.add(m);
            Instant needed = endOn(o, leg, m, currentEnd, now);
            if (needed.isAfter(end)) {
                end = needed;
            }
        }
        List<UUID> candidateIds = new ArrayList<>();
        for (Machine m : candidates) {
            candidateIds.add(m.getId());
        }
        ScheduleSnapshot snap = support.snapshot(candidateIds, start, end);
        // Ưu tiên máy cùng giá, rồi máy đắt hơn (khách không trả thêm), cuối cùng máy rẻ hơn (không hoàn chênh).
        // Hai máy ngang nhau thì giữ máy đứng trước trong danh sách.
        // Máy mà lồng chưa ai xem xếp sau mọi máy đã sẵn sàng.
        long legPrice = leg.getPriceAmount();
        java.util.Set<UUID> unchecked = support.drumUnchecked(candidateIds);
        Machine target = null;
        for (Machine m : candidates) {
            if (!snap.free(m.getId(), start, endOn(o, leg, m, currentEnd, now), o.getId())) {
                continue;
            }
            int byDrum = target == null ? 0
                    : Boolean.compare(unchecked.contains(m.getId()), unchecked.contains(target.getId()));
            if (target == null || byDrum < 0 || (byDrum == 0 && comparePreference(m, target, legPrice) < 0)) {
                target = m;
            }
        }
        String fromCode = machineCode(leg.getMachineId());
        if (target == null) {
            return false;
        }
        releaseStart(leg, reason);
        support.move(leg, target.getId(), start, endOn(o, leg, target, currentEnd, now));
        applyMachine(o, leg, target, now);
        announceMove(o, leg, fromCode, target, reason, now);
        return true;
    }

    private void announceMove(Order o, OrderLeg leg, String fromCode, Machine target, String reason, Instant now) {
        String message = "Đơn " + o.getCode() + " chuyển từ máy " + fromCode + " sang máy " + target.getCode() + ".";
        notifications.order(o, Notification.Type.MACHINE_REASSIGNED, "Đổi máy", message, null,
                "MOVED:" + leg.getLegNo() + ":" + now.toEpochMilli());
        events.record(o.getId(), "MACHINE_REASSIGNED", o.getStatus(), o.getStatus(),
                Map.of("legNo", leg.getLegNo(), "from", fromCode, "to", target.getCode(), "reason", reason));
    }

    /**
     * Máy cùng loại, cùng giá, sức chứa không nhỏ hơn, nhận khách ngay, đang online, rảnh từ bây giờ tới hết lượt của
     * khách theo chu kỳ của chính máy đó (UAT G29). Khách đổi sang các máy này không trả thêm, không mất chênh lệch.
     * P4: "cùng giá" là giá theo khung giờ lúc này bằng giá đã chốt của chặng.
     */
    public List<Machine> samePriceFree(Order o, OrderLeg leg) {
        Instant now = clock.instant();
        Instant currentEnd = support.reservation(leg).getEndsAt();
        Instant end = currentEnd;
        com.laundry.machine.PriceProfileService.Pricer pricer = pricing.pricer();
        List<Machine> candidates = new ArrayList<>();
        for (Machine m : machines.findByMachineTypeOrderByDisplayOrderAscCodeAsc(leg.getMachineType())) {
            if (!m.usableNow() || m.getId().equals(leg.getMachineId()) || pricer.priceAt(m, now) != leg.getPriceAmount()
                    || m.getCapacityKg().compareTo(leg.getCapacityKg()) < 0 || !devices.isOnline(m.getId())) {
                continue;
            }
            candidates.add(m);
            Instant needed = endOn(o, leg, m, currentEnd, now);
            if (needed.isAfter(end)) {
                end = needed;
            }
        }
        List<UUID> candidateIds = new ArrayList<>();
        for (Machine m : candidates) {
            candidateIds.add(m.getId());
        }
        ScheduleSnapshot snap = support.snapshot(candidateIds, now, end);
        List<Machine> result = new ArrayList<>();
        for (Machine m : candidates) {
            if (snap.free(m.getId(), now, endOn(o, leg, m, currentEnd, now), o.getId())) {
                result.add(m);
            }
        }
        return result;
    }

    /**
     * Máy của lượt chưa trống (khách trước còn đồ, UAT KIO-24): chuyển sang máy {@link #samePriceFree} từ bây giờ, máy đã
     * được xem lồng xếp trước. Khác {@link #moveIfFree}: không chọn máy đắt hơn / rẻ hơn. false = không có máy nào.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean moveSamePrice(Order o, OrderLeg leg, String reason) {
        List<Machine> free = samePriceFree(o, leg);
        if (free.isEmpty()) {
            return false;
        }
        List<UUID> ids = new ArrayList<>();
        for (Machine m : free) {
            ids.add(m.getId());
        }
        java.util.Set<UUID> unchecked = support.drumUnchecked(ids);
        Machine target = free.get(0);
        for (Machine m : free) {
            if (!unchecked.contains(m.getId())) {
                target = m;
                break;
            }
        }
        Instant now = clock.instant();
        String fromCode = machineCode(leg.getMachineId());
        Instant end = endOn(o, leg, target, support.reservation(leg).getEndsAt(), now);
        releaseStart(leg, reason);
        support.move(leg, target.getId(), now, end);
        applyMachine(o, leg, target, now);
        announceMove(o, leg, fromCode, target, reason, now);
        return true;
    }

    /** Như {@link #reassign} nhưng không có máy thay thì giữ nguyên lượt; false = chưa chuyển. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean moveIfFree(Order o, OrderLeg leg, String reason) {
        return moveToFree(o, leg, reason);
    }

    /** Lượt đã đổi máy hoặc đã chạy: QR trả chênh lệch đổi máy cũ không còn trả được (UAT G20). */
    void cancelUpgrades(OrderLeg leg) {
        for (MachineSwitch s : switches.findByOrderLegIdAndStatus(leg.getId(), MachineSwitch.Status.PENDING_PAYMENT)) {
            s.setStatus(MachineSwitch.Status.EXPIRED);
            if (s.getPaymentIntentId() != null) payments.cancelIntent(s.getPaymentIntentId());
        }
    }

    /** Trước khi lượt rời máy: thu quyền START còn hiệu lực trên máy cũ để khách sau mở được máy đó (UAT G24). */
    public void releaseStart(OrderLeg leg, String reason) {
        if (leg.getStatus() == OrderLeg.Status.ACTIVATED) {
            activation.revoke(leg, reason);
        }
    }

    /** Máy {@code m} phải trống tới lúc này mới nhận được lượt ({@link Timeline#endAfterSwitch}). */
    public Instant endOn(Order o, OrderLeg leg, Machine m, Instant currentEnd, Instant now) {
        OrderPolicy p = support.policy(o);
        Instant deadline = Timeline.deadlineAfterSwitch(leg.getStartDeadlineAt(), o.getCheckedInAt() != null, now, p);
        boolean comboDryer = o.getService() == Order.Service.WASH_DRY && leg.getLegNo() == 2;
        return Timeline.endAfterSwitch(currentEnd, deadline, comboDryer, m.getCycleMinutes() + leg.getExtraMinutes(), p);
    }

    /** Như {@link #applyMachine(OrderLeg, Machine)}, kèm gia hạn bấm START cho khách đã check-in (UAT G1). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void applyMachine(Order o, OrderLeg leg, Machine target, Instant now) {
        leg.setStartDeadlineAt(Timeline.deadlineAfterSwitch(leg.getStartDeadlineAt(), o.getCheckedInAt() != null, now,
                support.policy(o)));
        applyMachine(leg, target);
    }

    /**
     * Cập nhật chặng theo máy mới (đã dời lịch giữ máy). Giá lượt giữ nguyên: máy rẻ hơn không hoàn chênh lệch, máy đắt
     * hơn khách không trả thêm.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void applyMachine(OrderLeg leg, Machine target) {
        cancelUpgrades(leg);
        leg.setCycleMinutes(target.getCycleMinutes());
        leg.setCapacityKg(target.getCapacityKg());
        if (leg.getStatus() == OrderLeg.Status.ACTIVATED) {
            leg.setStatus(OrderLeg.Status.SCHEDULED);
        }
        // Máy mới chưa từ chối lần nào: MachineRunService.activateDryerIfDue mở ngay.
        leg.setActivationExpiresAt(null);
    }

    /** Nhóm ưu tiên theo giá: 0 cùng giá, 1 đắt hơn, 2 rẻ hơn. */
    private static int priceTier(Machine m, long legPrice) {
        if (m.getPriceVnd() == legPrice) {
            return 0;
        }
        if (m.getPriceVnd() > legPrice) {
            return 1;
        }
        return 2;
    }

    /** So sánh mức ưu tiên hai máy: nhóm giá trước, rồi chênh lệch giá nhỏ hơn. */
    private static int comparePreference(Machine a, Machine b, long legPrice) {
        int byTier = Integer.compare(priceTier(a, legPrice), priceTier(b, legPrice));
        if (byTier != 0) {
            return byTier;
        }
        long gapA = Math.abs(a.getPriceVnd() - legPrice);
        long gapB = Math.abs(b.getPriceVnd() - legPrice);
        return Long.compare(gapA, gapB);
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
}
