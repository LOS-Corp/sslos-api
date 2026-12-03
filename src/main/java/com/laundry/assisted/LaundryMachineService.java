package com.laundry.assisted;

import com.laundry.common.Reasons;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceCommand;
import com.laundry.device.DeviceCommandService;
import com.laundry.device.DeviceEvents;
import com.laundry.device.link.DeviceNotConnectedException;
import com.laundry.device.link.MqttProperties;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.machine.MachineReservation;
import com.laundry.machine.MachineReservationRepository;
import com.laundry.order.BookingSupport;
import com.laundry.order.Order;
import com.laundry.order.OrderEventLog;
import com.laundry.order.OrderRepository;
import com.laundry.realtime.RealtimePublisher;
import com.laundry.security.Actor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.laundry.device.Device;
import com.laundry.device.DeviceRepository;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Giặt hộ chạy trên máy thật. Ở bước Giặt / Sấy nhân viên chọn một máy giặt / máy sấy: hệ thống giữ máy (khách tự phục
 * vụ không đặt trùng), gửi AUTHORIZE_START với chương trình của máy; nhân viên bỏ đồ vào rồi bấm START trên máy (bo không
 * cho chạy từ xa). Bo hỏi START_REQUEST thì duyệt, báo STARTED thì lượt chạy RUNNING, máy xong / lỗi thì cập nhật và
 * nhả máy. {@link com.laundry.order.MachineRunService} bỏ qua các authorization này (không gắn chặng đơn tự phục vụ).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class LaundryMachineService {

    /** Thời gian nhân viên có để bỏ đồ vào và bấm START sau khi chọn máy. */
    static final int AUTHORIZE_MINUTES = 10;
    /** Sau giờ xong: giữ máy thêm để nhân viên lấy đồ ra trước khi khách khác dùng. */
    static final int UNLOAD_MINUTES = 10;
    /** Máy giặt GA25: chương trình mặc định (như ActivationService). */
    static final int SPIN_SECONDS = 120, DRUM_RUN_SECONDS = 8, DRUM_PAUSE_SECONDS = 10;
    static final Set<LaundryMachineRun.Status> OPEN = EnumSet.of(LaundryMachineRun.Status.AUTHORIZED,
            LaundryMachineRun.Status.RUNNING);
    private static final Set<String> IDLE_PHASES = Set.of("IDLE", "AVAILABLE");

    private final LaundryMachineRunRepository runs;
    private final LaundryJobRepository jobs;
    private final LaundryService laundry;
    private final OrderRepository orders;
    private final MachineRepository machines;
    private final MachineReservationRepository reservations;
    private final BookingSupport support;
    private final DeviceCommandService commands;
    private final OrderEventLog events;
    private final RealtimePublisher realtime;
    private final MqttProperties mqtt;
    private final DeviceRepository devices;
    private final ObjectMapper mapper;
    private final Clock clock;

    /** Một máy để nhân viên chọn: {@code available = false} kèm lý do (đang lỗi, mất kết nối, có khách đặt...).
     *  {@code cycleMinutes}: thời gian chạy của máy (theo giá / profile của máy). */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class MachineOption {
        private final UUID id;
        private final String code;
        private final String name;
        private final Machine.Type type;
        private final BigDecimal capacityKg;
        private final int cycleMinutes;
        private final boolean available;
        private final String unavailableReason;

        public MachineOption(UUID id, String code, String name, Machine.Type type, BigDecimal capacityKg, int cycleMinutes, boolean available, String unavailableReason) {
            this.id = id;
            this.code = code;
            this.name = name;
            this.type = type;
            this.capacityKg = capacityKg;
            this.cycleMinutes = cycleMinutes;
            this.available = available;
            this.unavailableReason = unavailableReason;
        }
    }

    /** Máy dùng được cho bước {@code step} (giặt: máy giặt, sấy: máy sấy) của đơn. */
    @Transactional(readOnly = true)
    public List<MachineOption> options(UUID orderId, LaundryJob.Step step) {
        Machine.Type type = machineType(step);
        List<Machine> list = machines.findByMachineTypeOrderByDisplayOrderAscCodeAsc(type).stream()
                .filter(m -> m.getAdminStatus() != Machine.AdminStatus.RETIRED).toList();
        Instant now = clock.instant();
        var snapshot = support.snapshot(list.stream().map(Machine::getId).toList(), now,
                now.plus(Duration.ofHours(24)));
        Map<UUID, UUID> runningLaundry = runs.findByMachineIdInAndStatusIn(list.stream().map(Machine::getId).toList(), OPEN)
                .stream().collect(java.util.stream.Collectors.toMap(LaundryMachineRun::getMachineId,
                        LaundryMachineRun::getOrderId, (a, b) -> a));
        Set<UUID> own = ownUnloadReservations(orderId);
        return list.stream().map(m -> {
            int cycle = cycleMinutes(m);
            Instant end = windowEnd(now, cycle);
            String why = null;
            if (!m.inService()) why = "Máy đang lỗi / bảo trì";
            else if (!commands.isOnline(m.getId())) why = "Máy mất kết nối";
            else if (runningLaundry.containsKey(m.getId())) {
                why = orderId.equals(runningLaundry.get(m.getId())) ? "Đang chạy mẻ khác của đơn này" : "Đang chạy đơn giặt hộ khác";
            }
            else if (!snapshot.free(m.getId(), now, end, null) && reservations.overlapping(m.getId(), now, end).stream()
                    .anyMatch(x -> !own.contains(x.getId()))) {
                why = "Có khách dùng / đặt trong " + (AUTHORIZE_MINUTES + cycle + UNLOAD_MINUTES) + " phút tới";
            }
            return new MachineOption(m.getId(), m.getCode(), m.getDisplayName(), m.getMachineType(), m.getCapacityKg(),
                    cycle, why == null, why);
        }).toList();
    }

    /** Chọn máy cho bước giặt / sấy: giữ máy, gửi quyền chạy; nhân viên bấm START trên máy trong 10 phút. */
    @Transactional
    public LaundryMachineRun start(UUID orderId, LaundryJob.Step step, UUID machineId) {
        Machine.Type type = machineType(step);
        support.lockSchedule();
        Order o = lockOpen(orderId);
        LaundryJob j = jobs.locked(orderId);
        if (j.getStage() != LaundryJob.Stage.QUOTED && j.getStage() != LaundryJob.Stage.PROCESSING) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Báo giá trước khi chạy máy");
        }
        if (j.getProcessingStep() != null && step.ordinal() < j.getProcessingStep().ordinal()) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn đã qua bước này");
        }
        Instant now = clock.instant();
        // Một đơn được chạy nhiều máy (đồ nhiều hơn sức chứa một máy), nhưng không chạy bước sau khi bước trước còn máy chạy.
        runs.findByOrderIdAndStatusIn(orderId, OPEN).stream().filter(r -> r.getStep() != step).findFirst().ifPresent(open -> {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Máy " + code(open.getMachineId())
                    + " của bước trước vẫn đang mở: chờ xong hoặc hủy lượt đó trước");
        });
        Machine m = machines.lock(machineId).orElseThrow(() -> BusinessException.notFound("máy"));
        if (m.getMachineType() != type) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, step == LaundryJob.Step.WASHING
                    ? "Bước giặt cần chọn máy giặt" : "Bước sấy cần chọn máy sấy");
        }
        if (!m.inService()) throw new BusinessException(ErrorCode.MACHINE_UNAVAILABLE, "Máy " + m.getCode() + " đang lỗi / bảo trì");
        if (!commands.isOnline(m.getId())) {
            throw new BusinessException(ErrorCode.MACHINE_UNAVAILABLE, "Máy " + m.getCode() + " đang mất kết nối");
        }
        if (!runs.findByMachineIdAndStatusIn(m.getId(), OPEN).isEmpty()) {
            throw new BusinessException(ErrorCode.MACHINE_UNAVAILABLE, "Máy " + m.getCode() + " đang chạy giặt hộ");
        }
        int cycle = cycleMinutes(m);
        Instant end = windowEnd(now, cycle);
        // Mẻ trước của chính đơn này trên máy đã xong (đang giữ thêm để lấy đồ ra): nhả để chạy mẻ tiếp ngay.
        for (UUID rid : ownUnloadReservations(orderId)) {
            reservations.findById(rid).filter(x -> x.getMachineId().equals(m.getId())).ifPresent(x -> {
                x.setActive(false);
                reservations.saveAndFlush(x);
            });
        }
        support.releaseExpiredHolds(m.getId(), now, end);
        if (!reservations.overlapping(m.getId(), now, end).isEmpty()) {
            throw new BusinessException(ErrorCode.MACHINE_UNAVAILABLE, "Máy " + m.getCode()
                    + " đã có khách dùng / đặt trong " + Duration.between(now, end).toMinutes() + " phút tới, chọn máy khác");
        }
        MachineReservation r = new MachineReservation();
        r.setMachineId(m.getId());
        r.setKind(MachineReservation.Kind.LAUNDRY_JOB);
        r.setStartsAt(now);
        r.setEndsAt(end);
        r.setNote("Giặt hộ " + o.getCode());
        r.setCreatedBy(Actor.userId());
        reservations.saveAndFlush(r);

        UUID authorizationId = UUID.randomUUID();
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("authorizationId", authorizationId.toString());
        fields.put("bookingId", o.getId().toString());
        fields.put("expiresInSeconds", AUTHORIZE_MINUTES * 60);
        int cycleSeconds = cycle * 60;
        if (type == Machine.Type.DRYER) {
            fields.put("cycleSeconds", cycleSeconds);
        } else {
            int spin = Math.min(SPIN_SECONDS, Math.max(0, cycleSeconds - 60));
            fields.put("program", Map.of("code", "WASH_STD", "washSeconds", Math.max(60, cycleSeconds - spin),
                    "spinSeconds", spin, "drumRunSeconds", DRUM_RUN_SECONDS, "drumPauseSeconds", DRUM_PAUSE_SECONDS,
                    "timeDivisor", mqtt.effectiveTimeDivisor()));
        }
        try {
            commands.send(commands.machineTarget(m.getId()), new DeviceCommandService.Spec(authorizationId,
                    "AUTHORIZE_START", fields, DeviceCommand.Source.STAFF, "Giặt hộ " + o.getCode(), null, null, null));
        } catch (DeviceNotConnectedException e) {
            throw new BusinessException(ErrorCode.MACHINE_UNAVAILABLE, "Máy " + m.getCode() + " đang mất kết nối");
        }

        LaundryMachineRun run = new LaundryMachineRun();
        run.setOrderId(orderId);
        run.setStep(step);
        run.setMachineId(m.getId());
        run.setReservationId(r.getId());
        run.setAuthorizationId(authorizationId);
        run.setCycleMinutes(cycle);
        run.setAuthorizedUntil(now.plus(Duration.ofMinutes(AUTHORIZE_MINUTES)));
        run.setCreatedBy(Actor.userId());
        runs.saveAndFlush(run);
        if (j.getProcessingStep() != step || j.getStage() != LaundryJob.Stage.PROCESSING) laundry.progress(orderId, step);
        events.record(orderId, "LAUNDRY_MACHINE_AUTHORIZED", o.getStatus(), o.getStatus(), Map.of("step", step.name(),
                "machine", m.getCode(), "cycleMinutes", cycle));
        realtime.machineChanged(m.getId(), "LAUNDRY_JOB");
        return run;
    }

    /** Nhân viên hủy lượt đang mở (chọn nhầm máy, máy không nhận...): thu hồi quyền chạy / dừng máy, nhả máy. */
    @Transactional
    public void cancel(UUID orderId, UUID runId, String rawReason) {
        String reason = Reasons.require(rawReason);
        lockOpen(orderId);
        LaundryMachineRun run = openRun(orderId, runId);
        try {
            DeviceCommandService.Target target = commands.machineTarget(run.getMachineId());
            if (run.getStatus() == LaundryMachineRun.Status.AUTHORIZED) {
                commands.trySend(target, DeviceCommandService.Spec.system("REVOKE_START",
                        Map.of("authorizationId", run.getAuthorizationId().toString(), "reason", reason)));
            } else {
                commands.trySend(target, new DeviceCommandService.Spec("STOP", Map.of(), DeviceCommand.Source.STAFF,
                        reason, null, null, null));
            }
        } catch (RuntimeException e) {
            log.debug("laundry run {} cancel command skipped: {}", run.getId(), e.getMessage());
        }
        close(run, LaundryMachineRun.Status.CANCELLED, reason, false);
        events.record(orderId, "LAUNDRY_MACHINE_CANCELLED", null, null, Map.of("machine", code(run.getMachineId()),
                "reason", reason));
    }

    /** Nhân viên bấm Hoàn thành mẻ đang chạy: tắt máy (gửi STOP nếu máy còn kết nối) và ghi nhận mẻ đã xong. */
    @Transactional
    public void confirmDone(UUID orderId, UUID runId) {
        lockOpen(orderId);
        LaundryMachineRun run = openRun(orderId, runId);
        if (run.getStatus() != LaundryMachineRun.Status.RUNNING) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Máy chưa chạy: bấm START trên máy hoặc hủy lượt");
        }
        // Nhân viên kết thúc mẻ: máy còn kết nối và đang chạy thì gửi STOP để tắt máy; máy mất kết nối thì chỉ ghi nhận.
        boolean stopped = false;
        if (commands.isOnline(run.getMachineId())) {
            JsonNode s = devices.findByMachineId(run.getMachineId()).map(Device::getLastStatus)
                    .map(json -> { try { return mapper.readTree(json); } catch (RuntimeException e) { return null; } })
                    .orElse(null);
            if (s == null || s.path("running").asBoolean(true)) {
                try {
                    stopped = commands.trySend(commands.machineTarget(run.getMachineId()), new DeviceCommandService.Spec(
                            "STOP", Map.of(), DeviceCommand.Source.STAFF, "Hoàn thành mẻ giặt hộ", null, null, null));
                } catch (RuntimeException e) {
                    log.debug("laundry run {} stop skipped: {}", run.getId(), e.getMessage());
                }
            }
        }
        close(run, LaundryMachineRun.Status.DONE, null, true);
        events.record(orderId, "LAUNDRY_MACHINE_DONE", null, null, Map.of("machine", code(run.getMachineId()),
                "confirmedByStaff", true, "machineStopped", stopped));
    }

    /** Job: quá thời gian bấm START. */
    @Transactional
    public void expireAuthorization(UUID runId) {
        LaundryMachineRun run = runs.lock(runId).orElse(null);
        if (run == null || run.getStatus() != LaundryMachineRun.Status.AUTHORIZED
                || run.getAuthorizedUntil().isAfter(clock.instant())) return;
        try {
            commands.trySend(commands.machineTarget(run.getMachineId()), DeviceCommandService.Spec.system("REVOKE_START",
                    Map.of("authorizationId", run.getAuthorizationId().toString(), "reason", "EXPIRED")));
        } catch (RuntimeException e) {
            log.debug("revoke skipped: {}", e.getMessage());
        }
        close(run, LaundryMachineRun.Status.FAILED, "Quá " + AUTHORIZE_MINUTES + " phút chưa bấm START trên máy", false);
        events.record(run.getOrderId(), "LAUNDRY_MACHINE_FAILED", null, null, Map.of("machine", code(run.getMachineId()),
                "reason", run.getFailureReason()));
    }

    // ==================================================================================
    // Bo báo về
    // ==================================================================================

    @EventListener
    @Transactional
    public void onAuth(DeviceEvents.Auth e) {
        if (e.getMachineId() == null) return;
        JsonNode b = e.getBody();
        UUID authorizationId = uuid(b.path("authorizationId").asString(null));
        if (authorizationId == null) return;
        LaundryMachineRun found = runs.findByAuthorizationId(authorizationId)
                .filter(r -> r.getMachineId().equals(e.getMachineId())).orElse(null);
        if (found == null) return;
        LaundryMachineRun run = runs.lock(found.getId()).orElseThrow();
        switch (e.getType()) {
            case "START_REQUEST" -> startRequest(e, run, b);
            case "STARTED" -> started(e, run);
            case "AUTH_ACK" -> {
                if (!b.path("success").asBoolean(false)) {
                    deviceFailed(e, run, "Máy từ chối nhận lệnh: " + b.path("reason").asString(""));
                }
            }
            case "START_REJECTED", "START_FAILED", "AUTH_EXPIRED" ->
                    deviceFailed(e, run, "Máy không chạy (" + e.getType() + " " + b.path("reason").asString("") + ")");
            case "LOAD_WEIGHED" -> commands.trySend(new DeviceCommandService.Target(e.getDeviceId(),
                            b.path("machineId").asString("")), DeviceCommandService.Spec.system("LOAD_VERDICT",
                    Map.of("authorizationId", authorizationId.toString(), "accepted", true, "reason", "",
                            "expiresInSeconds", Math.max(10, Duration.between(clock.instant(), run.getAuthorizedUntil())
                                    .toSeconds()))));
            default -> log.debug("[LAUNDRY RUN] {} auth {} ignored", e.getDeviceId(), e.getType());
        }
    }

    /** Nhân viên bấm START: duyệt nếu lượt còn hiệu lực và đơn còn mở. Bo chờ tối đa 5 s. */
    private void startRequest(DeviceEvents.Auth e, LaundryMachineRun run, JsonNode b) {
        Instant now = clock.instant();
        String denied = null;
        if (run.getStatus() != LaundryMachineRun.Status.AUTHORIZED) denied = "NOT_ACTIVATED";
        else if (now.isAfter(run.getAuthorizedUntil().plusSeconds(5))) denied = "EXPIRED";
        else if (orders.findById(run.getOrderId()).map(o -> !o.isOpen()).orElse(true)) denied = "ORDER_CLOSED";
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("authorizationId", run.getAuthorizationId().toString());
        fields.put("startRequestId", b.path("startRequestId").asString(""));
        if (denied == null) fields.put("runId", run.getId().toString());
        fields.put("result", denied == null ? "APPROVED" : "DENIED");
        fields.put("reason", denied == null ? "" : denied);
        fields.put("bootId", b.path("bootId").asString(""));
        fields.put("validForMs", 5000);
        commands.trySend(new DeviceCommandService.Target(e.getDeviceId(), b.path("machineId").asString("")),
                DeviceCommandService.Spec.system("START_APPROVAL", fields));
        events.device(run.getOrderId(), denied == null ? "START_APPROVED" : "START_DENIED", e.getDeviceId(),
                denied == null ? Map.of("machine", code(run.getMachineId())) : Map.of("reason", denied));
    }

    private void started(DeviceEvents.Auth e, LaundryMachineRun run) {
        if (run.getStatus() != LaundryMachineRun.Status.AUTHORIZED) return;
        Instant now = clock.instant();
        run.setStatus(LaundryMachineRun.Status.RUNNING);
        run.setStartedAt(now);
        run.setExpectedEndAt(now.plus(Duration.ofMinutes(run.getCycleMinutes())));
        // Bấm START sớm: trả phần thời gian chờ cho khách tự phục vụ.
        java.util.Optional.ofNullable(reservation(run)).ifPresent(r -> {
            Instant end = run.getExpectedEndAt().plus(Duration.ofMinutes(UNLOAD_MINUTES));
            if (end.isBefore(r.getEndsAt())) {
                r.setStartsAt(now.isBefore(r.getStartsAt()) ? now : r.getStartsAt());
                r.setEndsAt(end);
                reservations.saveAndFlush(r);
            }
        });
        events.device(run.getOrderId(), "LAUNDRY_MACHINE_STARTED", e.getDeviceId(), Map.of("step", run.getStep().name(),
                "machine", code(run.getMachineId()), "expectedEnd", run.getExpectedEndAt().toString()));
        realtime.machineChanged(run.getMachineId(), "LAUNDRY_RUNNING");
    }

    private void deviceFailed(DeviceEvents.Auth e, LaundryMachineRun run, String why) {
        if (run.getStatus() != LaundryMachineRun.Status.AUTHORIZED) return;
        close(run, LaundryMachineRun.Status.FAILED, why.strip(), false);
        events.device(run.getOrderId(), "LAUNDRY_MACHINE_FAILED", e.getDeviceId(), Map.of("machine",
                code(run.getMachineId()), "reason", run.getFailureReason()));
    }

    @EventListener
    @Transactional
    public void onSnapshot(DeviceEvents.Snapshot e) {
        if (e.getMachineId() == null) return;
        JsonNode b = e.getBody();
        String status = b.path("status").asString("").toUpperCase();
        String phase = b.path("phase").asString("").toUpperCase();
        boolean running = b.path("running").asBoolean(false);
        String runId = b.path("runId").asString("");
        Instant now = clock.instant();
        for (LaundryMachineRun r : runs.findByMachineIdAndStatusIn(e.getMachineId(), EnumSet.of(LaundryMachineRun.Status.RUNNING))) {
            if (!runId.isEmpty() && !runId.equals(r.getId().toString())) continue;
            LaundryMachineRun run = runs.lock(r.getId()).orElseThrow();
            if ("COMPLETED".equals(phase) || "COMPLETED".equals(status)) {
                finished(e.getDeviceId(), run, null);
            } else if ("ERROR".equals(status)) {
                finished(e.getDeviceId(), run, "Máy báo lỗi: " + b.path("error").asString(""));
            } else if (!running && (IDLE_PHASES.contains(phase) || IDLE_PHASES.contains(status))
                    && run.getStartedAt() != null && run.getStartedAt().isBefore(now.minusSeconds(30))) {
                // Về rảnh mà không thấy COMPLETED: gần giờ xong thì coi như xong, còn sớm là bị dừng giữa chừng.
                boolean nearEnd = run.getExpectedEndAt() == null || !run.getExpectedEndAt().isAfter(now.plusSeconds(60));
                finished(e.getDeviceId(), run, nearEnd ? null : "Máy dừng trước khi xong");
            } else if (running && b.has("remainingSeconds")) {
                run.setExpectedEndAt(now.plusSeconds(b.path("remainingSeconds").asLong(0)));
            }
        }
    }

    @EventListener
    @Transactional
    public void onEvent(DeviceEvents.Event e) {
        if (e.getMachineId() == null) return;
        String runId = e.getBody().path("runId").asString("");
        boolean completed = "STATE_CHANGED".equals(e.getType())
                && ("COMPLETED".equalsIgnoreCase(e.getBody().path("phase").asString(""))
                || "COMPLETED".equalsIgnoreCase(e.getBody().path("status").asString("")));
        boolean stopped = "CYCLE_STOPPED".equals(e.getType());
        if (!completed && !stopped) return;
        for (LaundryMachineRun r : runs.findByMachineIdAndStatusIn(e.getMachineId(), EnumSet.of(LaundryMachineRun.Status.RUNNING))) {
            if (!runId.isEmpty() && !runId.equals(r.getId().toString())) continue;
            finished(e.getDeviceId(), runs.lock(r.getId()).orElseThrow(), completed ? null
                    : "Máy bị dừng (" + e.getBody().path("reason").asString("") + ")");
        }
    }

    /** {@code problem} null = chạy xong bình thường. */
    private void finished(String deviceId, LaundryMachineRun run, String problem) {
        if (run.getStatus() != LaundryMachineRun.Status.RUNNING) return;
        close(run, problem == null ? LaundryMachineRun.Status.DONE : LaundryMachineRun.Status.FAILED, problem, problem == null);
        events.device(run.getOrderId(), problem == null ? "LAUNDRY_MACHINE_DONE" : "LAUNDRY_MACHINE_FAILED", deviceId,
                problem == null ? Map.of("step", run.getStep().name(), "machine", code(run.getMachineId()))
                        : Map.of("machine", code(run.getMachineId()), "reason", problem));
    }

    // ==================================================================================

    /** Kết thúc lượt; {@code keepForUnload}: giữ máy thêm vài phút để lấy đồ ra, còn lại nhả máy ngay. */
    private void close(LaundryMachineRun run, LaundryMachineRun.Status status, String reason, boolean keepForUnload) {
        Instant now = clock.instant();
        run.setStatus(status);
        run.setFinishedAt(now);
        run.setFailureReason(reason);
        java.util.Optional.ofNullable(reservation(run)).ifPresent(r -> {
            Instant end = now.plus(Duration.ofMinutes(UNLOAD_MINUTES));
            if (keepForUnload && end.isAfter(r.getStartsAt())) {
                if (end.isBefore(r.getEndsAt())) r.setEndsAt(end);
            } else {
                r.setActive(false);
            }
            reservations.saveAndFlush(r);
        });
        realtime.machineChanged(run.getMachineId(), "LAUNDRY_" + status.name());
    }

    private MachineReservation reservation(LaundryMachineRun run) {
        if (run.getReservationId() == null) {
            return null;
        }
        java.util.Optional<MachineReservation> found = reservations.findById(run.getReservationId());
        if (!found.isPresent()) {
            return null;
        }
        MachineReservation reservation = found.get();
        if (!reservation.isActive()) {
            return null;
        }
        return reservation;
    }

    /** Khoảng giữ máy để lấy đồ ra của các mẻ đã xong của đơn (đơn được chạy mẻ tiếp trên máy đó ngay). */
    private Set<UUID> ownUnloadReservations(UUID orderId) {
        return runs.findByOrderIdAndStatusIn(orderId, EnumSet.of(LaundryMachineRun.Status.DONE)).stream()
                .map(LaundryMachineRun::getReservationId).filter(java.util.Objects::nonNull)
                .collect(java.util.stream.Collectors.toSet());
    }

    /** Lượt {@code runId} của đơn, còn đang mở. */
    private LaundryMachineRun openRun(UUID orderId, UUID runId) {
        return runs.lock(runId).filter(r -> r.getOrderId().equals(orderId))
                .filter(r -> r.getStatus().open())
                .orElseThrow(() -> new BusinessException(ErrorCode.ORDER_STATE, "Lượt chạy máy này đã kết thúc"));
    }

    private Order lockOpen(UUID orderId) {
        Order o = orders.lock(orderId).filter(x -> x.getService() == Order.Service.LAUNDRY)
                .orElseThrow(() -> BusinessException.notFound("đơn giặt hộ"));
        if (!o.isOpen()) throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn đã kết thúc");
        return o;
    }

    private static Machine.Type machineType(LaundryJob.Step step) {
        return switch (step) {
            case WASHING -> Machine.Type.WASHER;
            case DRYING -> Machine.Type.DRYER;
            default -> throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Chỉ chạy máy ở bước giặt hoặc sấy");
        };
    }

    private static int cycleMinutes(Machine m) {
        if (m.getCycleMinutes() > 0) return m.getCycleMinutes();
        return m.getMachineType() == Machine.Type.DRYER ? 40 : 45;
    }

    private static Instant windowEnd(Instant now, int cycleMinutes) {
        return now.plus(Duration.ofMinutes(AUTHORIZE_MINUTES + cycleMinutes + UNLOAD_MINUTES));
    }

    private String code(UUID machineId) {
        return machines.findById(machineId).map(Machine::getCode).orElse("?");
    }

    private static UUID uuid(String s) {
        try {
            return s == null || s.isBlank() ? null : UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
