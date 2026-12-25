package com.laundry.assisted;

import com.laundry.common.Reasons;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceCommand;
import com.laundry.device.DeviceCommandService;
import com.laundry.device.DeviceEvents;
import com.laundry.device.link.DeviceNotConnectedException;
import com.laundry.device.link.MqttProperties;
import com.laundry.issue.IssueReportRepository;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.machine.MachineReservation;
import com.laundry.machine.MachineReservationRepository;
import com.laundry.machine.MachineStatusResolver;
import com.laundry.order.BookingSupport;
import com.laundry.order.Order;
import com.laundry.order.OrderEventLog;
import com.laundry.order.OrderLegRepository;
import com.laundry.order.OrderRepository;
import com.laundry.order.ScheduleSnapshot;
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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
    private final OrderLegRepository legs;
    private final IssueReportRepository issues;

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
        /** UAT N4: số yêu cầu "Máy lỗi" khách gửi còn mở; máy vẫn chọn được nhưng không đứng đầu danh sách. */
        private final int openFaultReports;

        public MachineOption(UUID id, String code, String name, Machine.Type type, BigDecimal capacityKg, int cycleMinutes, boolean available, String unavailableReason) {
            this(id, code, name, type, capacityKg, cycleMinutes, available, unavailableReason, 0);
        }

        public MachineOption(UUID id, String code, String name, Machine.Type type, BigDecimal capacityKg, int cycleMinutes, boolean available, String unavailableReason, int openFaultReports) {
            this.id = id;
            this.code = code;
            this.name = name;
            this.type = type;
            this.capacityKg = capacityKg;
            this.cycleMinutes = cycleMinutes;
            this.available = available;
            this.unavailableReason = unavailableReason;
            this.openFaultReports = openFaultReports;
        }
    }

    /** Lý do máy không dùng được khi còn lượt chờ xem lồng (UAT A3d: từng được chọn sẵn cho giặt hộ). */
    static final String DRUM_UNCHECKED = "Lồng chưa kiểm tra, xem lồng ở Tổng quan trước";

    /** Máy dùng được cho bước {@code step} (giặt: máy giặt, sấy: máy sấy) của đơn. */
    @Transactional(readOnly = true)
    public List<MachineOption> options(UUID orderId, LaundryJob.Step step) {
        Machine.Type type = machineType(step);
        List<Machine> allOfType = machines.findByMachineTypeOrderByDisplayOrderAscCodeAsc(type);
        List<Machine> list = new ArrayList<>();
        for (Machine m : allOfType) {
            // Máy đang lắp đặt chưa mở cho khách, trang Máy cũng không hiện (VN-17).
            if (m.getAdminStatus() != Machine.AdminStatus.RETIRED && MachineStatusResolver.opened(m.getDeploymentStatus())) {
                list.add(m);
            }
        }
        Instant now = clock.instant();
        List<UUID> machineIds = machineIds(list);
        ScheduleSnapshot snapshot = support.snapshot(machineIds, now, now.plus(Duration.ofHours(24)));
        // Máy → đơn giặt hộ đang chạy trên máy (trùng máy thì giữ lượt đầu tiên).
        List<LaundryMachineRun> openRuns = runs.findByMachineIdInAndStatusIn(machineIds(list), OPEN);
        Map<UUID, UUID> runningLaundry = new HashMap<>();
        for (LaundryMachineRun run : openRuns) {
            UUID machineId = run.getMachineId();
            UUID runOrderId = run.getOrderId();
            if (!runningLaundry.containsKey(machineId)) {
                runningLaundry.put(machineId, runOrderId);
            }
        }
        Set<UUID> own = ownUnloadReservations(orderId);
        Set<UUID> drumUnchecked = new HashSet<>(legs.machinesAwaitingDrumCheck(machineIds));
        Map<UUID, IssueReportRepository.OpenMachineFaults> faults = issues.openMachineFaults(machineIds);
        List<MachineOption> result = new ArrayList<>();
        for (Machine m : list) {
            int cycle = cycleMinutes(m);
            Instant end = windowEnd(now, cycle);
            String why = null;
            if (!m.inService()) why = "Máy đang lỗi / bảo trì";
            else if (!commands.isOnline(m.getId())) why = "Máy mất kết nối";
            else if (m.drumBlocked()) why = "Khách báo lồng còn đồ: cất đồ và ghi nhận trước";
            else if (drumUnchecked.contains(m.getId())) why = DRUM_UNCHECKED;
            else if (runningLaundry.containsKey(m.getId())) {
                why = orderId.equals(runningLaundry.get(m.getId())) ? "Đang chạy mẻ khác của đơn này" : "Đang chạy đơn giặt hộ khác";
            }
            else if (!snapshot.free(m.getId(), now, end, null) && hasOtherReservation(m.getId(), now, end, own)) {
                why = "Có khách dùng / đặt trong " + (AUTHORIZE_MINUTES + cycle + UNLOAD_MINUTES) + " phút tới";
            }
            IssueReportRepository.OpenMachineFaults f = faults.get(m.getId());
            result.add(new MachineOption(m.getId(), m.getCode(), m.getDisplayName(), m.getMachineType(), m.getCapacityKg(),
                    cycle, why == null, why, f == null ? 0 : f.getCount()));
        }
        // Máy khách báo lỗi (chưa kiểm) xuống sau máy không bị báo; thứ tự trong từng nhóm giữ nguyên (sort ổn định).
        result.sort(Comparator.comparing((MachineOption o) -> o.getOpenFaultReports() > 0));
        return result;
    }

    private static List<UUID> machineIds(List<Machine> list) {
        List<UUID> ids = new ArrayList<>();
        for (Machine m : list) {
            ids.add(m.getId());
        }
        return ids;
    }

    /** Có phiếu giữ máy trong [from, to) không phải khoảng lấy đồ ra của chính đơn này. */
    private boolean hasOtherReservation(UUID machineId, Instant from, Instant to, Set<UUID> own) {
        List<MachineReservation> overlapping = reservations.overlapping(machineId, from, to);
        for (MachineReservation x : overlapping) {
            if (!own.contains(x.getId())) {
                return true;
            }
        }
        return false;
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
        List<LaundryMachineRun> openRuns = runs.findByOrderIdAndStatusIn(orderId, OPEN);
        for (LaundryMachineRun open : openRuns) {
            if (open.getStep() != step) {
                throw new BusinessException(ErrorCode.ORDER_STATE, "Máy " + code(open.getMachineId())
                        + " của bước trước vẫn đang mở: chờ xong hoặc hủy lượt đó trước");
            }
        }
        Optional<Machine> foundMachine = machines.lock(machineId);
        if (!foundMachine.isPresent()) {
            throw BusinessException.notFound("máy");
        }
        Machine m = foundMachine.get();
        if (m.getMachineType() != type) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, step == LaundryJob.Step.WASHING
                    ? "Bước giặt cần chọn máy giặt" : "Bước sấy cần chọn máy sấy");
        }
        if (!m.inService()) throw new BusinessException(ErrorCode.MACHINE_UNAVAILABLE, "Máy " + m.getCode() + " đang lỗi / bảo trì");
        if (!commands.isOnline(m.getId())) {
            throw new BusinessException(ErrorCode.MACHINE_UNAVAILABLE, "Máy " + m.getCode() + " đang mất kết nối");
        }
        if (m.drumBlocked() || !legs.machinesAwaitingDrumCheck(List.of(m.getId())).isEmpty()) {
            throw new BusinessException(ErrorCode.MACHINE_UNAVAILABLE, "Máy " + m.getCode() + " còn lồng chưa kiểm tra: xem lồng ở Tổng quan"
                    + " (báo trống hoặc ghi nhận đồ bỏ quên) trước khi bỏ đồ của đơn này vào");
        }
        if (!runs.findByMachineIdAndStatusIn(m.getId(), OPEN).isEmpty()) {
            throw new BusinessException(ErrorCode.MACHINE_UNAVAILABLE, "Máy " + m.getCode() + " đang chạy giặt hộ");
        }
        int cycle = cycleMinutes(m);
        Instant end = windowEnd(now, cycle);
        // Mẻ trước của chính đơn này trên máy đã xong (đang giữ thêm để lấy đồ ra): nhả để chạy mẻ tiếp ngay.
        for (UUID rid : ownUnloadReservations(orderId)) {
            Optional<MachineReservation> found = reservations.findById(rid);
            if (found.isPresent()) {
                MachineReservation x = found.get();
                if (x.getMachineId().equals(m.getId())) {
                    x.setActive(false);
                    reservations.saveAndFlush(x);
                }
            }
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
        if (j.getProcessingStep() != step || j.getStage() != LaundryJob.Stage.PROCESSING) laundry.progressByMachine(orderId, step);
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
            JsonNode s = null;
            Optional<Device> device = devices.findByMachineId(run.getMachineId());
            if (device.isPresent()) {
                String json = device.get().getLastStatus();
                if (json != null) {
                    try {
                        s = mapper.readTree(json);
                    } catch (RuntimeException e) {
                        s = null;
                    }
                }
            }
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
        Optional<LaundryMachineRun> locked = runs.lock(runId);
        LaundryMachineRun run = null;
        if (locked.isPresent()) {
            run = locked.get();
        }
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
        Optional<LaundryMachineRun> byAuthorization = runs.findByAuthorizationId(authorizationId);
        if (!byAuthorization.isPresent()) return;
        LaundryMachineRun found = byAuthorization.get();
        if (!found.getMachineId().equals(e.getMachineId())) return;
        LaundryMachineRun run = runs.lock(found.getId()).get();
        switch (e.getType()) {
            case "START_REQUEST":
                startRequest(e, run, b);
                break;
            case "STARTED":
                started(e.getDeviceId(), run);
                break;
            case "AUTH_ACK":
                if (!b.path("success").asBoolean(false)) {
                    deviceFailed(e, run, "Máy từ chối nhận lệnh: " + b.path("reason").asString(""));
                }
                break;
            case "START_REJECTED":
            case "START_FAILED":
            case "AUTH_EXPIRED":
                deviceFailed(e, run, "Máy không chạy (" + e.getType() + " " + b.path("reason").asString("") + ")");
                break;
            case "LOAD_WEIGHED": {
                long secondsLeft = Duration.between(clock.instant(), run.getAuthorizedUntil()).toSeconds();
                commands.trySend(new DeviceCommandService.Target(e.getDeviceId(),
                                b.path("machineId").asString("")), DeviceCommandService.Spec.system("LOAD_VERDICT",
                        Map.of("authorizationId", authorizationId.toString(), "accepted", true, "reason", "",
                                "expiresInSeconds", Math.max(10, secondsLeft))));
                break;
            }
            default:
                log.debug("[LAUNDRY RUN] {} auth {} ignored", e.getDeviceId(), e.getType());
                break;
        }
    }

    /** Nhân viên bấm START: duyệt nếu lượt còn hiệu lực và đơn còn mở. Bo chờ tối đa 5 s. */
    private void startRequest(DeviceEvents.Auth e, LaundryMachineRun run, JsonNode b) {
        Instant now = clock.instant();
        String denied = null;
        if (run.getStatus() != LaundryMachineRun.Status.AUTHORIZED) denied = "NOT_ACTIVATED";
        else if (now.isAfter(run.getAuthorizedUntil().plusSeconds(5))) denied = "EXPIRED";
        else if (orderClosedOrMissing(run.getOrderId())) denied = "ORDER_CLOSED";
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

    /** Đơn không còn hoặc đã kết thúc. */
    private boolean orderClosedOrMissing(UUID orderId) {
        Optional<Order> found = orders.findById(orderId);
        if (!found.isPresent()) {
            return true;
        }
        return !found.get().isOpen();
    }

    private void started(String deviceId, LaundryMachineRun run) {
        if (run.getStatus() != LaundryMachineRun.Status.AUTHORIZED) return;
        Instant now = clock.instant();
        run.setStatus(LaundryMachineRun.Status.RUNNING);
        run.setStartedAt(now);
        run.setExpectedEndAt(now.plus(Duration.ofMinutes(run.getCycleMinutes())));
        // Bấm START sớm: trả phần thời gian chờ cho khách tự phục vụ.
        MachineReservation r = reservation(run);
        if (r != null) {
            Instant end = run.getExpectedEndAt().plus(Duration.ofMinutes(UNLOAD_MINUTES));
            if (end.isBefore(r.getEndsAt())) {
                r.setStartsAt(now.isBefore(r.getStartsAt()) ? now : r.getStartsAt());
                r.setEndsAt(end);
                reservations.saveAndFlush(r);
            }
        }
        if (run.getStep() == LaundryJob.Step.DRYING) releaseEmptiedWashers(run);
        events.device(run.getOrderId(), "LAUNDRY_MACHINE_STARTED", deviceId, Map.of("step", run.getStep().name(),
                "machine", code(run.getMachineId()), "expectedEnd", run.getExpectedEndAt().toString()));
        realtime.machineChanged(run.getMachineId(), "LAUNDRY_RUNNING");
    }

    /**
     * Máy sấy đã chạy thì đồ đã ra khỏi máy giặt: nhả phần giữ thêm của máy giặt (L3-03). Giặt nhiều máy mà mới sấy một phần thì
     * chưa biết máy nào đã trống, nên giữ nguyên tới khi số mẻ sấy đã chạy đủ số mẻ giặt.
     */
    private void releaseEmptiedWashers(LaundryMachineRun dryer) {
        List<LaundryMachineRun> washed = new ArrayList<>();
        int dried = 0;
        for (LaundryMachineRun r : runs.findByOrderIdOrderByCreatedAt(dryer.getOrderId())) {
            if (r.getStep() == LaundryJob.Step.WASHING && r.getStatus() == LaundryMachineRun.Status.DONE) washed.add(r);
            if (r.getStep() == LaundryJob.Step.DRYING && (r.getStatus() == LaundryMachineRun.Status.RUNNING
                    || r.getStatus() == LaundryMachineRun.Status.DONE)) dried++;
        }
        if (dried < washed.size()) return;
        for (LaundryMachineRun r : washed) support.releaseReservation(r.getReservationId());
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
        if (running && !runId.isEmpty()) {
            // Mất tin STARTED nhưng máy đang chạy đúng mẻ này: ghi nhận đã chạy (UAT G26).
            for (LaundryMachineRun r : runs.findByMachineIdAndStatusIn(e.getMachineId(), EnumSet.of(LaundryMachineRun.Status.AUTHORIZED))) {
                if (runId.equals(r.getId().toString())) started(e.getDeviceId(), runs.lock(r.getId()).get());
            }
        }
        for (LaundryMachineRun r : runs.findByMachineIdAndStatusIn(e.getMachineId(), EnumSet.of(LaundryMachineRun.Status.RUNNING))) {
            if (!runId.isEmpty() && !runId.equals(r.getId().toString())) continue;
            LaundryMachineRun run = runs.lock(r.getId()).get();
            if ("COMPLETED".equals(phase) || "COMPLETED".equals(status)) {
                finished(e.getDeviceId(), run, null);
            } else if ("ERROR".equals(status)) {
                finished(e.getDeviceId(), run, ("Máy báo lỗi: " + com.laundry.device.BoardErrors.text(b.path("error").asString(""))).strip());
            } else if (!running && (IDLE_PHASES.contains(phase) || IDLE_PHASES.contains(status))
                    && run.getStartedAt() != null && run.getStartedAt().isBefore(now.minusSeconds(30))) {
                // Về rảnh mà không thấy COMPLETED: gần giờ xong thì coi như xong, còn sớm là bị dừng giữa chừng.
                boolean restarted = com.laundry.order.DeviceRestart.since(b, run.getStartedAt(), now);
                boolean nearEnd = com.laundry.order.DeviceRestart.nearEnd(restarted, run.getExpectedEndAt(), run.getUpdatedAt(), now);
                finished(e.getDeviceId(), run, nearEnd ? null : restarted ? com.laundry.order.OrderLeg.RESTARTED : "Máy dừng trước khi xong");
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
            finished(e.getDeviceId(), runs.lock(r.getId()).get(), completed ? null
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
        MachineReservation r = reservation(run);
        if (r != null) {
            Instant end = now.plus(Duration.ofMinutes(UNLOAD_MINUTES));
            if (keepForUnload && end.isAfter(r.getStartsAt())) {
                if (end.isBefore(r.getEndsAt())) r.setEndsAt(end);
            } else {
                r.setActive(false);
            }
            reservations.saveAndFlush(r);
        }
        realtime.machineChanged(run.getMachineId(), "LAUNDRY_" + status.name());
    }

    private MachineReservation reservation(LaundryMachineRun run) {
        if (run.getReservationId() == null) {
            return null;
        }
        Optional<MachineReservation> found = reservations.findById(run.getReservationId());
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
        List<LaundryMachineRun> done = runs.findByOrderIdAndStatusIn(orderId, EnumSet.of(LaundryMachineRun.Status.DONE));
        Set<UUID> result = new HashSet<>();
        for (LaundryMachineRun run : done) {
            UUID reservationId = run.getReservationId();
            if (reservationId != null) {
                result.add(reservationId);
            }
        }
        return result;
    }

    /** Lượt {@code runId} của đơn, còn đang mở. */
    private LaundryMachineRun openRun(UUID orderId, UUID runId) {
        Optional<LaundryMachineRun> found = runs.lock(runId);
        if (!found.isPresent()) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Lượt chạy máy này đã kết thúc");
        }
        LaundryMachineRun r = found.get();
        if (!r.getOrderId().equals(orderId) || !r.getStatus().open()) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Lượt chạy máy này đã kết thúc");
        }
        return r;
    }

    private Order lockOpen(UUID orderId) {
        Optional<Order> found = orders.lock(orderId);
        if (!found.isPresent() || found.get().getService() != Order.Service.LAUNDRY) {
            throw BusinessException.notFound("đơn giặt hộ");
        }
        Order o = found.get();
        if (!o.isOpen()) throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn đã kết thúc");
        return o;
    }

    private static Machine.Type machineType(LaundryJob.Step step) {
        switch (step) {
            case WASHING:
                return Machine.Type.WASHER;
            case DRYING:
                return Machine.Type.DRYER;
            default:
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Chỉ chạy máy ở bước giặt hoặc sấy");
        }
    }

    private static int cycleMinutes(Machine m) {
        if (m.getCycleMinutes() > 0) return m.getCycleMinutes();
        return m.getMachineType() == Machine.Type.DRYER ? 40 : 45;
    }

    private static Instant windowEnd(Instant now, int cycleMinutes) {
        return now.plus(Duration.ofMinutes(AUTHORIZE_MINUTES + cycleMinutes + UNLOAD_MINUTES));
    }

    private String code(UUID machineId) {
        Optional<Machine> found = machines.findById(machineId);
        if (!found.isPresent()) {
            return "?";
        }
        String machineCode = found.get().getCode();
        if (machineCode == null) {
            return "?";
        }
        return machineCode;
    }

    private static UUID uuid(String s) {
        try {
            return s == null || s.isBlank() ? null : UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
