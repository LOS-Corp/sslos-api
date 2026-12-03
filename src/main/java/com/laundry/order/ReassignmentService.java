package com.laundry.order;

import com.laundry.common.Money;
import com.laundry.device.DeviceCommandService;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineAvailabilityChanged;
import com.laundry.machine.MachineReservation;
import com.laundry.machine.MachineRepository;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import com.laundry.refund.Refund;
import com.laundry.refund.RefundService;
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
 * Sự cố từ phía cửa hàng (§12): khách không mất tiền, không tính vi phạm.
 * Máy được gán bị lỗi / mất kết nối / bảo trì trước giờ khách dùng: tự chuyển sang máy cùng loại, sức chứa không
 * nhỏ hơn, đang rảnh trong khoảng giữ máy; máy mới rẻ hơn thì hoàn phần chênh; không có máy thì hoàn 100%.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ReassignmentService {

    private final OrderRepository orders;
    private final OrderLegRepository legs;
    private final MachineRepository machines;
    private final BookingSupport support;
    private final BookingService booking;
    private final RefundService refunds;
    private final NotificationService notifications;
    private final DeviceCommandService devices;
    private final OrderEventLog events;
    private final Clock clock;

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
     * Chuyển một chặng chưa chạy sang máy khác. Trả false khi không có máy thay thế (đơn đã được hủy, hoàn 100%).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean reassign(Order o, OrderLeg leg, String reason) {
        Instant now = clock.instant();
        MachineReservation r = support.reservation(leg);
        Instant start = r.getStartsAt().isBefore(now) ? now : r.getStartsAt();
        Instant end = r.getEndsAt().isAfter(start) ? r.getEndsAt() : start.plusSeconds(60);
        List<Machine> sameType = machines.findByMachineTypeOrderByDisplayOrderAscCodeAsc(leg.getMachineType());
        List<Machine> candidates = new ArrayList<>();
        for (Machine m : sameType) {
            if (!m.sellable()) {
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
        }
        List<UUID> candidateIds = new ArrayList<>();
        for (Machine m : candidates) {
            candidateIds.add(m.getId());
        }
        ScheduleSnapshot snap = support.snapshot(candidateIds, start, end);
        // Ưu tiên máy cùng giá, rồi máy đắt hơn (khách không trả thêm), cuối cùng máy rẻ hơn (hoàn chênh).
        // Hai máy ngang nhau thì giữ máy đứng trước trong danh sách.
        long legPrice = leg.getPriceAmount();
        Machine target = null;
        for (Machine m : candidates) {
            if (!snap.free(m.getId(), start, end, o.getId())) {
                continue;
            }
            if (target == null || comparePreference(m, target, legPrice) < 0) {
                target = m;
            }
        }
        String fromCode = machineCode(leg.getMachineId());
        if (target == null) {
            log.warn("[REASSIGN] {} leg {}: no replacement for {}; refund", o.getCode(), leg.getLegNo(), fromCode);
            boolean otherLegUsed = false;
            for (OrderLeg l : legs.findByOrderIdOrderByLegNo(o.getId())) {
                if (!l.getId().equals(leg.getId()) && !l.notStarted() && l.getStatus() != OrderLeg.Status.CANCELLED) {
                    otherLegUsed = true;
                    break;
                }
            }
            if (otherLegUsed) {
                // Combo: đã giặt xong, máy sấy hỏng -> hoàn 100% giá chặng sấy.
                booking.cancelLeg(o, leg, leg.getPriceAmount(), Refund.Reason.STORE_FAULT, reason + "; không có máy thay thế");
            } else {
                booking.cancelForStoreFault(o, reason + "; không có máy thay thế");
            }
            return false;
        }
        support.move(leg, target.getId(), start, end);
        long diff = applyMachine(o, leg, target);
        String refundNote = diff > 0 ? "; hoàn chênh lệch " + Money.format(diff) : "";
        String message = "Đơn " + o.getCode() + " chuyển từ máy " + fromCode + " sang máy " + target.getCode()
                + refundNote + ".";
        notifications.order(o, Notification.Type.MACHINE_REASSIGNED, "Đổi máy", message, null);
        events.record(o.getId(), "MACHINE_REASSIGNED", o.getStatus(), o.getStatus(),
                Map.of("legNo", leg.getLegNo(), "from", fromCode, "to", target.getCode(), "reason", reason,
                        "refund", Math.max(0, diff)));
        return true;
    }

    /**
     * Cập nhật chặng theo máy mới (đã dời lịch giữ máy): máy rẻ hơn thì hạ giá chặng và hoàn phần chênh vào ví; máy đắt
     * hơn khách không trả thêm. Trả về số chênh đã giảm giá (0 nếu máy mới không rẻ hơn).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public long applyMachine(Order o, OrderLeg leg, Machine target) {
        long diff = leg.getPriceAmount() - target.getPriceVnd();
        if (diff > 0) {
            leg.setPriceAmount(target.getPriceVnd());
            o.setTotalAmount(o.getTotalAmount() - diff);
            o.setDepositAmount(Math.min(o.getDepositAmount(), o.getTotalAmount()));
            long refundable = o.getPaidAmount() - o.getRefundedAmount() - o.getForfeitedAmount() - o.getTotalAmount();
            if (refundable > 0) {
                refunds.auto(o, Math.min(diff, refundable), Refund.Reason.MACHINE_DOWNGRADE,
                        "Chuyển sang máy rẻ hơn " + target.getCode());
            }
        }
        leg.setCycleMinutes(target.getCycleMinutes());
        leg.setCapacityKg(target.getCapacityKg());
        if (leg.getStatus() == OrderLeg.Status.ACTIVATED) {
            leg.setStatus(OrderLeg.Status.SCHEDULED);
        }
        return Math.max(0, diff);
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
