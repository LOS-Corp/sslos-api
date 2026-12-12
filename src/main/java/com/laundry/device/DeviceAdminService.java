package com.laundry.device;

import com.laundry.audit.AuditService;
import com.laundry.common.AfterCommit;
import com.laundry.common.Reasons;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.link.DeviceLinkHub;
import com.laundry.device.link.DeviceNotConnectedException;
import com.laundry.locker.Locker;
import com.laundry.locker.LockerRepository;
import com.laundry.machine.EquipmentUsage;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineAvailabilityChanged;
import com.laundry.machine.MachineRepository;
import com.laundry.security.Actor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Quản trị thiết bị (§2 Quản trị hệ thống): duyệt khóa, gắn vào máy/tủ, gỡ, thu hồi, xóa. */
@Service
@RequiredArgsConstructor
public class DeviceAdminService {

    private final DeviceRepository devices;
    private final MachineRepository machines;
    private final LockerRepository lockers;
    private final EquipmentUsage usage;
    private final MqttAccountService accounts;
    private final DeviceCommandRepository commandRepository;
    private final DeviceLinkHub hub;
    private final AuditService audit;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class DeviceView {
        private final String id;
        private final Device.Type type;
        private final Device.LinkState linkState;
        private final String keyFingerprint;
        private final String firmwareVersion;
        private final UUID machineId;
        private final String machineCode;
        private final UUID lockerId;
        private final String lockerCode;
        private final boolean online;
        private final boolean connected;
        /** Lần đầu bo chào máy chủ (devices.created_at); duyệt hay thu hồi không đổi mốc này. */
        private final Instant firstSeenAt;
        private final Instant lastSeenAt;
        private final String lastIp;
        private final Integer lastRssi;
        private final Instant approvedAt;
        private final Instant revokedAt;
        private final String revokeReason;

        public DeviceView(String id, Device.Type type, Device.LinkState linkState, String keyFingerprint, String firmwareVersion, UUID machineId, String machineCode, UUID lockerId, String lockerCode, boolean online, boolean connected, Instant firstSeenAt, Instant lastSeenAt, String lastIp, Integer lastRssi, Instant approvedAt, Instant revokedAt, String revokeReason) {
            this.id = id;
            this.type = type;
            this.linkState = linkState;
            this.keyFingerprint = keyFingerprint;
            this.firmwareVersion = firmwareVersion;
            this.machineId = machineId;
            this.machineCode = machineCode;
            this.lockerId = lockerId;
            this.lockerCode = lockerCode;
            this.online = online;
            this.connected = connected;
            this.firstSeenAt = firstSeenAt;
            this.lastSeenAt = lastSeenAt;
            this.lastIp = lastIp;
            this.lastRssi = lastRssi;
            this.approvedAt = approvedAt;
            this.revokedAt = revokedAt;
            this.revokeReason = revokeReason;
        }
    }

    @Transactional(readOnly = true)
    public List<DeviceView> list() {
        List<Device> all = devices.listAll();
        List<DeviceView> result = new ArrayList<>();
        for (Device d : all) {
            result.add(view(d));
        }
        return result;
    }

    @Transactional(readOnly = true)
    public DeviceView get(String id) {
        return view(find(id));
    }

