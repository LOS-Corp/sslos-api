package com.laundry.device;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.laundry.common.Reasons;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.link.DeviceFrame;
import com.laundry.device.link.DeviceLinkHub;
import com.laundry.common.AfterCommit;
import com.laundry.device.link.DeviceNotConnectedException;
import com.laundry.audit.AuditService;
import com.laundry.locker.Locker;
import com.laundry.locker.LockerRepository;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.security.Actor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Mọi lệnh xuống bo đi qua đây: lưu device_commands rồi gửi down/command.
 * Lệnh của nhân viên bắt buộc có lý do và ghi nhật ký (§2, §16).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DeviceCommandService {

    /** Lệnh nhân viên được gửi trực tiếp; kích hoạt máy / mở ô đi qua module đặt lượt / locker. */
    public static final Set<String> STAFF_MACHINE_COMMANDS = Set.of("STOP", "RESET", "STATUS", "SELF_TEST");

    private final DeviceCommandRepository commands;
    private final DeviceRepository devices;
    private final MachineRepository machines;
    private final LockerRepository lockers;
    private final DeviceLinkHub hub;
    private final AuditService audit;
    private final ObjectMapper mapper;
    private final Clock clock;

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Target {
        private final String deviceId;
        private final String code;

        public Target(String deviceId, String code) {
            this.deviceId = deviceId;
            this.code = code;
        }
    }

    /** {@code id}: đặt sẵn commandId (null = tự sinh). */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Spec {
        private final UUID id;
        private final String type;
        private final Map<String, Object> fields;
        private final DeviceCommand.Source source;
        private final String reason;
        private final UUID orderLegId;
        private final UUID lockerAssignmentId;
        private final UUID kioskId;

        /** Jackson đọc JSON qua constructor này (như record trước đây). */
        @JsonCreator
        public Spec(UUID id, String type, Map<String, Object> fields, DeviceCommand.Source source, String reason, UUID orderLegId, UUID lockerAssignmentId, UUID kioskId) {
            this.id = id;
            this.type = type;
            this.fields = fields;
            this.source = source;
            this.reason = reason;
            this.orderLegId = orderLegId;
            this.lockerAssignmentId = lockerAssignmentId;
            this.kioskId = kioskId;
        }

        public Spec(String type, Map<String, Object> fields, DeviceCommand.Source source, String reason,
                    UUID orderLegId, UUID lockerAssignmentId, UUID kioskId) {
            this(null, type, fields, source, reason, orderLegId, lockerAssignmentId, kioskId);
        }

        public static Spec system(String type, Map<String, Object> fields) {
            return new Spec(null, type, fields, DeviceCommand.Source.SYSTEM, null, null, null, null);
        }
    }

    /** Lệnh theo id; null nếu id trống hoặc không có lệnh. */
    public DeviceCommand find(UUID id) {
        if (id == null) {
            return null;
        }
        java.util.Optional<DeviceCommand> found = commands.findById(id);
        if (!found.isPresent()) {
            return null;
        }
        return found.get();
    }

    public Target machineTarget(UUID machineId) {
        Machine m = machines.findById(machineId).orElseThrow(() -> BusinessException.notFound("máy"));
        Device d = devices.findByMachineId(machineId).filter(x -> x.getLinkState() == Device.LinkState.BOUND)
                .orElseThrow(() -> new DeviceNotConnectedException("Máy " + m.getCode() + " chưa gắn bo mạch"));
        return new Target(d.getId(), m.getCode());
    }

    public Target lockerTarget(UUID lockerId) {
        Locker l = lockers.findById(lockerId).orElseThrow(() -> BusinessException.notFound("tủ locker"));
        Device d = devices.findByLockerId(lockerId).filter(x -> x.getLinkState() == Device.LinkState.BOUND)
                .orElseThrow(() -> new DeviceNotConnectedException("Tủ " + l.getCode() + " chưa gắn bo mạch"));
        return new Target(d.getId(), l.getCode());
    }

    public boolean isOnline(UUID machineId) {
        return devices.findByMachineId(machineId).filter(d -> d.getLinkState() == Device.LinkState.BOUND)
                .map(d -> hub.isConnected(d.getId())).orElse(false);
    }

    /** Bo của tủ locker đã gắn và đang kết nối. */
    public boolean isLockerOnline(UUID lockerId) {
        return devices.findByLockerId(lockerId).filter(d -> d.getLinkState() == Device.LinkState.BOUND)
                .map(d -> hub.isConnected(d.getId())).orElse(false);
    }

    /**
     * Lưu và gửi lệnh. {@code commandId} = id dòng device_commands (trừ khi {@code fields} đã có).
     * Ném {@link DeviceNotConnectedException} khi bo không online (dòng lệnh vẫn được lưu với FAILED).
     */
    @Transactional(noRollbackFor = DeviceNotConnectedException.class)
    public DeviceCommand send(Target target, Spec spec) {
        DeviceCommand c = new DeviceCommand();
        if (spec.getId() != null) c.setId(spec.getId());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", spec.getType());
        payload.put("commandId", c.getId().toString());
        payload.put("machineId", target.getCode());
        if (spec.getFields() != null) payload.putAll(spec.getFields());
        String json = mapper.writeValueAsString(payload);
        c.setDeviceId(target.getDeviceId());
        c.setCommandType(spec.getType());
        c.setPayload(json);
        c.setOrderLegId(spec.getOrderLegId());
        c.setLockerAssignmentId(spec.getLockerAssignmentId());
        c.setSource(spec.getSource());
        c.setKioskId(spec.getKioskId());
        c.setReason(spec.getReason());
        if (spec.getSource() == DeviceCommand.Source.STAFF) c.setRequestedBy(Actor.userId());
        c.setAttempts(1);
        Instant now = clock.instant();
        if (!hub.isConnected(target.getDeviceId())) {
            c.setStatus(DeviceCommand.Status.FAILED);
            commands.save(c);
            throw new DeviceNotConnectedException("Thiết bị " + target.getDeviceId() + " đang mất kết nối");
        }
        c.setStatus(DeviceCommand.Status.SENT);
        c.setSentAt(now);
        commands.save(c);
        // Đẩy xuống bo sau khi commit: bo trả ack / auth gần như ngay, gửi trong transaction thì bên xử lý ack có thể
        // chưa thấy dòng lệnh và trạng thái nghiệp vụ đi kèm (vd. phần sấy thêm đã trả) và bỏ qua ack; transaction
        // rollback thì bo cũng không chạy lệnh. Mất kết nối đúng lúc này: lệnh SENT không có ack, timeoutStale xử lý.
        String deviceId = target.getDeviceId();
        AfterCommit.run(() -> {
            try {
                hub.send(deviceId, DeviceFrame.COMMAND, json);
            } catch (DeviceNotConnectedException e) {
                log.warn("[CMD] {} for {} lost after commit: {}", spec.getType(), deviceId, e.getMessage());
            }
        });
        return c;
    }

    /** Như {@link #send} nhưng không ném lỗi khi bo offline; trả false. */
    @Transactional
    public boolean trySend(Target target, Spec spec) {
        try {
            send(target, spec);
            return true;
        } catch (DeviceNotConnectedException e) {
            log.warn("[CMD] {} not sent to {}: {}", spec.getType(), target.getDeviceId(), e.getMessage());
            return false;
        }
    }

    /** Lệnh tay của nhân viên (dừng, khởi động lại, kiểm tra), bắt buộc lý do. */
    @Transactional
    public DeviceCommand staffMachineCommand(UUID machineId, String type, String rawReason) {
        String reason = Reasons.require(rawReason);
        if (!STAFF_MACHINE_COMMANDS.contains(type)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Lệnh không hợp lệ: " + type);
        }
        Target target = machineTarget(machineId);
        audit.user("MACHINE_COMMAND", "machine", machineId.toString(), reason, null, Map.of("command", type));
        return send(target, new Spec(type, Map.of(), DeviceCommand.Source.STAFF, reason, null, null, null));
    }

    /** Gửi lệnh cấu hình mạng (down/netcfg). */
    public void network(String deviceId, String action) {
        hub.send(deviceId, DeviceFrame.NETWORK, mapper.writeValueAsString(Map.of("action", action)));
    }

    /** Lệnh đã gửi mà không thấy trả lời sau 1 phút: TIMEOUT. */
    @Transactional
    public int timeoutStale() {
        return commands.timeoutOlderThan(clock.instant().minusSeconds(60));
    }
}
