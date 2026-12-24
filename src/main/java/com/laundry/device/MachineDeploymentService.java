package com.laundry.device;

import com.laundry.audit.AuditService;
import com.laundry.common.Reasons;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.link.DeviceLinkHub;
import com.laundry.device.link.DeviceNotConnectedException;
import com.laundry.machine.EquipmentUsage;
import com.laundry.machine.Machine;
import com.laundry.machine.Machine.DeploymentStatus;
import com.laundry.machine.MachineAvailabilityChanged;
import com.laundry.machine.MachineRepository;
import com.laundry.machine.MachineReservation;
import com.laundry.machine.MachineReservationRepository;
import com.laundry.security.Actor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Lắp đặt máy theo mã máy (W01): gắn bo -> self-test -> đưa vào hoạt động; bảo trì; hủy liên kết.
 * Kết quả self-test đến từ bo qua event SELF_TEST_RESULT; chỉ máy ACTIVE mới bán được ({@link Machine#sellable()}).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class MachineDeploymentService {

    /** Bước được chạy (lại) self-test; khớp SELF_TESTABLE của web quản lý. */
    static final Set<DeploymentStatus> SELF_TESTABLE = EnumSet.of(DeploymentStatus.PROVISIONED,
            DeploymentStatus.TEST_FAILED, DeploymentStatus.TEST_PASSED, DeploymentStatus.MAINTENANCE);
    /** Ngoài thời gian chờ bấm START, firmware cần thêm vài giây (còi, động cơ/quạt); quá hạn này thì coi như không có kết quả. */
    private static final long RESULT_GRACE_SECONDS = 90;
    static final String SELF_TEST = "SELF_TEST";

    private final MachineRepository machines;
    private final DeviceRepository devices;
    private final DeviceAdminService deviceAdmin;
    private final DeviceCommandService commands;
    private final EquipmentUsage usage;
    private final MachineReservationRepository reservations;
    private final DeviceLinkHub hub;
    private final AuditService audit;
    private final ApplicationEventPublisher events;
    private final ObjectMapper mapper;
    private final Clock clock;

    /** Thời gian bo chờ kỹ thuật viên bấm START trong self-test (firmware giới hạn 5–120 giây). */
    @Value("${app.deployment.self-test-button-seconds:60}")
    private int buttonSeconds = 60;

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ProvisioningView {
        private final String machineCode;
        private final DeploymentStatus deploymentStatus;
        private final String deviceId;
        private final String deviceStatus;
        private final boolean deviceConnected;
        private final boolean online;
        private final Instant lastHeartbeatAt;
        private final String firmwareVersion;
        private final Instant lastSelfTestAt;
        private final Boolean lastSelfTestPassed;
        private final String lastSelfTestDetail;
        private final Instant maintenanceSince;
        private final Instant commissionedAt;

        public ProvisioningView(String machineCode, DeploymentStatus deploymentStatus, String deviceId, String deviceStatus, boolean deviceConnected, boolean online, Instant lastHeartbeatAt, String firmwareVersion, Instant lastSelfTestAt, Boolean lastSelfTestPassed, String lastSelfTestDetail, Instant maintenanceSince, Instant commissionedAt) {
            this.machineCode = machineCode;
            this.deploymentStatus = deploymentStatus;
            this.deviceId = deviceId;
            this.deviceStatus = deviceStatus;
            this.deviceConnected = deviceConnected;
            this.online = online;
            this.lastHeartbeatAt = lastHeartbeatAt;
            this.firmwareVersion = firmwareVersion;
            this.lastSelfTestAt = lastSelfTestAt;
            this.lastSelfTestPassed = lastSelfTestPassed;
            this.lastSelfTestDetail = lastSelfTestDetail;
            this.maintenanceSince = maintenanceSince;
            this.commissionedAt = commissionedAt;
        }
    }

    /** {@code commandId} dạng SELFTEST-&lt;uuid&gt;; uuid là id dòng device_commands (bo nhận và trả lại uuid trần). */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class SelfTestReceipt {
        private final String commandId;
        private final int buttonTimeoutSeconds;
        private final String machineCode;
        private final String deviceId;

        public SelfTestReceipt(String commandId, int buttonTimeoutSeconds, String machineCode, String deviceId) {
            this.commandId = commandId;
            this.buttonTimeoutSeconds = buttonTimeoutSeconds;
            this.machineCode = machineCode;
            this.deviceId = deviceId;
        }
    }

    @Transactional(readOnly = true)
    public ProvisioningView provisioning(String code) {
        return view(byCode(code));
    }

    /**
     * Gắn bo đã duyệt vào máy chưa có bo. Self-test không tự chạy (động cơ/quạt sẽ quay): người vận hành đứng cạnh máy
     * rồi bấm "Chạy self-test" ({@link #selfTest}).
     */
    @Transactional
    public ProvisioningView pair(String code, String deviceId) {
        if (deviceId == null || deviceId.isBlank()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Chọn thiết bị");
        }
        Machine m = locked(code);
        if (m.getDeploymentStatus() != DeploymentStatus.UNASSIGNED || boundDevice(m.getId()) != null) {
            throw new BusinessException(ErrorCode.DEVICE_STATE, "Máy " + m.getCode() + " đã gắn thiết bị; hủy liên kết trước");
        }
        Optional<Device> found = devices.findById(deviceId.trim());
        if (!found.isPresent()) {
            throw BusinessException.notFound("thiết bị");
        }
        Device d = found.get();
        // Chỉ nhận bo đã duyệt, chưa gắn: chuyển bo đang chạy ở máy khác phải đi qua hủy liên kết / thay thiết bị.
        if (d.getLinkState() != Device.LinkState.VERIFIED) {
            throw new BusinessException(ErrorCode.DEVICE_STATE, d.getLinkState() == Device.LinkState.BOUND
                    ? "Thiết bị " + d.getId() + " đang gắn ở máy/tủ khác" : "Thiết bị " + d.getId() + " cần được duyệt trước");
        }
        deviceAdmin.bind(d.getId(), m.getId(), null, "Gắn thiết bị từ mục Lắp đặt máy " + m.getCode());
        return view(m);
    }

    /** Yêu cầu bo tự kiểm tra; HTTP thành công chỉ xác nhận lệnh đã gửi, kết quả về sau qua SELF_TEST_RESULT. */
    @Transactional(noRollbackFor = DeviceNotConnectedException.class)
    public SelfTestReceipt selfTest(String code) {
        Machine m = locked(code);
        if (!SELF_TESTABLE.contains(m.getDeploymentStatus())) {
            throw new BusinessException(ErrorCode.DEVICE_STATE, m.getDeploymentStatus() == DeploymentStatus.TESTING
                    ? "Máy " + m.getCode() + " đang self-test; chờ kết quả"
                    : "Máy " + m.getCode() + " không ở bước chạy self-test. Tải lại trang để xem bước hiện tại.");
        }
        DeviceCommand c = sendSelfTest(m, DeviceCommand.Source.STAFF, "Self-test lắp đặt máy " + m.getCode());
        audit.user("MACHINE_SELF_TEST_REQUESTED", "machine", m.getId().toString(), "Self-test lắp đặt",
                null, Map.of("commandId", c.getId().toString(), "deviceId", c.getDeviceId()));
        return new SelfTestReceipt("SELFTEST-" + c.getId(), buttonSeconds, m.getCode(), c.getDeviceId());
    }

    /** Đưa vào hoạt động (hoặc hoàn tất bảo trì): cần self-test gần nhất đạt và bo đang kết nối. */
    @Transactional
    public ProvisioningView commission(String code) {
        Machine m = locked(code);
        if (m.getDeploymentStatus() != DeploymentStatus.TEST_PASSED || !Boolean.TRUE.equals(m.getLastSelfTestPassed())) {
            throw new BusinessException(ErrorCode.DEVICE_STATE, "Máy " + m.getCode() + " cần self-test đạt trước khi đưa vào hoạt động");
        }
        Device d = boundDevice(m.getId());
        if (d == null) {
            throw new BusinessException(ErrorCode.DEVICE_STATE, "Máy " + m.getCode() + " chưa gắn thiết bị");
        }
        if (!hub.isConnected(d.getId())) {
            throw new DeviceNotConnectedException("Thiết bị của máy " + m.getCode() + " đang ngoại tuyến");
        }
        if (m.getAdminStatus() == Machine.AdminStatus.RETIRED) {
            throw new BusinessException(ErrorCode.DEVICE_STATE, "Máy " + m.getCode() + " đã ngừng dùng");
        }
        if (m.getPriceVnd() == null) {
            throw new BusinessException(ErrorCode.MACHINE_NOT_SELLABLE, "Máy " + m.getCode()
                    + " chưa có giá; đặt giá hoặc gắn bảng giá trước khi đưa ra bán");
        }
        boolean fromMaintenance = m.getMaintenanceSince() != null;
        Instant now = clock.instant();
        m.setDeploymentStatus(DeploymentStatus.ACTIVE);
        m.setMaintenanceSince(null);
        // Xong sớm hơn lịch bảo trì: nhả phần còn lại, không thì job kéo máy về bảo trì ngay sau đó.
        for (MachineReservation r : reservations.upcomingMaintenance(m.getId(), now)) {
            if (!r.getStartsAt().isAfter(now)) r.setActive(false);
        }
        if (m.getCommissionedAt() == null) {
            m.setCommissionedAt(now);
        }
        // Máy bị đánh Lỗi / Bảo trì rồi self-test lại đạt: xác nhận này cũng trả máy về dùng được.
        if (m.getAdminStatus() != Machine.AdminStatus.ACTIVE) {
            m.setAdminStatus(Machine.AdminStatus.ACTIVE);
            m.setStatusReason(null);
            m.setStatusChangedAt(now);
            m.setStatusChangedBy(Actor.userId());
        }
        audit.user(fromMaintenance ? "MACHINE_MAINTENANCE_FINISHED" : "MACHINE_COMMISSIONED", "machine",
                m.getId().toString(), fromMaintenance ? "Hoàn tất bảo trì" : "Đưa vào hoạt động",
                null, Map.of("deviceId", d.getId(), "selfTestAt", String.valueOf(m.getLastSelfTestAt())));
        events.publishEvent(new MachineAvailabilityChanged(m.getId(), true, "Máy " + m.getCode() + " vào hoạt động"));
        return view(m);
    }

    /** Tạm ngừng cho thuê máy đang ACTIVE để sửa; từ chối khi còn lượt mở trên máy. Quay lại bằng self-test rồi commission. */
    @Transactional
    public ProvisioningView startMaintenance(String code, String rawReason) {
        String reason = rawReason == null || rawReason.isBlank() ? "Bảo trì từ mục Lắp đặt" : Reasons.require(rawReason);
        Machine m = locked(code);
        if (m.getDeploymentStatus() != DeploymentStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.DEVICE_STATE, "Chỉ máy đang hoạt động mới đưa vào bảo trì được");
        }
        usage.requireNoCustomerOrBooking(m.getId());
        m.setDeploymentStatus(DeploymentStatus.MAINTENANCE);
        m.setMaintenanceSince(clock.instant());
        audit.user("MACHINE_MAINTENANCE_STARTED", "machine", m.getId().toString(), reason,
                Map.of("deploymentStatus", DeploymentStatus.ACTIVE), Map.of("deploymentStatus", DeploymentStatus.MAINTENANCE));
        events.publishEvent(new MachineAvailabilityChanged(m.getId(), false,
                com.laundry.machine.MachineService.pausedReason(m.getCode())));
        return view(m);
    }

    /** Hủy liên kết: thu hồi bo của máy (phải được duyệt lại mới dùng được), máy về chưa gán thiết bị. */
    @Transactional
    public void unpair(String code) {
        Machine m = locked(code);
        Device d = boundDevice(m.getId());
        if (d == null) {
            throw new BusinessException(ErrorCode.DEVICE_STATE, "Máy " + m.getCode() + " chưa gắn thiết bị");
        }
        usage.requireNoCustomerOrBooking(m.getId());
        deviceAdmin.revoke(d.getId(), "Hủy liên kết từ mục Lắp đặt máy " + m.getCode());
    }

    // ---- Tin từ bo ----

    @EventListener
    public void onEvent(DeviceEvents.Event e) {
        if (e.getMachineId() == null || !"SELF_TEST_RESULT".equals(e.getType())) {
            return;
        }
        Optional<Machine> found = machines.lock(e.getMachineId());
        if (!found.isPresent()) {
            return;
        }
        Machine m = found.get();
        JsonNode b = e.getBody();
        UUID commandId = DeviceInbound.uuid(DeviceInbound.text(b, "commandId"));
        boolean current = commandId != null && commandId.equals(m.getSelfTestCommandId());
        // Kết quả của lệnh cũ (đã có lệnh mới) bỏ qua; kết quả trễ sau khi đã báo hết hạn vẫn nhận nếu đúng lệnh.
        boolean accept = m.getDeploymentStatus() == DeploymentStatus.TESTING ? commandId == null || current
                : current && m.getDeploymentStatus() == DeploymentStatus.TEST_FAILED;
        if (!accept) {
            log.info("[DEPLOY] {} ignored SELF_TEST_RESULT {} in {}", m.getCode(), commandId, m.getDeploymentStatus());
            return;
        }
        JsonNode checks = b.path("checks");
        String detail = mapper.writeValueAsString(checks.isObject() ? checks : mapper.createObjectNode());
        record(m, b.path("passed").asBoolean(false), detail);
        audit.device(e.getDeviceId(), "MACHINE_SELF_TEST_RESULT", "machine", m.getId().toString(),
                Map.of("passed", m.getLastSelfTestPassed(), "commandId", String.valueOf(commandId)));
    }

    /** Bo từ chối lệnh SELF_TEST (ví dụ BUSY): kết thúc lượt kiểm tra là không đạt kèm lý do. */
    @EventListener
    public void onAck(DeviceEvents.CommandAck e) {
        if (e.isSuccess() || e.getCommandId() == null || !SELF_TEST.equals(e.getCommand())) {
            return;
        }
        Optional<Machine> byCommand = machines.findBySelfTestCommandId(e.getCommandId());
        if (!byCommand.isPresent()) {
            return;
        }
        Optional<Machine> lockedMachine = machines.lock(byCommand.get().getId());
        if (!lockedMachine.isPresent()) {
            return;
        }
        Machine m = lockedMachine.get();
        if (m.getDeploymentStatus() == DeploymentStatus.TESTING && e.getCommandId().equals(m.getSelfTestCommandId())) {
            String reason = e.getReason() == null || e.getReason().isBlank() ? "REJECTED" : e.getReason();
            record(m, false, json(Map.of("reason", reason)));
        }
    }

    /** Self-test không có kết quả sau thời gian chờ: không đạt (NO_RESULT), cho chạy lại. */
    @Transactional
    public int timeoutSelfTests() {
        Instant before = clock.instant().minusSeconds(buttonSeconds + RESULT_GRACE_SECONDS);
        List<Machine> stale = machines.findByDeploymentStatusAndSelfTestRequestedAtBefore(DeploymentStatus.TESTING, before);
        for (Machine x : stale) {
            Optional<Machine> found = machines.lock(x.getId());
            if (found.isPresent()) {
                Machine m = found.get();
                if (m.getDeploymentStatus() == DeploymentStatus.TESTING) {
                    record(m, false, json(Map.of("reason", "NO_RESULT")));
                }
            }
        }
        return stale.size();
    }

    /** Tới giờ một khoảng bảo trì đã lên lịch: máy đang hoạt động chuyển sang bảo trì, hết giờ vẫn phải self-test lại. */
    @Transactional
    public int startScheduledMaintenance() {
        int changed = 0;
        for (UUID id : reservations.inMaintenanceWindow(clock.instant())) {
            Optional<Machine> found = machines.lock(id);
            if (!found.isPresent()) {
                continue;
            }
            Machine m = found.get();
            if (m.getDeploymentStatus() != DeploymentStatus.ACTIVE) {
                continue;
            }
            m.requireRetest(clock.instant());
            audit.system("MACHINE_MAINTENANCE_STARTED", "machine", m.getId().toString(), "Tới lịch bảo trì",
                    Map.of("deploymentStatus", DeploymentStatus.ACTIVE), Map.of("deploymentStatus", m.getDeploymentStatus()));
            changed++;
        }
        return changed;
    }

    // ---- Nội bộ ----

    /**
     * Gửi SELF_TEST rồi chuyển máy sang TESTING; bo offline thì ném lỗi và máy giữ nguyên bước. Bo còn giữ lỗi cũ thì từ
     * chối self-test, nên khởi động lại bo trước (bo đang chạy tự từ chối lệnh này).
     */
    private DeviceCommand sendSelfTest(Machine m, DeviceCommand.Source source, String reason) {
        DeviceCommandService.Target target = commands.machineTarget(m.getId());
        if (boardInError(m.getId())) {
            commands.trySend(target, new DeviceCommandService.Spec("RESET", Map.of(), source,
                    "Xóa lỗi cũ trước khi self-test", null, null, null));
        }
        DeviceCommand c = commands.send(target, new DeviceCommandService.Spec(SELF_TEST,
                Map.of("buttonTimeoutSeconds", buttonSeconds), source, reason, null, null, null));
        m.setDeploymentStatus(DeploymentStatus.TESTING);
        m.setSelfTestCommandId(c.getId());
        m.setSelfTestRequestedAt(clock.instant());
        return c;
    }

    private boolean boardInError(UUID machineId) {
        Device d = boundDevice(machineId);
        if (d == null || d.getLastStatus() == null) return false;
        return "ERROR".equalsIgnoreCase(mapper.readTree(d.getLastStatus()).path("status").asString(""));
    }

    private void record(Machine m, boolean passed, String detail) {
        m.setLastSelfTestAt(clock.instant());
        m.setLastSelfTestPassed(passed);
        m.setLastSelfTestDetail(detail);
        m.setDeploymentStatus(passed ? DeploymentStatus.TEST_PASSED : DeploymentStatus.TEST_FAILED);
    }

    /** Bo đang gắn với máy; null nếu chưa có. */
    private Device boundDevice(UUID machineId) {
        Optional<Device> found = devices.findByMachineId(machineId);
        if (!found.isPresent()) {
            return null;
        }
        Device device = found.get();
        if (device.getLinkState() != Device.LinkState.BOUND) {
            return null;
        }
        return device;
    }

    private Machine byCode(String code) {
        String normalized = code == null ? "" : code.trim();
        Optional<Machine> found = machines.findByCode(normalized);
        if (!found.isPresent()) {
            throw BusinessException.notFound("máy");
        }
        return found.get();
    }

    private Machine locked(String code) {
        UUID machineId = byCode(code).getId();
        Optional<Machine> found = machines.lock(machineId);
        if (!found.isPresent()) {
            throw BusinessException.notFound("máy");
        }
        return found.get();
    }

    private String json(Map<String, Object> value) {
        return mapper.writeValueAsString(value);
    }

    private ProvisioningView view(Machine m) {
        Device d = boundDevice(m.getId());
        if (d == null) {
            return new ProvisioningView(m.getCode(), m.getDeploymentStatus(), null, null, false, false, null, null,
                    m.getLastSelfTestAt(), m.getLastSelfTestPassed(), m.getLastSelfTestDetail(), m.getMaintenanceSince(),
                    m.getCommissionedAt());
        }
        String deviceStatus = m.getDeploymentStatus() == DeploymentStatus.ACTIVE ? "ACTIVE" : "PROVISIONED";
        return new ProvisioningView(m.getCode(), m.getDeploymentStatus(), d.getId(), deviceStatus,
                hub.isConnected(d.getId()), d.isOnline(), d.getLastSeenAt(), d.getFirmwareVersion(), m.getLastSelfTestAt(),
                m.getLastSelfTestPassed(), m.getLastSelfTestDetail(), m.getMaintenanceSince(), m.getCommissionedAt());
    }
}
