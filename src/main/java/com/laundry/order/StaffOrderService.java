package com.laundry.order;

import com.laundry.audit.AuditService;
import com.laundry.common.Reasons;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceCommand;
import com.laundry.device.DeviceCommandService;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineReservation;
import com.laundry.machine.MachineRepository;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Nhân viên xử lý sự cố của một lượt (§12, §16). Mọi thao tác bắt buộc lý do và ghi nhật ký. */
@Service
@RequiredArgsConstructor
public class StaffOrderService {

    private final OrderRepository orders;
    private final OrderLegRepository legs;
    private final MachineRepository machines;
    private final BookingSupport support;
    private final BookingService booking;
    private final ReassignmentService reassignment;
    private final MachineRunService runs;
    private final com.laundry.notification.NotificationService notifications;
    private final DeviceCommandService commands;
    private final OrderEventLog events;
    private final AuditService audit;
    private final Clock clock;

    /**
     * Nhân viên dừng máy của khách. {@code storeFault} (máy kêu lạ, rò nước...): lượt chuyển sang INTERRUPTED để chạy
     * lại miễn phí hoặc bỏ lượt, kể cả khi máy mất kết nối (UAT G5; bo nối lại mà còn chạy thì hệ thống dừng). Không phải
     * lỗi cửa hàng: lượt coi như đã dùng, và chỉ dừng được khi máy còn kết nối.
     */
    @Transactional
    public Order stop(UUID orderId, int legNo, boolean storeFault, String rawReason) {
        String reason = Reasons.require(rawReason);
        support.lockSchedule();
        Order o = lockOrder(orderId);
        OrderLeg leg = leg(o, legNo);
        if (leg.getStatus() != OrderLeg.Status.RUNNING) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Máy không chạy");
        }
        boolean online = commands.isOnline(leg.getMachineId());
        if (!storeFault && !online) {
            throw new BusinessException(ErrorCode.DEVICE_NOT_CONNECTED, "Máy đang mất kết nối nên không dừng được."
                    + " Nếu máy hỏng hoặc mất điện, chọn lỗi cửa hàng để khách được chạy lại miễn phí.");
        }
        if (storeFault) {
            leg.setStatus(OrderLeg.Status.INTERRUPTED);
            leg.setFinishedAt(clock.instant());
        } else {
            // Lượt coi như đã dùng xong: báo khách lấy đồ, giặt + sấy thì mở máy sấy (UAT G6).
            runs.stoppedByStaff(leg, reason, false);
        }
        leg.setInterruptionReason(reason);
        if (online) {
            commands.send(commands.machineTarget(leg.getMachineId()), new DeviceCommandService.Spec("STOP", Map.of(),
                    DeviceCommand.Source.STAFF, reason, leg.getId(), null, null));
        }
        if (storeFault) runs.noticeInterrupted(o, leg);
        audit.user("ORDER_LEG_STOPPED", "order", orderId.toString(), reason, null,
                Map.of("legNo", legNo, "storeFault", storeFault, "online", online));
        if (storeFault) {
            events.record(o.getId(), "LEG_STOPPED_BY_STAFF", o.getStatus(), o.getStatus(),
                    Map.of("legNo", legNo, "storeFault", true, "reason", reason));
        }
        return o;
    }

    /**
     * Máy chạy lại được cho lượt bị gián đoạn: cùng loại, đang bán, có kết nối, rảnh từ bây giờ tới hết khung rerun (chờ START +
     * chu trình + lấy đồ + dọn), đúng như {@link #rerun} kiểm tra. Chính máy cũ luôn nằm trong danh sách ({@code sameMachine}); chưa
     * chạy lại được thì {@code blockedReason} nói đúng một lý do đang xảy ra (HT6-02).
     */
    @Transactional(readOnly = true)
    public java.util.List<SwitchOption> rerunOptions(UUID orderId, int legNo) {
        Order o = findOrder(orderId);
        OrderLeg leg = findLeg(o, legNo);
        if (leg.getStatus() != OrderLeg.Status.INTERRUPTED) {
            return java.util.List.of();
        }
        OrderPolicy p = support.policy(o);
        Instant now = clock.instant();
        java.util.List<SwitchOption> result = new ArrayList<>();
        Machine own = machines.findById(leg.getMachineId()).orElse(null);
        String ownProblem = own == null ? null : sameMachineProblem(own);
        if (ownProblem != null) result.add(rerunOption(own, true, ownProblem));
        for (Machine m : onlineAlternatives(leg)) {
            boolean same = m.getId().equals(leg.getMachineId());
            if (same && ownProblem != null) continue;
            Instant end = now.plus(Duration.ofMinutes(p.getStartWindowMinutes() + m.getCycleMinutes() + leg.getExtraMinutes()
                    + p.getUnloadMinutes() + p.getCleanupMinutes()));
            ScheduleSnapshot snap = support.snapshot(java.util.List.of(m.getId()), now, end);
            boolean free = snap.free(m.getId(), now, end, o.getId());
            if (free) result.add(rerunOption(m, same, null));
            else if (same) result.add(rerunOption(m, true, bookedProblem(m)));
        }
        return result;
    }

    private static SwitchOption rerunOption(Machine m, boolean same, String blockedReason) {
        return new SwitchOption(m.getId(), m.getCode(), m.getDisplayName(), m.getCapacityKg(), m.getCycleMinutes(), m.getPriceVnd(),
                same, blockedReason);
    }

    private static String bookedProblem(Machine m) {
        return "Máy " + m.getCode() + " có khách khác giữ giờ, không đủ thời gian chạy lại. Chọn máy khác";
    }

    /**
     * Máy hỏng giữa chừng: chạy lại miễn phí ngay bây giờ (§12), trên máy khác cùng loại hoặc trên chính máy cũ. Chính máy cũ thì
     * nhân viên phải xác nhận đã kiểm tra máy ({@code machineChecked}) (HT6-02).
     */
    @Transactional
    public Order rerun(UUID orderId, int legNo, UUID machineId, boolean machineChecked, String rawReason) {
        String reason = Reasons.require(rawReason);
        support.lockSchedule();
        Order o = lockOrder(orderId);
        OrderLeg leg = leg(o, legNo);
        if (leg.getStatus() != OrderLeg.Status.INTERRUPTED) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Chỉ chạy lại lượt bị gián đoạn do sự cố");
        }
        boolean sameMachine = leg.getMachineId().equals(machineId);
        if (sameMachine) requireReadyAgain(machineId, machineChecked);
        Machine m = sameTypeSellable(machineId, leg);
        OrderPolicy p = support.policy(o);
        Instant now = clock.instant();
        Instant end = now.plus(Duration.ofMinutes(p.getStartWindowMinutes() + m.getCycleMinutes() + leg.getExtraMinutes()
                + p.getUnloadMinutes() + p.getCleanupMinutes()));
        if (!support.snapshot(java.util.List.of(machineId), now, end).free(machineId, now, end, o.getId())) {
            if (sameMachine) throw new BusinessException(ErrorCode.MACHINE_UNAVAILABLE, bookedProblem(m));
            throw new BusinessException(ErrorCode.MACHINE_UNAVAILABLE);
        }
        support.moveReleased(leg, machineId, now, end);
        leg.setStatus(OrderLeg.Status.SCHEDULED);
        leg.setCycleMinutes(m.getCycleMinutes());
        leg.clearLastRun();
        leg.setStartDeadlineAt(now.plus(Duration.ofMinutes(p.getStartWindowMinutes())));
        legs.flush();
        ActivationService.Result r = booking.activateCurrentLeg(o, DeviceCommand.Source.STAFF, null, reason);
        audit.user("ORDER_LEG_RERUN", "order", orderId.toString(), reason, null,
                Map.of("legNo", legNo, "machine", m.getCode(), "activated", r.isOk(), "sameMachine", sameMachine,
                        "machineChecked", machineChecked));
        if (!r.isOk()) {
            throw new BusinessException(ErrorCode.DEVICE_NOT_CONNECTED, r.getProblem());
        }
        return o;
    }

    /** Vì sao chính máy vừa dừng chưa dùng lại được, một lý do cần xử lý trước nhất; null khi dùng được. */
    private String sameMachineProblem(Machine m) {
        if (m.getAdminStatus() == Machine.AdminStatus.ERROR) {
            return "Máy " + m.getCode() + " đang báo lỗi. Hoàn tất bảo trì máy trước, hoặc chọn máy khác";
        }
        if (m.drumBlocked()) {
            return "Lồng máy " + m.getCode() + " còn đồ của khách trước. Xử lý lồng trước, hoặc chọn máy khác";
        }
        if (!m.usableNow()) {
            return "Máy " + m.getCode() + " đang bảo trì hoặc ngừng dùng. Đưa máy vào hoạt động lại trước, hoặc chọn máy khác";
        }
        if (!commands.isOnline(m.getId())) {
            return "Máy " + m.getCode() + " đang mất kết nối. Chờ máy có mạng lại, hoặc chọn máy khác";
        }
        return null;
    }

    private void requireReadyAgain(UUID machineId, boolean machineChecked) {
        Machine m = machines.findById(machineId).orElseThrow(() -> BusinessException.notFound("máy"));
        String problem = sameMachineProblem(m);
        if (problem != null) {
            throw new BusinessException(m.usableNow() ? ErrorCode.DEVICE_NOT_CONNECTED : ErrorCode.MACHINE_UNAVAILABLE, problem);
        }
        if (!machineChecked) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Xác nhận đã kiểm tra máy " + m.getCode()
                    + " hoạt động bình thường trước khi chạy lại trên chính máy này");
        }
    }

    /** Hủy một lượt bị gián đoạn hoặc chưa chạy (sự cố cửa hàng...). Không hoàn tiền; khách cần thì gửi báo lỗi. */
    @Transactional
    public Order cancelLeg(UUID orderId, int legNo, String rawReason) {
        String reason = Reasons.require(rawReason);
        support.lockSchedule();
        Order o = lockOrder(orderId);
        OrderLeg leg = leg(o, legNo);
        boolean interrupted = leg.getStatus() == OrderLeg.Status.INTERRUPTED;
        if (!interrupted && !leg.notStarted()) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Chỉ hủy được lượt bị gián đoạn hoặc chưa chạy");
        }
        booking.cancelLeg(o, leg, reason);
        if (interrupted) {
            runs.openDryerAfterDroppedWash(o, leg);
        }
        audit.user("ORDER_LEG_CANCELLED", "order", orderId.toString(), reason, null, Map.of("legNo", legNo));
        return o;
    }

    /** Máy đổi được cho một lượt chưa chạy: cùng loại, đang bán, có kết nối, rảnh suốt khoảng giữ máy của lượt. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class SwitchOption {
        private final UUID machineId;
        private final String code;
        private final String displayName;
        private final java.math.BigDecimal capacityKg;
        private final int cycleMinutes;
        private final long priceVnd;
        /** Chạy lại trên chính máy vừa dừng: nhân viên phải xác nhận đã kiểm tra máy (HT6-02). Đổi máy thì luôn false. */
        private final boolean sameMachine;
        /** Chính máy vừa dừng mà chưa chạy lại được: lý do, câu cho nhân viên; null = chọn được. */
        private final String blockedReason;

        public SwitchOption(UUID machineId, String code, String displayName, java.math.BigDecimal capacityKg, int cycleMinutes, long priceVnd, boolean sameMachine, String blockedReason) {
            this.blockedReason = blockedReason;
            this.sameMachine = sameMachine;
            this.machineId = machineId;
            this.code = code;
            this.displayName = displayName;
            this.capacityKg = capacityKg;
            this.cycleMinutes = cycleMinutes;
            this.priceVnd = priceVnd;
        }
    }

    @Transactional(readOnly = true)
    public java.util.List<SwitchOption> switchOptions(UUID orderId, int legNo) {
        Order o = findOrder(orderId);
        OrderLeg leg = findLeg(o, legNo);
        if (!leg.notStarted() || !o.isOpen()) {
            return java.util.List.of();
        }
        MachineReservation r = support.reservation(leg);
        Instant now = clock.instant();
        Instant start = r.getStartsAt().isBefore(now) ? now : r.getStartsAt();
        Instant currentEnd = r.getEndsAt().isAfter(start) ? r.getEndsAt() : start.plusSeconds(60);
        Instant end = currentEnd;
        java.util.List<Machine> candidates = onlineAlternatives(leg);
        java.util.List<UUID> candidateIds = new ArrayList<>();
        for (Machine m : candidates) {
            candidateIds.add(m.getId());
            Instant needed = reassignment.endOn(o, leg, m, currentEnd, now);
            if (needed.isAfter(end)) {
                end = needed;
            }
        }
        ScheduleSnapshot snap = support.snapshot(candidateIds, start, end);
        java.util.List<SwitchOption> result = new ArrayList<>();
        for (Machine m : candidates) {
            if (!snap.free(m.getId(), start, reassignment.endOn(o, leg, m, currentEnd, now), o.getId())) {
                continue;
            }
            result.add(new SwitchOption(m.getId(), m.getCode(), m.getDisplayName(), m.getCapacityKg(),
                    m.getCycleMinutes(), m.getPriceVnd(), false, null));
        }
        return result;
    }

    /**
     * Chuyển một lượt chưa chạy sang máy khác (máy có vấn đề, đến sớm...). Giá lượt giữ nguyên: máy rẻ hơn không hoàn
     * chênh lệch, đắt hơn khách không trả thêm.
     */
    @Transactional
    public Order switchMachine(UUID orderId, int legNo, UUID machineId, String rawReason) {
        String reason = Reasons.require(rawReason);
        support.lockSchedule();
        Order o = lockOrder(orderId);
        if (!o.isOpen()) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn đã kết thúc");
        }
        OrderLeg leg = leg(o, legNo);
        if (!leg.notStarted()) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Lượt đã chạy");
        }
        if (leg.getMachineId().equals(machineId)) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Lượt đang ở máy này");
        }
        Machine m = sameTypeSellable(machineId, leg);
        MachineReservation r = support.reservation(leg);
        Instant now = clock.instant();
        Instant start = r.getStartsAt().isBefore(now) ? now : r.getStartsAt();
        Instant end = reassignment.endOn(o, leg, m, r.getEndsAt(), now);
        if (!support.snapshot(java.util.List.of(machineId), start, end).free(machineId, start, end, o.getId())) {
            throw new BusinessException(ErrorCode.MACHINE_UNAVAILABLE);
        }
        String from = machineCode(leg.getMachineId());
        reassignment.releaseStart(leg, reason);
        support.move(leg, machineId, start, end);
        reassignment.applyMachine(o, leg, m, now);
        orders.saveAndFlush(o);
        audit.user("ORDER_LEG_SWITCHED", "order", orderId.toString(), reason, Map.of("machine", from),
                Map.of("machine", m.getCode()));
        events.record(o.getId(), "MACHINE_SWITCHED", o.getStatus(), o.getStatus(),
                Map.of("legNo", legNo, "from", from, "to", m.getCode(), "reason", reason));
        String message = "Đơn " + o.getCode() + " chuyển từ máy " + from + " sang máy " + m.getCode() + ".";
        notifications.order(o, com.laundry.notification.Notification.Type.MACHINE_REASSIGNED, "Đổi máy", message, null,
                "MOVED:" + legNo + ":" + now.toEpochMilli());
        return o;
    }

    /** Chặng số legNo của đơn, đã khóa. */
    private OrderLeg leg(Order o, int legNo) {
        OrderLeg match = findLeg(o, legNo);
        Optional<OrderLeg> locked = legs.lock(match.getId());
        if (!locked.isPresent()) {
            throw BusinessException.notFound("chặng");
        }
        return locked.get();
    }

    /** Chặng số legNo của đơn (không khóa); không có thì báo không tìm thấy. */
    private OrderLeg findLeg(Order o, int legNo) {
        for (OrderLeg l : legs.findByOrderIdOrderByLegNo(o.getId())) {
            if (l.getLegNo() == legNo) {
                return l;
            }
        }
        throw BusinessException.notFound("chặng");
    }

    private Order lockOrder(UUID orderId) {
        Optional<Order> found = orders.lock(orderId);
        if (!found.isPresent()) {
            throw BusinessException.notFound("đơn");
        }
        return found.get();
    }

    private Order findOrder(UUID orderId) {
        Optional<Order> found = orders.findById(orderId);
        if (!found.isPresent()) {
            throw BusinessException.notFound("đơn");
        }
        return found.get();
    }

    /** Máy cùng loại với chặng, đang bán; không đúng thì báo MACHINE_TYPE_MISMATCH. */
    private Machine sameTypeSellable(UUID machineId, OrderLeg leg) {
        Optional<Machine> found = machines.findById(machineId);
        if (!found.isPresent()) {
            throw new BusinessException(ErrorCode.MACHINE_TYPE_MISMATCH);
        }
        Machine m = found.get();
        if (m.getMachineType() != leg.getMachineType() || !m.usableNow()) {
            throw new BusinessException(ErrorCode.MACHINE_TYPE_MISMATCH);
        }
        return m;
    }

    /** Máy cùng loại, đang bán, có kết nối (theo thứ tự hiển thị); lượt bị gián đoạn thì gồm cả chính máy đang gán. */
    private java.util.List<Machine> onlineAlternatives(OrderLeg leg) {
        java.util.List<Machine> sameType = machines.findByMachineTypeOrderByDisplayOrderAscCodeAsc(leg.getMachineType());
        java.util.List<Machine> result = new ArrayList<>();
        for (Machine m : sameType) {
            if (!m.usableNow()) {
                continue;
            }
            // Lượt gián đoạn chạy lại được trên chính máy này khi nhân viên đã kiểm tra máy; đổi máy thì bỏ máy đang gán.
            if (m.getId().equals(leg.getMachineId()) && leg.getStatus() != OrderLeg.Status.INTERRUPTED) {
                continue;
            }
            if (!commands.isOnline(m.getId())) {
                continue;
            }
            result.add(m);
        }
        return result;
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
