package com.laundry.order;

import com.laundry.audit.AuditService;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.BoardErrors;
import com.laundry.device.DeviceCommand;
import com.laundry.device.DeviceCommandService;
import com.laundry.device.DeviceEvents;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineAvailabilityChanged;
import com.laundry.machine.MachineRepository;
import com.laundry.machine.MachineReservation;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import com.laundry.security.Role;
import com.laundry.store.StoreSettings;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Máy chạy (§9, §10): vòng START với bo (START_REQUEST -> START_APPROVAL trong 5 s -> STARTED), máy xong, khách tự
 * dừng, máy hỏng giữa chừng; combo: máy giặt xong thì tự kích hoạt máy sấy, khách có 10' chuyển đồ.
 * "Đang chạy" chỉ khi máy báo STARTED, kích hoạt chưa đủ (§9).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class MachineRunService {

    /** Nhắc "sắp hết giờ lấy đồ" trước bao nhiêu phút. */
    static final int UNLOAD_REMIND_BEFORE_MINUTES = 3;

    private static final Set<String> IDLE_PHASES = Set.of("IDLE", "AVAILABLE");

    /** Chờ thêm sau hạn START của lượt chạy lại: bo nhận duyệt trong 5 s cuối rồi mới báo STARTED. */
    static final Duration START_REPORT_GRACE = Duration.ofSeconds(15);

    private final OrderRepository orders;
    private final OrderLegRepository legs;
    private final MachineRepository machines;
    private final BookingSupport support;
    private final BookingService booking;
    private final ActivationService activation;
    private final ReassignmentService reassignment;
    private final DeviceCommandService commands;
    private final NotificationService notifications;
    private final OrderEventLog events;
    private final AuditService audit;
    private final com.laundry.store.StoreService store;
    private final ApplicationEventPublisher publisher;
    private final com.laundry.realtime.RealtimePublisher realtime;
    private final Clock clock;

    // ==================================================================================
    // Kênh auth
    // ==================================================================================

    @EventListener
    public void onAuth(DeviceEvents.Auth e) {
        if (e.getMachineId() == null) return;
        JsonNode b = e.getBody();
        UUID authorizationId = uuid(b.path("authorizationId").asString(null));
        // Quyền chạy không gắn chặng đơn tự phục vụ (giặt hộ do nhân viên chạy máy): LaundryMachineService xử lý.
        DeviceCommand command = commands.find(authorizationId);
        if (command != null && "AUTHORIZE_START".equals(command.getCommandType()) && command.getOrderLegId() == null) {
            return;
        }
        switch (e.getType()) {
            case "START_REQUEST":
                startRequest(e, authorizationId, b);
                break;
            case "STARTED":
                started(e, authorizationId);
                break;
            case "AUTH_ACK":
                if (!b.path("success").asBoolean(false)) {
                    activationEnded(e, authorizationId, "Máy từ chối kích hoạt: " + b.path("reason").asString(""));
                }
                break;
            case "START_REJECTED":
            case "START_FAILED":
            case "AUTH_EXPIRED":
                activationEnded(e, authorizationId, e.getType() + " " + b.path("reason").asString(""));
                break;
            case "LOAD_WEIGHED":
                loadWeighed(e, authorizationId);
                break;
            default:
                log.debug("[RUN] {} auth {} ignored", e.getDeviceId(), e.getType());
                break;
        }
    }

    /** Khách bấm START: duyệt nếu kích hoạt còn hiệu lực và đơn đã trả đủ. Bo chờ tối đa 5 s. */
    private void startRequest(DeviceEvents.Auth e, UUID authorizationId, JsonNode b) {
        OrderLeg leg = legOf(e, authorizationId);
        Instant now = clock.instant();
        String denied = null;
        String approvedRunId = null;
        Order o = null;
        if (leg != null) {
            Optional<Order> found = orders.findById(leg.getOrderId());
            o = found.isPresent() ? found.get() : null;
        }
        if (leg == null || o == null) denied = "UNKNOWN_AUTHORIZATION";
        else if (leg.getStatus() != OrderLeg.Status.ACTIVATED) denied = "NOT_ACTIVATED";
        else if (leg.getActivationExpiresAt() == null || now.isAfter(leg.getActivationExpiresAt().plusSeconds(5))) denied = "EXPIRED";
        else if (!o.fullyPaid()) denied = "NOT_PAID";
        else if (!o.isOpen()) denied = "ORDER_CLOSED";
        else approvedRunId = leg.getId().toString();
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("authorizationId", String.valueOf(authorizationId));
        fields.put("startRequestId", b.path("startRequestId").asString(""));
        if (approvedRunId != null) fields.put("runId", approvedRunId);
        fields.put("result", denied == null ? "APPROVED" : "DENIED");
        fields.put("reason", denied == null ? "" : denied);
        fields.put("bootId", b.path("bootId").asString(""));
        fields.put("validForMs", 5000);
        commands.trySend(new DeviceCommandService.Target(e.getDeviceId(), b.path("machineId").asString("")),
                new DeviceCommandService.Spec("START_APPROVAL", fields, DeviceCommand.Source.SYSTEM, null,
                        leg == null ? null : leg.getId(), null, null));
        if (leg != null) events.device(leg.getOrderId(), denied == null ? "START_APPROVED" : "START_DENIED",
                e.getDeviceId(), denied == null ? Map.of() : Map.of("reason", denied));
    }

    @Transactional
    public void started(DeviceEvents.Auth e, UUID authorizationId) {
        OrderLeg leg = lockedLegOf(e, authorizationId);
        if (leg == null || !leg.notStarted()) return;
        begin(leg);
    }

    /** Máy bắt đầu chạy lượt này (bo báo STARTED, hoặc gói trạng thái cho thấy máy đang chạy đúng lượt). */
    private void begin(OrderLeg leg) {
        Order o = orders.lock(leg.getOrderId()).get();
        OrderPolicy p = support.policy(o);
        Instant now = clock.instant();
        reassignment.cancelUpgrades(leg);
        leg.setStatus(OrderLeg.Status.RUNNING);
        leg.setStartedAt(now);
        leg.setExpectedEndAt(now.plus(Duration.ofMinutes(leg.getCycleMinutes() + leg.getExtraMinutes())));
        // Khách đến đúng giờ thì máy xong sớm hơn: trả phần thời gian trống cho kiosk bán (§6.2).
        support.tryResize(leg, support.reservation(leg).getStartsAt(),
                Timeline.endAfterStart(now, leg.getCycleMinutes(), leg.getExtraMinutes(), p));
        Order.Status before = o.getStatus();
        if (o.getStatus() == Order.Status.CONFIRMED) o.setStatus(Order.Status.IN_PROGRESS);
        remindEnding(o, leg, now);
        events.record(o.getId(), "LEG_RUNNING", before, o.getStatus(), Map.of("legNo", leg.getLegNo(),
                "machine", machineCode(leg), "expectedEnd", leg.getExpectedEndAt().toString()));
        if (o.getService() == Order.Service.WASH_DRY && leg.getLegNo() == 2) washerEmptiedByDryerStart(o);
    }

    /**
     * Giặt + sấy: máy sấy đã chạy nghĩa là khách đã chuyển đồ khỏi máy giặt. Chặng giặt còn chờ lấy đồ thì xong như khách
     * bấm "Đã lấy hết đồ": nhả máy ngay, không việc kiểm lồng, không nhắc hết giờ lấy đồ.
     */
    private void washerEmptiedByDryerStart(Order o) {
        for (OrderLeg washer : legs.findByOrderIdOrderByLegNo(o.getId())) {
            if (washer.getLegNo() != 1 || washer.getStatus() != OrderLeg.Status.AWAITING_UNLOAD) continue;
            notifications.cancelUnloadReminders(o.getId());
            events.record(o.getId(), "UNLOADED_BY_CUSTOMER", o.getStatus(), o.getStatus(),
                    Map.of("legNo", washer.getLegNo(), "machine", machineCode(washer), "via", "DRYER_START"));
            completeUnload(washer.getId(), true);
        }
    }

    /** Hẹn tin "còn 5 phút" theo giờ xong hiện tại; tin đã hẹn theo giờ cũ bị hủy (mua thêm phút sấy, UAT G30). */
    void remindEnding(Order o, OrderLeg leg, Instant now) {
        notifications.cancelCycleReminders(o.getId());
        Instant ending = leg.getExpectedEndAt().minus(Duration.ofMinutes(5));
        if (ending.isAfter(now)) {
            notifications.order(o, Notification.Type.CYCLE_ENDING, "Máy sắp xong",
                    "Máy " + machineCode(leg) + " còn 5 phút.", ending, "END:" + leg.getLegNo());
        }
    }

    /** Kích hoạt hết hiệu lực trên máy (hết 3 phút, máy từ chối...): khách quét lại QR để kích hoạt lại. */
    @Transactional
    public void activationEnded(DeviceEvents.Auth e, UUID authorizationId, String why) {
        OrderLeg l = lockedLegOf(e, authorizationId);
        if (l == null || l.getStatus() != OrderLeg.Status.ACTIVATED) {
            return;
        }
        if (!isLatestAuthorization(l, authorizationId)) {
            return;
        }
        l.setActivationExpiresAt(clock.instant());
        // Lượt chạy lại: giữ ACTIVATED, job expireActivation trả về "bị gián đoạn" và nhả máy. Máy sấy của đơn giặt + sấy
        // mà máy từ chối khi khách còn giờ chuyển đồ: activateDryerIfDue mở lại, không tính là khách đến muộn (UAT G16).
        boolean refused = !"AUTH_EXPIRED".equals(e.getType()) && l.getStartDeadlineAt() != null
                && l.getStartDeadlineAt().isAfter(clock.instant());
        if (!l.awaitingRerun() && (!isComboDryer(l) || refused)) l.setStatus(OrderLeg.Status.SCHEDULED);
        events.device(l.getOrderId(), "ACTIVATION_ENDED", e.getDeviceId(), Map.of("why", why.trim()));
    }

    /** Máy giặt có cân: tự phục vụ không cân đồ (§4.1), luôn cho chạy. */
    private void loadWeighed(DeviceEvents.Auth e, UUID authorizationId) {
        OrderLeg leg = legOf(e, authorizationId);
        long seconds = leg == null || leg.getActivationExpiresAt() == null ? 60
                : Math.max(10, Duration.between(clock.instant(), leg.getActivationExpiresAt()).toSeconds());
        commands.trySend(new DeviceCommandService.Target(e.getDeviceId(), e.getBody().path("machineId").asString("")),
                DeviceCommandService.Spec.system("LOAD_VERDICT", Map.of("authorizationId", String.valueOf(authorizationId),
                        "accepted", true, "reason", "", "expiresInSeconds", seconds)));
    }

    // ==================================================================================
    // Trạng thái máy
    // ==================================================================================

    @EventListener
    @Transactional
    public void onSnapshot(DeviceEvents.Snapshot e) {
        if (e.getMachineId() == null) return;
        JsonNode b = e.getBody();
        String status = b.path("status").asString("").toUpperCase();
        String phase = b.path("phase").asString("").toUpperCase();
        boolean running = b.path("running").asBoolean(false);
        missedStart(e, running);
        // Khóa thẳng các lượt, không đọc thường rồi mới khóa: tránh lệch version với giao dịch mua thêm phút (UAT KIO-18).
        List<OrderLeg> runningLegs = legs.lockOnMachine(e.getMachineId(), List.of(OrderLeg.Status.RUNNING));
        Instant now = clock.instant();
        for (OrderLeg leg : runningLegs) {
            String runId = b.path("runId").asString("");
            if (!runId.isEmpty() && !runId.equals(leg.getId().toString())) continue;
            if ("COMPLETED".equals(phase) || "COMPLETED".equals(status)) {
                completed(leg);
            } else if ("ERROR".equals(status)) {
                deviceFault(leg, BoardErrors.text(b.path("error").asString("")));
            } else if (!running && IDLE_PHASES.contains(phase) && leg.getStartedAt() != null
                    && leg.getStartedAt().isBefore(now.minusSeconds(30))) {
                if (stoppedAtStaffRequest(leg)) continue;
                // Khách không tự dừng được máy: về rảnh khi chưa xong là mất điện / khởi động lại (UAT G4).
                boolean restarted = DeviceRestart.since(b, leg.getStartedAt(), now);
                if (DeviceRestart.nearEnd(restarted, leg.getExpectedEndAt(), leg.getUpdatedAt(), now)) finish(leg);
                else interrupted(leg, restarted ? OrderLeg.RESTARTED : "Máy bị dừng trước khi xong");
            } else if (running && b.has("remainingSeconds")) {
                leg.setExpectedEndAt(now.plusSeconds(b.path("remainingSeconds").asLong(0)));
            }
        }
        if (!running) restartSeen(e, now);
        strayRun(e, running, status, now);
    }

    /**
     * Máy mất điện lâu nên lượt đã ghi {@link #LINK_LOST}; bo nối lại và cho thấy đã khởi động lại sau khi lượt bắt đầu thì đúng
     * là mất điện, không hỏng: khách tự chạy lại được trên chính máy này (HT6-02).
     */
    private void restartSeen(DeviceEvents.Snapshot e, Instant now) {
        for (OrderLeg seen : legs.onMachine(e.getMachineId(), List.of(OrderLeg.Status.INTERRUPTED))) {
            if (!LINK_LOST.equals(seen.getInterruptionReason()) || !DeviceRestart.since(e.getBody(), seen.getStartedAt(), now)) continue;
            OrderLeg leg = lockOrNull(seen.getId());
            if (leg == null || leg.getStatus() != OrderLeg.Status.INTERRUPTED || !LINK_LOST.equals(leg.getInterruptionReason())) continue;
            leg.setInterruptionReason(OrderLeg.RESTARTED);
            realtime.orderChanged(leg.getOrderId(), "LEG_INTERRUPTED");
        }
    }

    /**
     * Bo báo đã chạy hết chu trình. Nhân viên đã bấm "Dừng máy" ở trang Máy (lệnh không gắn lượt) trong lúc lượt chạy và bo đã
     * nhận lệnh thì đó là dừng sớm chứ không phải giặt xong: ghi như khi dừng từ đơn (HT1-14). Bo lắp thêm từ chối lệnh dừng và
     * báo "xong" ngay khi nhân viên dừng tại máy (mất tín hiệu chạy), nên xong sớm sau khi từ chối cũng là nhân viên dừng (VN-08).
     */
    private void completed(OrderLeg leg) {
        if (leg.getStatus() != OrderLeg.Status.RUNNING) return;
        DeviceCommand stop = leg.getStartedAt() == null ? null : commands.staffStopSince(leg.getMachineId(), leg.getStartedAt());
        if (stop != null && stop.getStatus() == DeviceCommand.Status.ACKED) {
            stoppedByStaff(leg, stopReason(stop), false);
            return;
        }
        DeviceCommand refused = leg.getStartedAt() == null ? null : commands.staffStopAskedSince(leg.getMachineId(), leg.getStartedAt());
        if (refused != null && refused.getStatus() == DeviceCommand.Status.FAILED
                && !DeviceRestart.nearEnd(false, leg.getExpectedEndAt(), null, clock.instant())) {
            stoppedByStaff(leg, stopReason(refused), true);
        } else {
            finish(leg);
        }
    }

    /**
     * Máy về rảnh khi chưa chạy hết chu trình mà nhân viên đã yêu cầu dừng trong lúc lượt chạy: ghi nhân viên dừng, không phải
     * lỗi cửa hàng. Bo từ chối lệnh thì nhân viên đã ra dừng tại máy (VN-08).
     */
    private boolean stoppedAtStaffRequest(OrderLeg leg) {
        DeviceCommand stop = commands.staffStopAskedSince(leg.getMachineId(), leg.getStartedAt());
        if (stop == null) return false;
        stoppedByStaff(leg, stopReason(stop), stop.getStatus() == DeviceCommand.Status.FAILED);
        return true;
    }

    private static String stopReason(DeviceCommand stop) {
        return stop.getReason() == null || stop.getReason().isBlank() ? "Nhân viên dừng máy" : stop.getReason();
    }

    /**
     * Nhân viên dừng máy, không phải lỗi cửa hàng: lượt coi như đã dùng như {@link #finish}, nhưng lịch sử chỉ có một dòng "nhân viên
     * dừng máy" (kèm số giây còn lại), không có dòng "máy chạy xong" (L4-11). {@code atMachine}: dừng tại máy, không phải từ xa.
     */
    void stoppedByStaff(OrderLeg leg, String reason, boolean atMachine) {
        if (leg.getStatus() != OrderLeg.Status.RUNNING) return;
        Order o = orders.lock(leg.getOrderId()).get();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("legNo", leg.getLegNo());
        data.put("machine", machineCode(leg));
        data.put("storeFault", false);
        data.put("reason", reason);
        if (atMachine) data.put("atMachine", true);
        if (leg.getExpectedEndAt() != null) {
            data.put("remainingSeconds", Math.max(0, Duration.between(clock.instant(), leg.getExpectedEndAt()).toSeconds()));
        }
        events.record(o.getId(), "LEG_STOPPED_BY_STAFF", o.getStatus(), o.getStatus(), data);
        end(leg, true);
        leg.setInterruptionReason(reason);
    }

    /** Tin STARTED bị mất nhưng máy đang chạy đúng lượt đang chờ START: ghi nhận đã chạy, khỏi thành "không đến" (UAT G26). */
    private void missedStart(DeviceEvents.Snapshot e, boolean running) {
        UUID runId = uuid(e.getBody().path("runId").asString(null));
        if (!running || runId == null) return;
        OrderLeg leg = lockOrNull(runId);
        if (leg == null || !leg.notStarted() || !leg.getMachineId().equals(e.getMachineId())) return;
        log.info("[RUN] {} is running leg {} whose STARTED message was lost", e.getDeviceId(), leg.getId());
        begin(leg);
    }

    /**
     * Bo nối lại và báo một lượt ở đây đã ghi gián đoạn, đã bỏ hoặc đã chuyển máy (UAT G5): còn chạy thì dừng hẳn, báo lỗi
     * thì máy chờ nhân viên kiểm tra. Lượt đã dừng / đã xong mà máy vẫn quay (lệnh STOP thất lạc, SC-26) cũng dừng lại. Lượt
     * giữ nguyên kết quả đã ghi.
     */
    private void strayRun(DeviceEvents.Snapshot e, boolean running, String status, Instant now) {
        UUID runId = uuid(e.getBody().path("runId").asString(null));
        if (runId == null || (!running && !"ERROR".equals(status))) return;
        Optional<OrderLeg> found = legs.findById(runId);
        if (!found.isPresent()) return;
        OrderLeg leg = found.get();
        boolean over = leg.getStatus() == OrderLeg.Status.INTERRUPTED || leg.getStatus() == OrderLeg.Status.CANCELLED
                || running && !leg.notStarted() && leg.getStatus() != OrderLeg.Status.RUNNING;
        if (!over && leg.getMachineId().equals(e.getMachineId())) return;
        if (!running) {
            machineFault(e.getMachineId(), BoardErrors.text(e.getBody().path("error").asString("")));
        } else if (!commands.stopSentSince(leg.getId(), now.minusSeconds(30))) {
            commands.trySend(new DeviceCommandService.Target(e.getDeviceId(), e.getBody().path("machineId").asString("")),
                    new DeviceCommandService.Spec("STOP", Map.of(), DeviceCommand.Source.SYSTEM,
                            "Lượt đã kết thúc mà máy vẫn chạy", leg.getId(), null, null));
        }
    }

    @EventListener
    @Transactional
    public void onEvent(DeviceEvents.Event e) {
        if (e.getMachineId() == null) return;
        if ("STATE_CHANGED".equals(e.getType()) && "COMPLETED".equalsIgnoreCase(e.getBody().path("phase").asString(""))) {
            String runId = e.getBody().path("runId").asString("");
            for (OrderLeg l : legs.onMachine(e.getMachineId(), List.of(OrderLeg.Status.RUNNING))) {
                if (runId.isEmpty() || runId.equals(l.getId().toString())) {
                    OrderLeg locked = legs.lock(l.getId()).get();
                    completed(locked);
                }
            }
        }
    }

    /** Máy chạy xong: khách có 10' lấy đồ; combo thì mở máy sấy (§9, §10.1). */
    void finish(OrderLeg leg) {
        end(leg, false);
    }

    /** {@code stopped}: nhân viên dừng máy; việc còn lại như khi máy chạy xong, chỉ khác lời báo khách và lịch sử đơn. */
    private void end(OrderLeg leg, boolean stopped) {
        if (leg.getStatus() != OrderLeg.Status.RUNNING) return;
        Order o = orders.lock(leg.getOrderId()).get();
        OrderPolicy p = support.policy(o);
        Instant now = clock.instant();
        leg.setStatus(OrderLeg.Status.AWAITING_UNLOAD);
        leg.setFinishedAt(now);
        runEnded(o, leg);
        notifications.cancelCycleReminders(o.getId());
        support.tryResize(leg, support.reservation(leg).getStartsAt(), Timeline.endAfterFinish(now, p));
        // Máy giặt của giặt + sấy: đồ sang máy sấy, hạn là hạn START máy sấy (báo riêng khi máy sấy mở), không phải hạn lấy đồ.
        notifications.order(o, Notification.Type.CYCLE_DONE, stopped ? "Cửa hàng đã dừng máy" : "Máy đã xong",
                washerOfCombo(o, leg)
                        ? "Máy " + machineCode(leg) + (stopped ? " đã được nhân viên dừng." : " đã giặt xong.") + " Mời chuyển đồ sang máy sấy; máy sấy sẽ báo khi sẵn sàng."
                        : "Máy " + machineCode(leg) + (stopped ? " đã được nhân viên dừng" : " đã xong") + ", bạn có " + p.getUnloadMinutes() + " phút lấy đồ (trước "
                        + CheckInService.when(now.plus(Duration.ofMinutes(p.getUnloadMinutes())), now) + "). Quá giờ, nhân viên lấy đồ ra giữ tối đa "
                        + store.settings().getLostItemDisposeDays() + " ngày." + checkoutRewardHint(),
                null, "DONE:" + leg.getLegNo());
        // Khách thường ra ngoài trong lúc máy chạy: nhắc lần nữa trước khi hết giờ lấy đồ (máy giặt của đơn giặt + sấy
        // thì đã có nhắc chuyển đồ sang máy sấy).
        Instant unloadEnd = now.plus(Duration.ofMinutes(p.getUnloadMinutes()));
        if (!washerOfCombo(o, leg) && p.getUnloadMinutes() > UNLOAD_REMIND_BEFORE_MINUTES) {
            notifications.order(o, Notification.Type.UNLOAD_ENDING, "Sắp hết giờ lấy đồ",
                    "Còn " + UNLOAD_REMIND_BEFORE_MINUTES + " phút để lấy đồ ở máy " + machineCode(leg)
                            + ". Lấy xong, bấm \"Đã lấy hết đồ\" để nhường máy cho khách sau.",
                    unloadEnd.minus(Duration.ofMinutes(UNLOAD_REMIND_BEFORE_MINUTES)));
        }
        if (!stopped) events.record(o.getId(), "LEG_FINISHED", o.getStatus(),
                o.getStatus(), Map.of("legNo", leg.getLegNo(), "machine", machineCode(leg)));
        if (o.getService() == Order.Service.WASH_DRY && leg.getLegNo() == 1) {
            // Chặng sấy (chặng 2) chưa chạy: mở máy sấy
            for (OrderLeg dryer : legs.findByOrderIdOrderByLegNo(o.getId())) {
                if (dryer.getLegNo() == 2 && dryer.notStarted()) {
                    openDryer(o, dryer, p, now);
                    break;
                }
            }
            holdWasherForTransfer(o);
        }
    }

    /** Giữ máy giặt theo hạn chuyển đồ mới nhất của đơn; gọi định kỳ vì hạn đổi ở nhiều chỗ (gia hạn, đổi máy sấy, chờ dọn lồng). */
    @Transactional
    public void holdWasherForTransfer(UUID orderId) {
        support.lockSchedule();
        Optional<Order> o = orders.lock(orderId);
        if (o.isPresent() && o.get().isOpen()) holdWasherForTransfer(o.get());
    }

    /**
     * Đồ còn nằm ở máy giặt tới khi khách chuyển sang máy sấy: khoảng giữ máy giặt kéo tới hạn chuyển đồ (và phần dọn máy),
     * không lấn khách đặt sau (HT5-21). Vướng khách sau thì báo khách lấy đồ ra trước giờ đó.
     */
    private void holdWasherForTransfer(Order o) {
        List<OrderLeg> all = support.legs(o.getId());
        for (OrderLeg washer : all) {
            Instant by = BookingSupport.transferBy(o, washer, all);
            if (by == null) continue;
            MachineReservation r = support.reservation(washer);
            Instant wanted = by.plus(Duration.ofMinutes(support.policy(o).getCleanupMinutes()));
            if (!r.isActive() || !wanted.isAfter(r.getEndsAt())) return;
            Instant next = support.extendEnd(washer, wanted);
            if (next == null || !by.isAfter(next)) return;
            String at = CheckInService.when(next, clock.instant());
            notifications.order(o, Notification.Type.UNLOAD_ENDING, "Lấy đồ khỏi máy giặt trước " + at, "Máy giặt " + machineCode(washer)
                    + " có khách kế tiếp. Lấy đồ ra trước " + at + ", rồi bỏ vào máy sấy và bấm START trước "
                    + CheckInService.when(by, clock.instant()) + ".", null, "WASHER_NEXT:" + next.getEpochSecond());
            return;
        }
    }

    /**
     * Lượt vừa rời RUNNING. Phát đồng bộ trong cùng giao dịch: {@link DryerExtensionService} đóng phiếu mua thêm phút đang
     * chờ trả (UAT KIO-16). Dùng sự kiện vì DryerExtensionService đã phụ thuộc MachineRunService.
     */
    public static final class RunEnded {
        private final Order order;
        private final OrderLeg leg;

        public RunEnded(Order order, OrderLeg leg) {
            this.order = order;
            this.leg = leg;
        }

        public Order getOrder() {
            return order;
        }

        public OrderLeg getLeg() {
            return leg;
        }
    }

    private void runEnded(Order o, OrderLeg leg) {
        if (leg.getMachineType() == Machine.Type.DRYER) publisher.publishEvent(new RunEnded(o, leg));
    }

    /** Combo: máy sấy được giữ từ lúc máy giặt xong; khách có {@code transferMinutes} để bấm START (§9). */
    private void openDryer(Order o, OrderLeg dryer, OrderPolicy p, Instant now) {
        Machine m = machines.findById(dryer.getMachineId()).get();
        if (!m.inService()) {
            if (!reassignment.reassign(o, dryer, "Máy sấy " + m.getCode() + " không dùng được")) return;
        } else if (commands.link(m.getId()) == DeviceCommandService.Link.LOST) {
            reassignment.moveOrHold(o, dryer);
        } else if (m.drumBlocked()) {
            reassignment.moveIfFree(o, dryer, "Lồng máy " + m.getCode() + " còn đồ của khách trước");
        }
        MachineReservation r = support.reservation(dryer);
        Instant from = r.getStartsAt().isAfter(now) ? r.getStartsAt() : now;
        if (r.getStartsAt().isAfter(now)) {
            // Khoảng giữ tính theo lúc giặt xong muộn nhất: dời về lúc máy sấy thật sự trống (không kéo dài, không lấn
            // khách sau). Khách trước còn đồ thì đó là lúc họ lấy đồ + dọn xong (UAT KIO-24).
            Duration length = dryerLength(dryer, p);
            Instant freeAt = freeFrom(support.snapshot(List.of(dryer.getMachineId()), now, r.getEndsAt()),
                    dryer.getMachineId(), o.getId(), now, r.getStartsAt(), length);
            if (freeAt.isBefore(r.getStartsAt()) && support.tryResize(dryer, freeAt, freeAt.plus(length))) from = freeAt;
            // Vẫn phải chờ: đổi sang máy sấy cùng giá đang trống, khách không trả thêm.
            if (from.isAfter(now.plusSeconds(30)) && reassignment.moveSamePrice(o, dryer,
                    "Máy sấy " + machineCode(dryer) + " đang có đồ khách trước")) {
                support.tryResize(dryer, now, now.plus(dryerLength(dryer, p)));
                from = now;
            }
        }
        if (!from.isAfter(now)) {
            // Giặt xong trễ (chạy lại sau sự cố): khoảng giữ cũ có thể đã hết, không được lấn khách sau (UAT G28).
            if (!fitDryer(o, dryer, p, now)) return;
        } else {
            dryer.setStartDeadlineAt(from.plus(Duration.ofMinutes(p.getTransferMinutes())));
            if (from.isAfter(now.plusSeconds(30))) dryerBusy(o, dryer, from, now);
        }
        // Không có máy sấy khác: giữ lượt chờ nhân viên dọn lồng, activateDryerIfDue mở khi dọn xong.
        if (machines.findById(dryer.getMachineId()).get().drumBlocked()) {
            reassignment.moveOrHoldForDrum(o, dryer, false);
            return;
        }
        // Máy sấy mất kết nối: giữ lượt, activateDryerIfDue mở khi máy nối lại (UAT G3).
        if (!from.isAfter(now.plusSeconds(30)) && !DeviceCommandService.Link.down(commands.link(dryer.getMachineId()))) {
            activateDryer(o, dryer, now);
        }
    }

    /** Máy sấy của combo được giữ từ lúc mở: chuyển đồ + sấy + lấy đồ + dọn. */
    private static Duration dryerLength(OrderLeg dryer, OrderPolicy p) {
        return Duration.ofMinutes(p.getTransferMinutes() + dryer.getCycleMinutes() + p.getUnloadMinutes()
                + p.getCleanupMinutes());
    }

    /**
     * Lúc sớm nhất trong [from, latest] máy trống đủ {@code length}, bỏ qua khoảng giữ của chính đơn {@code orderId};
     * không có thì {@code latest} (mốc đơn đang giữ).
     */
    static Instant freeFrom(ScheduleSnapshot snap, UUID machineId, UUID orderId, Instant from, Instant latest,
                            Duration length) {
        Instant at = new ScheduleSnapshot(snap.of(machineId, orderId)).earliestFree(machineId, from, latest, length);
        return at == null || at.isAfter(latest) ? latest : at;
    }

    /** Giặt xong mà máy sấy còn đồ khách trước, không có máy cùng giá trống: giữ lượt, tới giờ trống thì máy tự mở. */
    private void dryerBusy(Order o, OrderLeg dryer, Instant freeAt, Instant now) {
        String code = machineCode(dryer);
        dryer.setPlannedStartAt(freeAt);
        events.record(o.getId(), "DRYER_BUSY", o.getStatus(), o.getStatus(),
                Map.of("legNo", dryer.getLegNo(), "machine", code, "freeAt", freeAt.toString()));
        notifications.order(o, Notification.Type.MACHINE_REASSIGNED, "Máy sấy " + code + " chưa trống",
                "Máy sấy " + code + " đang có đồ khách trước, dự kiến rảnh " + CheckInService.when(freeAt, now)
                        + ". Tới giờ máy tự mở; hoặc tới kiosk quét vé để chọn máy khác.", null,
                "DRYER_BUSY:" + dryer.getMachineId() + ":" + freeAt.getEpochSecond());
    }

    /**
     * Máy sấy phải trống đủ từ bây giờ: chuyển đồ + sấy + lấy đồ + dọn. Không đủ thì rút giờ chuyển đồ còn một lần bấm
     * START, vẫn không đủ thì tìm máy sấy khác. false = không có máy nào, lượt sấy đã hủy.
     */
    private boolean fitDryer(Order o, OrderLeg dryer, OrderPolicy p, Instant now) {
        MachineReservation r = support.reservation(dryer);
        Instant start = r.getEndsAt().isAfter(now) ? r.getStartsAt() : now;
        int shortest = Math.min(p.getStartWindowMinutes(), p.getTransferMinutes());
        for (int minutes : new int[] {p.getTransferMinutes(), shortest}) {
            Instant deadline = now.plus(Duration.ofMinutes(minutes));
            Instant needed = Timeline.endAfterStart(deadline, dryer.getCycleMinutes(), dryer.getExtraMinutes(), p);
            if (!needed.isAfter(r.getEndsAt()) || support.tryResize(dryer, start, needed)) {
                dryer.setStartDeadlineAt(deadline);
                return true;
            }
        }
        dryer.setStartDeadlineAt(now.plus(Duration.ofMinutes(p.getTransferMinutes())));
        return reassignment.reassign(o, dryer, "Máy sấy " + machineCode(dryer) + " không còn đủ giờ trống");
    }

    /**
     * Combo mà lượt giặt {@code dropped} bị bỏ vì sự cố: mở máy sấy khách đã trả tiền. Máy sấy phải còn trống đủ một lượt
     * (khách đặt sau giữ đúng giờ); không đủ thì tìm máy sấy khác, không có nữa thì đơn đóng là lỗi cửa hàng.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void openDryerAfterDroppedWash(Order o, OrderLeg dropped) {
        if (!o.isOpen() || o.getService() != Order.Service.WASH_DRY || dropped.getLegNo() != 1) return;
        OrderLeg dryer = null;
        for (OrderLeg l : support.legs(o.getId())) {
            if (isComboDryer(l) && l.getStatus() == OrderLeg.Status.SCHEDULED) dryer = l;
        }
        if (dryer == null) return;
        OrderPolicy p = support.policy(o);
        Instant now = clock.instant();
        Instant start = support.reservation(dryer).getStartsAt();
        if (!start.isAfter(now)) {
            Instant deadline = now.plus(Duration.ofMinutes(p.getTransferMinutes()));
            dryer.setStartDeadlineAt(deadline);
            if (!support.tryResize(dryer, start, Timeline.endAfterStart(deadline, dryer.getCycleMinutes(), 0, p))
                    && !reassignment.reassign(o, dryer, "Máy sấy " + machineCode(dryer) + " không còn đủ giờ trống")) {
                return;
            }
        }
        openDryer(o, dryer, p, now);
    }

    /** Gọi từ openDryer hoặc từ job khi máy sấy tới lượt. */
    void activateDryer(Order o, OrderLeg dryer, Instant now) {
        int minutes = (int) Math.max(1, Duration.between(now, dryer.getStartDeadlineAt()).toMinutes());
        ActivationService.Result r = activation.activate(o, dryer, DeviceCommand.Source.SYSTEM, null, null, minutes);
        if (r.isOk()) {
            notifications.order(o, Notification.Type.CYCLE_DONE, "Mời chuyển đồ sang máy sấy",
                    "Máy sấy " + r.getMachineCode() + " đã sẵn sàng; bấm START trong " + minutes + " phút.", null,
                    "DRYER_READY:" + dryer.getStartDeadlineAt().getEpochSecond());
        } else {
            events.record(o.getId(), "ACTIVATION_FAILED", o.getStatus(), o.getStatus(), Map.of("problem", r.getProblem()));
        }
    }

    /**
     * Máy không hỏng mà dừng khi chưa xong (UAT G4): khách chạy lại miễn phí hoặc bỏ lượt như khi máy hỏng. Đồ còn trong
     * máy nên khoảng giữ máy để nguyên tới hết giờ của khách ({@link #interruptedHoldOver}).
     */
    private void interrupted(OrderLeg leg, String why) {
        Order o = orders.lock(leg.getOrderId()).get();
        leg.setStatus(OrderLeg.Status.INTERRUPTED);
        leg.setInterruptionReason(why);
        leg.setFinishedAt(clock.instant());
        noticeInterrupted(o, leg);
        events.record(o.getId(), "LEG_INTERRUPTED", o.getStatus(), o.getStatus(),
                Map.of("legNo", leg.getLegNo(), "machine", machineCode(leg), "error", why));
    }

    /** Lượt rời RUNNING vì gián đoạn (máy dừng, máy lỗi, mất kết nối, nhân viên dừng do lỗi cửa hàng): báo khách. */
    void noticeInterrupted(Order o, OrderLeg leg) {
        runEnded(o, leg);
        notifications.cancelCycleReminders(o.getId());
        String code = machineCode(leg);
        notifications.order(o, Notification.Type.MACHINE_REASSIGNED, "Máy " + code + " dừng giữa chừng",
                "Lượt ở máy " + code + " của đơn " + o.getCode() + " chưa xong. Mở đơn trên web hoặc quét vé ở kiosk để chạy"
                        + " lại miễn phí hoặc bỏ lượt này.", null,
                "INTERRUPTED:" + leg.getLegNo() + ":" + leg.getStartedAt().getEpochSecond());
    }

    /** Hết giờ giữ máy mà khách chưa chọn chạy lại hay bỏ lượt: nhả máy, nhân viên xem lồng trước khách sau. */
    @Transactional
    public void interruptedHoldOver(UUID legId) {
        OrderLeg leg = lockOrNull(legId);
        if (leg == null || leg.getStatus() != OrderLeg.Status.INTERRUPTED || leg.getDrumCheckDueAt() != null
                || !support.reservation(leg).isActive()) return;
        booking.drumCheckNeeded(orders.lock(leg.getOrderId()).get(), leg);
        support.release(leg);
    }

    /** Máy hỏng giữa chừng (§12): nhân viên giúp lấy đồ; khách chọn chạy lại miễn phí hoặc bỏ lượt đó (không hoàn tiền). */
    private void deviceFault(OrderLeg leg, String error) {
        Order o = orders.lock(leg.getOrderId()).get();
        leg.setStatus(OrderLeg.Status.INTERRUPTED);
        leg.setInterruptionReason("Máy báo lỗi" + (error.isEmpty() ? "" : ": " + error));
        leg.setFinishedAt(clock.instant());
        noticeInterrupted(o, leg);
        // Máy đã dừng: nhả khoảng giữ máy ngay, không giữ tới hết giờ dự kiến. Chạy lại (khách / nhân viên) đặt khoảng
        // mới trên máy khác; máy này sửa xong (self-test đạt, đưa vào hoạt động lại) là nhận khách được ngay.
        support.release(leg);
        machineFault(leg.getMachineId(), error);
        events.record(o.getId(), "LEG_INTERRUPTED", o.getStatus(), o.getStatus(),
                Map.of("legNo", leg.getLegNo(), "machine", machineCode(leg), "error", error));
    }

    private void machineFault(UUID machineId, String error) {
        Machine m = machines.lock(machineId).get();
        if (m.getAdminStatus() == Machine.AdminStatus.ACTIVE) {
            m.setAdminStatus(Machine.AdminStatus.ERROR);
            m.requireRetest(clock.instant());
            String reason = "Máy tự báo lỗi" + (error.isEmpty() ? "" : ": " + error);
            m.setStatusReason(reason);
            m.setStatusChangedAt(clock.instant());
            audit.system("MACHINE_STATUS_CHANGED", "machine", m.getId().toString(), reason,
                    Map.of("status", "ACTIVE"), Map.of("status", "ERROR"));
            publisher.publishEvent(MachineAvailabilityChanged.boardFault(m.getId(), "Máy " + m.getCode() + " báo lỗi"));
            notifications.machineFault(m, error, "Lượt đang chạy bị gián đoạn, cần giúp khách lấy đồ."
                    + reassignment.faultHoldSummary(m.getId()));
        }
    }

    // ==================================================================================
    // Job
    // ==================================================================================

    /** Lý do gián đoạn khi bo mất kết nối mà quá giờ dự kiến xong vẫn không báo gì. */
    public static final String LINK_LOST = "Máy mất kết nối, chưa xác nhận được máy đã xong";
    /** Chờ thêm bấy nhiêu sau giờ dự kiến xong (bo gửi lại tin xong ngay khi có mạng; đồng hồ hai bên lệch chút ít). */
    static final Duration LINK_LOST_END_GRACE = DeviceCommandService.RECONNECT_GRACE;

    /**
     * Bo mất kết nối hẳn khi máy đang chạy (mất mạng, mất điện lâu, cháy bo). Bo không dừng máy khi mất mạng (firmware
     * wifi-6.4 / dryer-wifi-4.4): chu trình chạy tiếp và tin xong được gửi lại khi có mạng, nên lượt vẫn RUNNING tới giờ dự
     * kiến xong. Bo nối lại báo xong thì xong; báo đã tắt rồi bật lại thì {@link #onSnapshot} xử lý như mất điện. Chỉ khi
     * quá giờ dự kiến xong thêm {@link #LINK_LOST_END_GRACE} mà vẫn im lặng mới ghi gián đoạn: không ai xác nhận được máy
     * đã xong, nhân viên kiểm lồng, khách chạy lại miễn phí hoặc bỏ lượt (UAT G5, Hạ-3 H2).
     */
    @Transactional
    public void linkLost(UUID legId) {
        OrderLeg leg = lockOrNull(legId);
        if (leg == null || leg.getStatus() != OrderLeg.Status.RUNNING || leg.getStartedAt() == null
                || commands.link(leg.getMachineId()) != DeviceCommandService.Link.LOST) return;
        Instant end = leg.getExpectedEndAt() != null ? leg.getExpectedEndAt()
                : leg.getStartedAt().plus(Duration.ofMinutes(leg.getCycleMinutes() + leg.getExtraMinutes()));
        if (end.plus(LINK_LOST_END_GRACE).isAfter(clock.instant())) return;
        interrupted(leg, LINK_LOST);
    }

    /** Hết thời hạn bấm START (chặng đầu): khách quét lại QR được tới hết ân hạn (§8.3). */
    @Transactional
    public void expireActivation(UUID legId) {
        OrderLeg leg = lockOrNull(legId);
        if (leg == null || leg.getStatus() != OrderLeg.Status.ACTIVATED || leg.getActivationExpiresAt() == null
                // Khách bấm START ở giây cuối: chờ tin STARTED tới rồi mới đóng lượt.
                || leg.getActivationExpiresAt().plus(START_REPORT_GRACE).isAfter(clock.instant())) return;
        if (leg.awaitingRerun()) {
            booking.rerunMissed(orders.lock(leg.getOrderId()).get(), leg);
            return;
        }
        if (isComboDryer(leg)) {
            transferExpired(orders.lock(leg.getOrderId()).get(), leg, "Quá thời gian chuyển đồ sang máy sấy", false);
            return;
        }
        leg.setStatus(OrderLeg.Status.SCHEDULED);
        events.record(leg.getOrderId(), "ACTIVATION_EXPIRED", null, null, Map.of("legNo", leg.getLegNo()));
    }

    /**
     * Combo, quá thời gian chuyển đồ: máy sấy không vướng lượt sau thì giữ thêm 10' (*); hết thời gian giữ thêm thì hủy
     * chặng sấy (§9) và báo khách. {@code storeFault}: máy không mở được chứ không phải khách chậm, nên kèm yêu cầu Hoàn tiền.
     */
    private void transferExpired(Order o, OrderLeg dryer, String why, boolean storeFault) {
        OrderPolicy p = support.policy(o);
        Instant now = clock.instant();
        boolean extendedAlready = events.has(o.getId(), "TRANSFER_EXTENDED");
        if (!extendedAlready && p.getTransferExtensionMinutes() > 0) {
            MachineReservation r = support.reservation(dryer);
            Instant newEnd = r.getEndsAt().plus(Duration.ofMinutes(p.getTransferExtensionMinutes()));
            if (support.tryResize(dryer, r.getStartsAt(), newEnd)) {
                dryer.setStartDeadlineAt(now.plus(Duration.ofMinutes(p.getTransferExtensionMinutes())));
                dryer.setStatus(OrderLeg.Status.SCHEDULED);
                if (!DeviceCommandService.Link.down(commands.link(dryer.getMachineId()))) activateDryer(o, dryer, now);
                events.record(o.getId(), "TRANSFER_EXTENDED", o.getStatus(), o.getStatus(),
                        Map.of("minutes", p.getTransferExtensionMinutes()));
                holdWasherForTransfer(o);
                return;
            }
        }
        if (storeFault) booking.cancelDryerForStoreFault(o, dryer, why);
        else booking.cancelDryerForLateTransfer(o, dryer, OrderLeg.LATE_TRANSFER, why);
    }

    /**
     * Nhân viên vừa cất đồ khách bỏ quên ở máy giặt {@code washerId} của đơn giặt + sấy: đồ không còn ở máy để chuyển nên hủy
     * chặng sấy ngay, không giữ máy sấy chờ tới hết hạn (HT5-02).
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void washStoredBeforeTransfer(Order o, UUID washerId) {
        if (!o.isOpen() || o.getService() != Order.Service.WASH_DRY) return;
        OrderLeg dryer = null;
        boolean washed = false;
        for (OrderLeg l : support.legs(o.getId())) {
            if (isComboDryer(l)) {
                if (l.notStarted()) dryer = l;
            } else if (washerId.equals(l.getMachineId()) && l.getStatus() == OrderLeg.Status.DONE) {
                washed = true;
            }
        }
        if (dryer == null || !washed) return;
        booking.cancelDryerForLateTransfer(o, dryer, OrderLeg.WASH_STORED, "Nhân viên đã cất đồ của bạn ở máy giặt nên lượt sấy kết thúc");
    }

    /** Khách vừa bỏ lượt sấy (HT3-03): báo khách, và nhắc lấy đồ ở máy giặt như đơn chỉ giặt. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void dryerSkipped(Order o, OrderLeg washer, OrderLeg dryer, String dryerCode) {
        Instant now = clock.instant();
        String next = "";
        if (washer.getStatus() == OrderLeg.Status.RUNNING) {
            next = " Máy giặt " + machineCode(washer) + " xong thì bạn lấy đồ về.";
        } else if (washer.getStatus() == OrderLeg.Status.AWAITING_UNLOAD) {
            Instant deadline = support.unloadDeadline(o, washer, support.legs(o.getId()));
            next = " Lấy đồ ở máy giặt " + machineCode(washer) + " trước " + CheckInService.when(deadline, now) + ".";
            Instant remind = deadline.minus(Duration.ofMinutes(UNLOAD_REMIND_BEFORE_MINUTES));
            if (remind.isAfter(now)) {
                notifications.order(o, Notification.Type.UNLOAD_ENDING, "Sắp hết giờ lấy đồ",
                        "Còn " + UNLOAD_REMIND_BEFORE_MINUTES + " phút để lấy đồ ở máy " + machineCode(washer)
                                + ". Lấy xong, bấm \"Đã lấy hết đồ\" để nhường máy cho khách sau.", remind);
            }
        }
        notifications.order(o, Notification.Type.ORDER_CANCELLED, "Đơn " + o.getCode() + ": đã bỏ lượt sấy",
                "Máy sấy " + dryerCode + " đã nhả cho khách khác." + next
                        // Máy sấy đang lỗi: tin "Lượt sấy … đã kết thúc" đã nói về yêu cầu hoàn tiền (L4-07).
                        + (OrderLeg.DRYER_STORE_FAULT.equals(dryer.getInterruptionReason()) ? "" : " " + CancellationRules.MONEY_HELP + "."),
                null, "DRYER_SKIPPED");
    }

    /** Mời khách ra kiosk xác nhận lấy hết đồ để nhận mã giảm giá (chương trình đang bật). */
    private String checkoutRewardHint() {
        StoreSettings s = store.settings();
        return s.isCheckoutRewardEnabled() ? " Lấy hết đồ rồi quét QR đơn tại kiosk để nhận mã giảm "
                + com.laundry.common.Money.format(s.getCheckoutRewardVnd()) + " cho lần sau." : "";
    }

    /**
     * Khách bấm "Đã lấy hết đồ" (kiosk, app, trang theo dõi đơn): kết thúc phần lấy đồ sớm, máy dùng được ngay cho khách
     * sau (như tiệm tự phục vụ, không chờ nhân viên kiểm tra).
     */
    @Transactional
    public int unloadedByCustomer(UUID orderId) {
        support.lockSchedule();
        Optional<Order> found = orders.lock(orderId);
        if (!found.isPresent()) {
            throw BusinessException.notFound("đơn");
        }
        Order o = found.get();
        List<OrderLeg> unloading = new ArrayList<>();
        for (OrderLeg l : legs.findByOrderIdOrderByLegNo(o.getId())) {
            if (l.getStatus() == OrderLeg.Status.AWAITING_UNLOAD) {
                unloading.add(l);
            }
        }
        if (unloading.isEmpty()) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Không có máy nào đang chờ bạn lấy đồ");
        }
        notifications.cancelUnloadReminders(o.getId());
        for (OrderLeg leg : unloading) {
            events.record(o.getId(), "UNLOADED_BY_CUSTOMER", o.getStatus(), o.getStatus(),
                    Map.of("legNo", leg.getLegNo(), "machine", machineCode(leg)));
            completeUnload(leg.getId());
        }
        return unloading.size();
    }

    /**
     * Hết giờ lấy đồ mà khách chưa bấm "Đã lấy hết đồ": chặng vẫn xong, khách được nhắn phòng trường hợp còn ở ngoài.
     * Hệ thống không biết lồng đã trống chưa nên máy giữ tiếp phần dọn máy và nhân viên được nhắc ra xem lồng trước khi
     * khách sau bỏ đồ ({@link DrumCheckService}); đồ còn trong máy thì nhân viên lấy ra cất giữ ({@link FoundItemService}).
     */
    @Transactional
    public void unloadTimedOut(UUID legId) {
        OrderLeg leg = lockOrNull(legId);
        if (leg == null || leg.getStatus() != OrderLeg.Status.AWAITING_UNLOAD) return;
        Order o = orders.lock(leg.getOrderId()).get();
        if (!washerOfCombo(o, leg)) {
            notifications.order(o, Notification.Type.UNLOAD_OVERDUE, "Đã hết giờ lấy đồ",
                    "Đã hết giờ lấy đồ ở máy " + machineCode(leg) + ". Nếu bạn đã lấy đồ, bỏ qua tin này. Nếu chưa, máy"
                            + " có thể đã đến lượt khách sau: nhân viên sẽ lấy đồ ra cất giữ, vui lòng quay lại sớm.", null, "OVERDUE:" + leg.getLegNo());
            // (8) Nhân viên ra xem lồng: đồ còn trong máy thì cất vào Đồ bỏ quên trước khi khách sau bỏ đồ.
            notifications.notifyRole(Set.of(Role.STAFF), Notification.Type.LOCKER_OVERDUE_STORE,
                    "Máy " + machineCode(leg) + " quá giờ lấy đồ",
                    "Đơn " + o.getCode() + ": khách chưa xác nhận đã lấy đồ. Kiểm tra lồng, còn đồ thì cất vào Đồ bỏ quên.",
                    "/orders?order=" + o.getId(), NotificationService.INFO, "overdue:" + o.getId() + ":" + leg.getLegNo());
        }
        completeUnload(legId, false);
    }

    /**
     * Có người xác nhận lồng đã trống (khách check-out / bấm "Đã lấy hết đồ", nhân viên cất đồ bỏ quên): chặng xong và
     * nhả khoảng giữ máy ngay, kể cả phần dọn máy còn lại, để khách sau đặt / dùng máy liền. Mọi chặng xong thì đơn hoàn
     * tất.
     */
    @Transactional
    public void completeUnload(UUID legId) {
        completeUnload(legId, true);
    }

    /**
     * {@code confirmed} false (hết giờ lấy đồ, không ai xác nhận lồng trống): máy giữ tiếp phần dọn máy và nhân viên được
     * nhắc ra xem lồng trước khi khách sau bỏ đồ ({@link DrumCheckService}); nhân viên bấm "Lồng trống" thì máy nhả.
     */
    private void completeUnload(UUID legId, boolean confirmed) {
        OrderLeg leg = lockOrNull(legId);
        if (leg == null || leg.getStatus() != OrderLeg.Status.AWAITING_UNLOAD) return;
        Order o = orders.lock(leg.getOrderId()).get();
        Instant now = clock.instant();
        leg.setStatus(OrderLeg.Status.DONE);
        leg.setDoneAt(now);
        if (confirmed) {
            legs.flush();
            support.release(leg);
        } else {
            MachineReservation r = support.reservation(leg);
            leg.setDrumCheckDueAt(r.isActive() && r.getEndsAt().isAfter(now) ? r.getEndsAt() : now);
            legs.flush();
            events.record(o.getId(), "DRUM_CHECK_NEEDED", o.getStatus(), o.getStatus(),
                    Map.of("legNo", leg.getLegNo(), "machine", machineCode(leg)));
            realtime.machineChanged(leg.getMachineId(), "DRUM_CHECK_NEEDED");
        }
        booking.completeIfDone(o);
    }

    /**
     * Combo: máy sấy bận hoặc mất kết nối lúc máy giặt xong; tới giờ của khách và có mạng thì kích hoạt. Mở trễ vì mất mạng
     * thì khách được đủ thời gian chuyển đồ, miễn là không lấn khách đặt sau (UAT G3).
     */
    @Transactional
    public void activateDryerIfDue(UUID legId) {
        support.lockSchedule();
        OrderLeg dryer = lockOrNull(legId);
        if (dryer == null || dryer.getStatus() != OrderLeg.Status.SCHEDULED || dryer.getStartDeadlineAt() == null) return;
        Instant now = clock.instant();
        MachineReservation r = support.reservation(dryer);
        if (r.getStartsAt().isAfter(now) && !pullDryerForward(dryer, now)) return;
        r = support.reservation(dryer);
        Order o = orders.lock(dryer.getOrderId()).get();
        if (!o.isOpen()) return;
        Machine m = machines.findById(dryer.getMachineId()).get();
        if (m.inService() && m.drumBlocked()) {
            if (dryer.getStartDeadlineAt().isAfter(now)) {
                reassignment.moveOrHoldForDrum(o, dryer, false);
                return;
            }
            String why = "Lồng máy sấy " + m.getCode() + " còn đồ của khách trước, hết giờ chờ";
            booking.cancelDryerForStoreFault(o, dryer, why);
            return;
        }
        if (dryer.getActivationCount() > 0) {
            reopenDryer(o, dryer, now);
            return;
        }
        OrderPolicy p = support.policy(o);
        Instant full = now.plus(Duration.ofMinutes(p.getTransferMinutes()));
        Instant shortest = now.plus(Duration.ofMinutes(Math.min(p.getStartWindowMinutes(), p.getTransferMinutes())));
        Instant deadline = dryer.getStartDeadlineAt();
        if (DeviceCommandService.Link.down(commands.link(dryer.getMachineId()))) {
            Instant needed = Timeline.endAfterStart(deadline.isAfter(shortest) ? deadline : shortest, dryer.getCycleMinutes(), 0, p);
            boolean fits = !needed.isAfter(r.getEndsAt()) || support.snapshot(List.of(dryer.getMachineId()), r.getEndsAt(), needed)
                    .free(dryer.getMachineId(), r.getEndsAt(), needed, o.getId());
            if (fits && now.isBefore(r.getEndsAt())) {
                // Giữ lượt chờ máy nối lại: báo khách một lần để khỏi đứng chờ máy sấy không mở (UAT H2 combo ca 4).
                reassignment.announceOfflineHold(o, dryer);
                return;
            }
            reassignment.reassign(o, dryer, "Máy sấy " + machineCode(dryer) + " mất kết nối");
            return;
        }
        if (deadline.isBefore(full.minusSeconds(60))) {
            if (support.tryResize(dryer, r.getStartsAt(), Timeline.endAfterStart(full, dryer.getCycleMinutes(), 0, p))) {
                dryer.setStartDeadlineAt(full);
            } else if (deadline.isBefore(shortest)) {
                if (!support.tryResize(dryer, r.getStartsAt(), Timeline.endAfterStart(shortest, dryer.getCycleMinutes(), 0, p))) {
                    reassignment.reassign(o, dryer, "Máy sấy " + machineCode(dryer) + " không còn đủ giờ trống");
                    return;
                }
                dryer.setStartDeadlineAt(shortest);
            }
        }
        activateDryer(o, dryer, now);
    }

    /**
     * Máy sấy đang chờ khách trước (UAT KIO-24) mà máy đã trống sớm hơn dự kiến (khách trước lấy đồ sớm): kéo khoảng giữ
     * lên bây giờ, khách có đủ giờ chuyển đồ, không lấn khách sau. false = máy chưa trống, chờ tới giờ.
     */
    private boolean pullDryerForward(OrderLeg dryer, Instant now) {
        // Mất kết nối / lồng còn đồ: các nhánh riêng của activateDryerIfDue lo, không dời giờ.
        Optional<Machine> m = machines.findById(dryer.getMachineId());
        if (!m.isPresent() || !m.get().usableNow() || DeviceCommandService.Link.down(commands.link(dryer.getMachineId()))) return false;
        Optional<Order> found = orders.findById(dryer.getOrderId());
        if (!found.isPresent()) return false;
        OrderPolicy p = support.policy(found.get());
        if (!support.tryResize(dryer, now, now.plus(dryerLength(dryer, p)))) return false;
        Instant transfer = now.plus(Duration.ofMinutes(p.getTransferMinutes()));
        if (dryer.getStartDeadlineAt().isAfter(transfer)) dryer.setStartDeadlineAt(transfer);
        dryer.setPlannedStartAt(now);
        return true;
    }

    /**
     * Máy sấy đã mở rồi nhưng máy từ chối, hoặc lượt đã chuyển sang máy khác (UAT G16): khách còn giờ thì mở lại, hết giờ mới
     * đóng. Máy từ chối lần đầu thì đổi sang máy sấy khác đang trống.
     */
    private void reopenDryer(Order o, OrderLeg dryer, Instant now) {
        if (!dryer.getStartDeadlineAt().isAfter(now)) {
            if (dryer.awaitingRerun()) booking.rerunMissed(o, dryer);
            else transferExpired(o, dryer, "Máy sấy không mở được trong giờ chuyển đồ", true);
            return;
        }
        // Mất kết nối hẳn thì OrderJobs.OfflineReassigner chuyển máy; vừa rớt thì chờ nối lại.
        if (DeviceCommandService.Link.down(commands.link(dryer.getMachineId()))) return;
        Instant refusedAt = dryer.getActivationExpiresAt();
        if (refusedAt != null) {
            if (refusedAt.isAfter(now.minusSeconds(30))) return;
            if (dryer.getActivationCount() == 1) {
                reassignment.moveIfFree(o, dryer, "Máy sấy " + machineCode(dryer) + " không mở được");
            }
        }
        activateDryer(o, dryer, now);
    }

    // ==================================================================================

    /** Chặng mà lệnh AUTHORIZE_START này đã mở trên đúng bo / đúng máy; null nếu không khớp. */
    private OrderLeg legOf(DeviceEvents.Auth e, UUID authorizationId) {
        DeviceCommand command = commands.find(authorizationId);
        if (command == null) {
            return null;
        }
        boolean sameDevice = command.getDeviceId().equals(e.getDeviceId());
        boolean authorize = "AUTHORIZE_START".equals(command.getCommandType());
        if (!sameDevice || !authorize) {
            return null;
        }
        UUID legId = command.getOrderLegId();
        if (legId == null) {
            return null;
        }
        Optional<OrderLeg> found = legs.findById(legId);
        if (!found.isPresent()) {
            return null;
        }
        OrderLeg leg = found.get();
        if (!leg.getMachineId().equals(e.getMachineId())) {
            return null;
        }
        return leg;
    }

    /** Chặng của lệnh (như {@link #legOf}) đã khóa; null nếu không khớp. */
    private OrderLeg lockedLegOf(DeviceEvents.Auth e, UUID authorizationId) {
        OrderLeg leg = legOf(e, authorizationId);
        if (leg == null) {
            return null;
        }
        return lockOrNull(leg.getId());
    }

    private OrderLeg lockOrNull(UUID legId) {
        Optional<OrderLeg> locked = legs.lock(legId);
        return locked.isPresent() ? locked.get() : null;
    }

    private boolean isLatestAuthorization(OrderLeg leg, UUID authorizationId) {
        DeviceCommand c = commands.find(authorizationId);
        if (c == null) {
            return false;
        }
        return c.getCreatedAt() == null || leg.getActivatedAt() == null
                || !c.getCreatedAt().isBefore(leg.getActivatedAt().minusSeconds(2));
    }

    /**
     * Máy giặt của đơn giặt + sấy: xong thì khách chuyển đồ sang máy sấy, không phải "lấy đồ về". Chặng sấy đã hủy thì không
     * còn máy sấy để chuyển: máy giặt là lần lấy đồ cuối, như đơn chỉ giặt.
     */
    private boolean washerOfCombo(Order o, OrderLeg leg) {
        if (o.getService() != Order.Service.WASH_DRY || leg.getLegNo() != 1) return false;
        for (OrderLeg l : support.legs(o.getId())) {
            if (isComboDryer(l) && l.getStatus() == OrderLeg.Status.CANCELLED) return false;
        }
        return true;
    }

    private boolean isComboDryer(OrderLeg leg) {
        return leg.getLegNo() == 2 && leg.getMachineType() == Machine.Type.DRYER;
    }

    private String machineCode(OrderLeg leg) {
        Optional<Machine> found = machines.findById(leg.getMachineId());
        if (!found.isPresent() || found.get().getCode() == null) {
            return "?";
        }
        return found.get().getCode();
    }

    private static UUID uuid(String s) {
        try {
            return s == null ? null : UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
