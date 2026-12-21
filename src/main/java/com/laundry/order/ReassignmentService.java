package com.laundry.order;

import com.laundry.device.DeviceCommandService;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineAvailabilityChanged;
import com.laundry.machine.MachineReservation;
import com.laundry.machine.MachineRepository;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import lombok.RequiredArgsConstructor;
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
 * nhỏ hơn, đang rảnh trong khoảng giữ máy; giá lượt giữ nguyên; không có máy thì hủy (không hoàn tiền).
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

    @EventListener
    @Transactional
    public void onMachineUnavailable(MachineAvailabilityChanged e) {
        if (e.isAvailable()) {
            return;
        }
        support.lockSchedule();
        List<OrderLeg> affected = legs.onMachine(e.getMachineId(),
                List.of(OrderLeg.Status.SCHEDULED, OrderLeg.Status.ACTIVATED));
        for (OrderLeg leg : affected) {
            Order o = orders.lock(leg.getOrderId()).get();
            if (!o.isOpen()) {
                continue;
            }
            reassign(o, leg, e.getReason());
        }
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
        boolean otherLegUsed = false;
        for (OrderLeg l : legs.findByOrderIdOrderByLegNo(o.getId())) {
            if (!l.getId().equals(leg.getId()) && !l.notStarted() && l.getStatus() != OrderLeg.Status.CANCELLED) {
                otherLegUsed = true;
                break;
            }
        }
        if (otherLegUsed) {
            // Combo: đã giặt xong, máy sấy hỏng -> hủy chặng sấy (không hoàn; khách cần thì gửi báo lỗi).
            booking.cancelLeg(o, leg, reason + "; không có máy thay thế");
        } else {
            booking.cancelForStoreFault(o, reason + "; không có máy thay thế");
        }
        return false;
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
                        + " tính vi phạm và bạn có thể gửi yêu cầu hoàn tiền.";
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
                            + " hết giờ vẫn chưa có máy, đơn không tính vi phạm và bạn có thể gửi yêu cầu hoàn tiền.", null,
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
