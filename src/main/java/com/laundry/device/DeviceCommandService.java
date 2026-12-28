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
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
        Optional<DeviceCommand> found = commands.findById(id);
        if (!found.isPresent()) {
            return null;
        }
        return found.get();
    }

    /** Đã gửi được lệnh STOP cho chặng này sau {@code after}, kể cả khi bo vừa từ chối (khỏi gửi lại dồn dập). */
    public boolean stopSentSince(UUID orderLegId, Instant after) {
        return commands.existsByOrderLegIdAndCommandTypeAndStatusNotAndCreatedAtAfter(orderLegId, "STOP",
                DeviceCommand.Status.FAILED, after)
                || commands.existsByOrderLegIdAndCommandTypeAndAckedAtAfter(orderLegId, "STOP", after);
    }

    /** Lệnh STOP nhân viên gửi tới máy này sau {@code after} mà bo không từ chối; null nếu không có (HT1-14). */
    public DeviceCommand staffStopSince(UUID machineId, Instant after) {
        return devices.findByMachineId(machineId)
                .flatMap(d -> commands.findFirstByDeviceIdAndCommandTypeAndSourceAndStatusNotAndCreatedAtAfterOrderByCreatedAtDesc(
                        d.getId(), "STOP", DeviceCommand.Source.STAFF, DeviceCommand.Status.FAILED, after))
                .orElse(null);
    }

    /** Như {@link #staffStopSince} nhưng tính cả lệnh bo từ chối: nhân viên phải ra dừng tại máy (VN-08). */
    public DeviceCommand staffStopAskedSince(UUID machineId, Instant after) {
        return devices.findByMachineId(machineId)
                .flatMap(d -> commands.staffStops(d.getId(), after, Limit.of(1)).stream().findFirst())
                .orElse(null);
    }

    /** Lệnh mở máy gần nhất của chặng (id lệnh = authorizationId trên bo); null nếu chưa mở lần nào. Lệnh bo không nhận hoặc từ chối thì bo không giữ. */
    public DeviceCommand lastAuthorization(UUID orderLegId) {
        return commands.findFirstByOrderLegIdAndCommandTypeAndStatusNotOrderByCreatedAtDesc(orderLegId, "AUTHORIZE_START",
                DeviceCommand.Status.FAILED).orElse(null);
    }

    public Target machineTarget(UUID machineId) {
        Optional<Machine> foundMachine = machines.findById(machineId);
        if (!foundMachine.isPresent()) {
            throw BusinessException.notFound("máy");
        }
        Machine m = foundMachine.get();
        Optional<Device> foundDevice = devices.findByMachineId(machineId);
        if (!foundDevice.isPresent() || foundDevice.get().getLinkState() != Device.LinkState.BOUND) {
            throw new DeviceNotConnectedException("Máy " + m.getCode() + " chưa gắn bo mạch");
        }
        Device d = foundDevice.get();
        return new Target(d.getId(), m.getCode());
    }

    public Target lockerTarget(UUID lockerId) {
        Optional<Locker> foundLocker = lockers.findById(lockerId);
        if (!foundLocker.isPresent()) {
            throw BusinessException.notFound("tủ locker");
        }
        Locker l = foundLocker.get();
        Optional<Device> foundDevice = devices.findByLockerId(lockerId);
        if (!foundDevice.isPresent() || foundDevice.get().getLinkState() != Device.LinkState.BOUND) {
            throw new DeviceNotConnectedException("Tủ " + l.getCode() + " chưa gắn bo mạch");
        }
        Device d = foundDevice.get();
        return new Target(d.getId(), l.getCode());
    }

    /**
     * Máy coi là mất kết nối để không nhận đặt trước (UAT A1): bo không còn nối và lần cuối thấy bo đã quá {@code grace},
     * hoặc máy chưa gắn bo. Bo vừa rớt trong {@code grace} vẫn tính là còn kết nối để máy không chập chờn trên lịch.
     */
    public Set<UUID> offlineMachines(java.util.Collection<UUID> machineIds, java.time.Duration grace) {
        Set<UUID> offline = new java.util.HashSet<>(machineIds);
        if (offline.isEmpty()) {
            return offline;
        }
        Instant cutoff = clock.instant().minus(grace);
        for (Device d : devices.listAll()) {
            if (d.getMachineId() == null || !offline.contains(d.getMachineId())
                    || d.getLinkState() != Device.LinkState.BOUND) {
                continue;
            }
            Instant seen = d.getLastSeenAt();
            if (hub.isConnected(d.getId()) || (seen != null && seen.isAfter(cutoff))) {
                offline.remove(d.getMachineId());
            }
        }
        return offline;
    }

    /** Kết nối của bo gắn máy: rớt chưa quá {@link #RECONNECT_GRACE} (hoặc backend vừa nối lại broker) thì chờ, chưa coi là mất. */
    public enum Link {
        ONLINE, RECONNECTING, LOST;

        public static boolean down(Link link) {
            return link == RECONNECTING || link == LOST;
        }
    }

    public static final java.time.Duration RECONNECT_GRACE = java.time.Duration.ofMinutes(2);

    public Link link(UUID machineId) {
        return link(devices.findByMachineId(machineId).orElse(null));
    }

    /** Như {@link #link(UUID)} cho nhiều máy: đọc bo một lần. */
    public Map<UUID, Link> links(java.util.Collection<UUID> machineIds) {
        Map<UUID, Link> result = new java.util.HashMap<>();
        if (machineIds.isEmpty()) return result;
        for (UUID id : machineIds) result.put(id, link((Device) null));
        for (Device d : devices.findByMachineIdIn(machineIds)) result.put(d.getMachineId(), link(d));
        return result;
    }

    /** {@code d}: bo gắn máy, null = máy chưa gắn bo. */
    private Link link(Device d) {
        if (d == null || d.getLinkState() != Device.LinkState.BOUND) return Link.LOST;
        if (hub.isConnected(d.getId())) return Link.ONLINE;
        Instant seen = d.getLastSeenAt();
        boolean recent = seen != null && seen.isAfter(clock.instant().minus(RECONNECT_GRACE));
        return recent || hub.settling(RECONNECT_GRACE) ? Link.RECONNECTING : Link.LOST;
    }

    public boolean isOnline(UUID machineId) {
        Optional<Device> found = devices.findByMachineId(machineId);
        if (!found.isPresent()) {
            return false;
        }
        Device d = found.get();
        if (d.getLinkState() != Device.LinkState.BOUND) {
            return false;
        }
        return hub.isConnected(d.getId());
    }

    /** Bo của tủ locker đã gắn và đang kết nối. */
    public boolean isLockerOnline(UUID lockerId) {
        Optional<Device> found = devices.findByLockerId(lockerId);
        if (!found.isPresent()) {
            return false;
        }
        Device d = found.get();
        if (d.getLinkState() != Device.LinkState.BOUND) {
            return false;
        }
        return hub.isConnected(d.getId());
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
        final String deviceId = target.getDeviceId();
        final String commandJson = json;
        final String commandType = spec.getType();
        AfterCommit.run(new Runnable() {
            @Override
            public void run() {
                try {
                    hub.send(deviceId, DeviceFrame.COMMAND, commandJson);
                } catch (DeviceNotConnectedException e) {
                    log.warn("[CMD] {} for {} lost after commit: {}", commandType, deviceId, e.getMessage());
                }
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

    /**
     * Lệnh đã gửi mà không thấy trả lời sau 1 phút: TIMEOUT. Trả về các lệnh STOP thất lạc mà máy có thể vẫn chạy (SC-26);
     * bo đã báo máy không chạy thì chỉ mất tin ack, không tính.
     */
    @Transactional
    public List<DeviceCommand> timeoutStale() {
        Instant before = clock.instant().minusSeconds(60);
        List<DeviceCommand> lostStops = new ArrayList<>();
        for (DeviceCommand c : commands.findByCommandTypeAndStatusAndSentAtBefore("STOP", DeviceCommand.Status.SENT, before)) {
            if (commands.timeout(c.getId()) == 1 && !reportedStopped(c.getDeviceId())) lostStops.add(c);
        }
        commands.timeoutOlderThan(before);
        return lostStops;
    }

    /** Bản trạng thái gần nhất của bo nói rõ máy không chạy. */
    private boolean reportedStopped(String deviceId) {
        Optional<Device> d = devices.findById(deviceId);
        if (!d.isPresent() || d.get().getLastStatus() == null) return false;
        try {
            JsonNode running = mapper.readTree(d.get().getLastStatus()).path("running");
            return running.isBoolean() && !running.asBoolean();
        } catch (JacksonException e) {
            return false;
        }
    }
}