    /** Admin so dấu vân tay trên màn hình bo với {@code fingerprint} rồi mới duyệt. */
    @Transactional
    public DeviceView approve(String id, String fingerprint) {
        Device d = locked(id);
        if (d.getLinkState() != Device.LinkState.PENDING && d.getLinkState() != Device.LinkState.REVOKED) {
            throw new BusinessException(ErrorCode.DEVICE_STATE, "Bo không ở trạng thái chờ duyệt");
        }
        if (fingerprint == null || !fingerprint.trim().equalsIgnoreCase(d.getKeyFingerprint())) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Dấu vân tay không khớp với màn hình bo");
        }
        d.setLinkState(Device.LinkState.VERIFIED);
        d.setApprovedBy(Actor.userId());
        d.setApprovedAt(clock.instant());
        d.setRevokedAt(null);
        d.setRevokeReason(null);
        audit.user("DEVICE_APPROVED", "device", id, "Duyệt khóa " + d.getKeyFingerprint(), null,
                Map.of("fingerprint", d.getKeyFingerprint()));
        notifyBoard(id);
        return view(d);
    }

    /** Gắn bo vào máy (WASHER/DRYER đúng loại) hoặc tủ locker. */
    @Transactional
    public DeviceView bind(String id, UUID machineId, UUID lockerId, String reason) {
        if ((machineId == null) == (lockerId == null)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Chọn đúng một máy hoặc một tủ");
        }
        Device d = locked(id);
        if (d.getLinkState() != Device.LinkState.VERIFIED && d.getLinkState() != Device.LinkState.BOUND) {
            throw new BusinessException(ErrorCode.DEVICE_STATE, "Bo cần được duyệt trước khi gắn");
        }
        if (machineId != null) {
            Optional<Machine> foundMachine = machines.findById(machineId);
            if (!foundMachine.isPresent()) {
                throw BusinessException.notFound("máy");
            }
            Machine m = foundMachine.get();
            if (!d.getDeviceType().name().equals(m.getMachineType().name())) {
                throw new BusinessException(ErrorCode.MACHINE_TYPE_MISMATCH, "Bo " + d.getDeviceType() + " không gắn được vào máy "
                        + m.getMachineType());
            }
            Optional<Device> current = devices.findByMachineId(machineId);
            if (current.isPresent()) {
                Device o = current.get();
                if (!o.getId().equals(id)) {
                    throw new BusinessException(ErrorCode.CONFLICT, "Máy " + m.getCode() + " đã gắn bo " + o.getId());
                }
            }
        } else {
            Optional<Locker> foundLocker = lockers.findById(lockerId);
            if (!foundLocker.isPresent()) {
                throw BusinessException.notFound("tủ locker");
            }
            Locker l = foundLocker.get();
            if (d.getDeviceType() != Device.Type.LOCKER) {
                throw new BusinessException(ErrorCode.MACHINE_TYPE_MISMATCH, "Chỉ bo LOCKER gắn được vào tủ");
            }
            Optional<Device> current = devices.findByLockerId(lockerId);
            if (current.isPresent()) {
                Device o = current.get();
                if (!o.getId().equals(id)) {
                    throw new BusinessException(ErrorCode.CONFLICT, "Tủ " + l.getCode() + " đã gắn bo " + o.getId());
                }
            }
        }
        UUID oldMachine = d.getMachineId();
        UUID oldLocker = d.getLockerId();
        if (oldMachine != null && !oldMachine.equals(machineId)) {
            usage.requireNoCustomerOrBooking(oldMachine);
        }
        if (oldLocker != null && !oldLocker.equals(lockerId)) {
            usage.requireLockerEmpty(oldLocker);
        }
        d.setMachineId(machineId);
        d.setLockerId(lockerId);
        d.setLinkState(Device.LinkState.BOUND);
        // Bo mới ở máy này: máy làm lại self-test trước khi đưa vào hoạt động; máy cũ của bo về chưa gán thiết bị.
        if (machineId != null && !machineId.equals(oldMachine)) {
            Optional<Machine> newMachine = machines.findById(machineId);
            if (newMachine.isPresent()) {
                newMachine.get().provisioned();
            }
        }
        if (oldMachine != null && !oldMachine.equals(machineId)) {
            Optional<Machine> previousMachine = machines.findById(oldMachine);
            if (previousMachine.isPresent()) {
                previousMachine.get().unassigned();
            }
        }
        audit.user("DEVICE_BOUND", "device", id, Reasons.require(reason), Map.of("machineId", String.valueOf(oldMachine)),
                Map.of("machineId", String.valueOf(machineId), "lockerId", String.valueOf(lockerId)));
        if (oldMachine != null && !oldMachine.equals(machineId)) {
            events.publishEvent(new MachineAvailabilityChanged(oldMachine, false, "Gỡ bo mạch"));
        }
        notifyBoard(id);
        return view(d);
    }

    @Transactional
    public DeviceView unbind(String id, String reason) {
        Device d = locked(id);
        if (d.getLinkState() != Device.LinkState.BOUND) throw new BusinessException(ErrorCode.DEVICE_STATE, "Bo chưa gắn");
        UUID machineId = d.getMachineId();
        if (machineId != null) {
            usage.requireNoCustomerOrBooking(machineId);
        }
        if (d.getLockerId() != null) {
            usage.requireLockerEmpty(d.getLockerId());
        }
        d.setMachineId(null);
        d.setLockerId(null);
        d.setLinkState(Device.LinkState.VERIFIED);
        if (machineId != null) {
            unassignMachine(machineId);
        }
        audit.user("DEVICE_UNBOUND", "device", id, Reasons.require(reason), Map.of("machineId", String.valueOf(machineId)), null);
        if (machineId != null) events.publishEvent(new MachineAvailabilityChanged(machineId, false, "Gỡ bo mạch"));
        notifyBoard(id);
        return view(d);
    }

    /**
     * Thay thiết bị (máy thật) đang đứng ở một máy/tủ trong hệ thống bằng thiết bị dự phòng, trong một giao dịch:
     * máy trong hệ thống giữ nguyên mã, QR, giá, lịch đặt và không bị đánh dấu ngừng phục vụ; thiết bị cũ về trạng thái
     * đã duyệt, chưa gắn (đem đi bảo hành, sửa). Từ chối khi máy đang có khách hoặc đang chạy giặt
     * hộ, kẻo lượt đó không còn ai báo kết thúc; đơn đã đặt thì giữ nguyên, thiết bị mới phục vụ tiếp.
     */
    @Transactional
    public DeviceView replace(String oldId, String newId, String rawReason) {
        String reason = Reasons.require(rawReason);
        if (oldId.equals(newId)) throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Chọn thiết bị dự phòng khác thiết bị đang gắn");
        // Khóa theo thứ tự cố định để hai yêu cầu thay chéo nhau không deadlock.
        Device first = locked(oldId.compareTo(newId) < 0 ? oldId : newId);
        Device second = locked(oldId.compareTo(newId) < 0 ? newId : oldId);
        Device old = first.getId().equals(oldId) ? first : second;
        Device spare = old == first ? second : first;
        if (old.getLinkState() != Device.LinkState.BOUND) throw new BusinessException(ErrorCode.DEVICE_STATE, "Thiết bị " + oldId + " chưa gắn vào máy/tủ nào");
        if (spare.getLinkState() != Device.LinkState.VERIFIED) {
            throw new BusinessException(ErrorCode.DEVICE_STATE, spare.getLinkState() == Device.LinkState.BOUND
                    ? "Thiết bị dự phòng " + newId + " đang gắn ở chỗ khác; gỡ ra trước"
                    : "Thiết bị dự phòng " + newId + " cần được duyệt trước");
        }
        if (spare.getDeviceType() != old.getDeviceType()) {
            throw new BusinessException(ErrorCode.MACHINE_TYPE_MISMATCH, "Thiết bị " + spare.getDeviceType()
                    + " không thay được cho thiết bị " + old.getDeviceType());
        }
        UUID machineId = old.getMachineId(), lockerId = old.getLockerId();
        if (machineId != null) usage.requireNoCustomer(machineId);
        old.setMachineId(null);
        old.setLockerId(null);
        old.setLinkState(Device.LinkState.VERIFIED);
        devices.saveAndFlush(old); // machine_id/locker_id là UNIQUE: nhả chỗ trước khi thiết bị dự phòng nhận.
        spare.setMachineId(machineId);
        spare.setLockerId(lockerId);
        spare.setLinkState(Device.LinkState.BOUND);
        // Bo mới phải self-test đạt rồi được xác nhận đưa vào hoạt động lại trước khi cho thuê.
        if (machineId != null) {
            Optional<Machine> swappedMachine = machines.findById(machineId);
            if (swappedMachine.isPresent()) {
                swappedMachine.get().deviceSwapped(clock.instant());
            }
        }
        Map<String, String> target = Map.of("machineId", String.valueOf(machineId), "lockerId", String.valueOf(lockerId));
        audit.user("DEVICE_UNBOUND", "device", oldId, reason + " (thay bằng " + newId + ")", target, null);
        audit.user("DEVICE_BOUND", "device", newId, reason + " (thay cho " + oldId + ")", null, target);
        notifyBoard(oldId);
        notifyBoard(newId);
        return view(spare);
    }

    /**
     * Quản trị viên thu hồi (API /api/admin/devices/{id}/revoke): chỉ thiết bị chưa gắn. Quản trị viên không đụng vào máy /
     * tủ, nên thiết bị đang gắn phải được chủ cửa hàng gỡ, thay hoặc hủy liên kết trước.
     */
    @Transactional
    public DeviceView revokeUnbound(String id, String rawReason) {
        Device d = locked(id);
        if (d.getLinkState() == Device.LinkState.BOUND || d.getMachineId() != null || d.getLockerId() != null) {
            throw new BusinessException(ErrorCode.DEVICE_STATE,
                    "Thiết bị đang gắn vào máy / tủ: chủ cửa hàng gỡ hoặc thay thiết bị trước rồi mới thu hồi");
        }
        return revoke(id, rawReason);
    }

    /** Thu hồi: tài khoản broker bị khóa, bo phải được duyệt lại. Hủy liên kết của chủ cửa hàng cũng đi qua đây. */
    @Transactional
    public DeviceView revoke(String id, String rawReason) {
        String reason = Reasons.require(rawReason);
        Device d = locked(id);
        UUID machineId = d.getMachineId();
        d.setMachineId(null);
        d.setLockerId(null);
        d.setLinkState(Device.LinkState.REVOKED);
        if (machineId != null) {
            unassignMachine(machineId);
        }
        d.setRevokedBy(Actor.userId());
        d.setRevokedAt(clock.instant());
        d.setRevokeReason(reason);
        accounts.disable(id);
        audit.user("DEVICE_REVOKED", "device", id, reason, Map.of("machineId", String.valueOf(machineId)), null);
        if (machineId != null) events.publishEvent(new MachineAvailabilityChanged(machineId, false, "Thu hồi bo mạch"));
        notifyBoard(id);
        return view(d);
    }

    /**
     * Cho phép đặt lại Wi-Fi của bo và ghi nhật ký. Bo rời mạng để cài lại nên không làm khi máy đang có khách, đang chạy
     * giặt hộ, còn đơn đã đặt, hoặc tủ còn ngăn đang giữ đồ.
     */
    @Transactional
    public void networkReset(String id, String rawReason) {
        String reason = Reasons.require(rawReason);
        Device d = locked(id);
        if (d.getMachineId() != null) usage.requireNoCustomerOrBooking(d.getMachineId());
        if (d.getLockerId() != null) usage.requireLockerEmpty(d.getLockerId());
        if (!hub.isConnected(id)) throw new DeviceNotConnectedException("Thiết bị " + id + " đang mất kết nối");
        audit.user("DEVICE_WIFI_RESET", "device", id, reason, null, null);
    }

    /** Xóa hẳn bo chưa gắn (ví dụ sau khi reset nhà máy, bo có khóa mới): lần đăng ký sau là bo mới, chờ duyệt. */
    @Transactional
    public void forget(String id, String reason) {
        Device d = locked(id);
        if (d.getLinkState() == Device.LinkState.BOUND) throw new BusinessException(ErrorCode.DEVICE_STATE, "Gỡ bo khỏi máy trước");
        audit.user("DEVICE_FORGOTTEN", "device", id, Reasons.require(reason),
                Map.of("fingerprint", d.getKeyFingerprint(), "state", d.getLinkState()), null);
        commandRepository.deleteByDevice(id);
        devices.delete(d);
        notifyBoard(id);
    }

    private void notifyBoard(String id) {
        final String deviceId = id;
        AfterCommit.run(new Runnable() {
            @Override
            public void run() {
                hub.linkChanged(deviceId);
            }
        });
    }

    private void unassignMachine(UUID machineId) {
        Optional<Machine> found = machines.findById(machineId);
        if (found.isPresent()) {
            found.get().unassigned();
        }
    }

    private Device find(String id) {
        Optional<Device> found = devices.findById(id);
        if (!found.isPresent()) {
            throw BusinessException.notFound("thiết bị");
        }
        return found.get();
    }

    private Device locked(String id) {
        Optional<Device> found = devices.lock(id);
        if (!found.isPresent()) {
            throw BusinessException.notFound("thiết bị");
        }
        return found.get();
    }

    private DeviceView view(Device d) {
        String machineCode = null;
        if (d.getMachineId() != null) {
            Optional<Machine> machine = machines.findById(d.getMachineId());
            if (machine.isPresent()) {
                machineCode = machine.get().getCode();
            }
        }
        String lockerCode = null;
        if (d.getLockerId() != null) {
            Optional<Locker> locker = lockers.findById(d.getLockerId());
            if (locker.isPresent()) {
                lockerCode = locker.get().getCode();
            }
        }
        return new DeviceView(d.getId(), d.getDeviceType(), d.getLinkState(), d.getKeyFingerprint(),
                d.getFirmwareVersion(), d.getMachineId(), machineCode, d.getLockerId(), lockerCode, d.isOnline(),
                hub.isConnected(d.getId()), d.getCreatedAt(), d.getLastSeenAt(), d.getLastIp(), d.getLastRssi(), d.getApprovedAt(),
                d.getRevokedAt(), d.getRevokeReason());
    }
}
