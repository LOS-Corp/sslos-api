package com.laundry.realtime;

import com.laundry.common.AfterCommit;
import com.laundry.device.DeviceEvents;
import com.laundry.locker.Locker;
import com.laundry.locker.LockerRepository;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineAvailabilityChanged;
import com.laundry.machine.MachineRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Đẩy tin "máy / tủ vừa đổi" lên {@code /topic/machines} và {@code /topic/lockers} sau khi transaction commit:
 * {@code {machineCode | lockerCode, machineId | lockerId, changed: true, reason, at}}. Web nhận tin thì đọc lại REST.
 * <ul>
 *   <li>Nguồn: bo báo (status, event, auth, kết nối), máy đổi trạng thái quản trị, và các module nghiệp vụ báo qua
 *       {@link #orderChanged}, {@link #machineChanged}, {@link #lockerChanged}, {@link #compartmentChanged}
 *       (giữ chỗ, hủy lượt, đổi máy, bảo trì, giữ / nhả ngăn tủ...).</li>
 *   <li>Trong một transaction, mỗi máy / tủ / đơn chỉ thành một tin.</li>
 *   <li>Bản trạng thái định kỳ (telemetry, heartbeat) của cùng một máy / tủ chỉ đẩy tối đa mỗi {@link #SNAPSHOT_GAP_MS}.</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class RealtimePublisher {

    static final long SNAPSHOT_GAP_MS = 3_000;
    /** Khóa tài nguyên transaction: các tin đã hẹn gửi trong transaction hiện tại. */
    private static final Object PENDING = new Object();

    private final SimpMessagingTemplate broker;
    private final MachineRepository machines;
    private final LockerRepository lockers;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Map<UUID, Long> lastSnapshot = new ConcurrentHashMap<>();

    // ==================================================================================
    // Bo mạch
    // ==================================================================================

    @EventListener
    public void onSnapshot(DeviceEvents.Snapshot e) {
        boolean periodic = !"status".equals(e.getChannel());
        if (e.getMachineId() != null) machine(e.getMachineId(), e.getChannel(), periodic);
        if (e.getLockerId() != null) locker(e.getLockerId(), e.getChannel(), periodic);
    }

    @EventListener
    public void onEvent(DeviceEvents.Event e) {
        if (e.getMachineId() != null) machine(e.getMachineId(), e.getType(), false);
        if (e.getLockerId() != null) locker(e.getLockerId(), e.getType(), false);
    }

    @EventListener
    public void onAuth(DeviceEvents.Auth e) {
        if (e.getMachineId() != null) machine(e.getMachineId(), e.getType(), false);
        if (e.getLockerId() != null) locker(e.getLockerId(), e.getType(), false);
    }

    @EventListener
    public void onConnectivity(DeviceEvents.Connectivity e) {
        String reason = e.isOnline() ? "ONLINE" : "OFFLINE";
        if (e.getMachineId() != null) machine(e.getMachineId(), reason, false);
        if (e.getLockerId() != null) locker(e.getLockerId(), reason, false);
    }

    @EventListener
    public void onAvailability(MachineAvailabilityChanged e) {
        machine(e.getMachineId(), e.isAvailable() ? "AVAILABLE" : "UNAVAILABLE", false);
    }

    // ==================================================================================
    // Module nghiệp vụ
    // ==================================================================================

    /** Một máy đổi trạng thái hiển thị mà không qua bo (giữ chỗ, nhả chỗ, đổi máy, bảo trì...). */
    public void machineChanged(UUID machineId, String reason) {
        machine(machineId, reason, false);
    }

    /** Một tủ đổi (giữ / nhả ngăn cho đơn giặt hộ...). */
    public void lockerChanged(UUID lockerId, String reason) {
        locker(lockerId, reason, false);
    }

    /** Một ngăn tủ đổi: báo cho tủ chứa ngăn đó. */
    public void compartmentChanged(UUID compartmentId, String reason) {
        if (compartmentId == null) return;
        List<UUID> ids = jdbc.queryForList("select locker_id from locker_compartments where id = ?", UUID.class,
                compartmentId);
        if (!ids.isEmpty()) locker(ids.get(0), reason, false);
    }

    /**
     * Đơn đổi trạng thái (giữ chỗ, xác nhận, hủy, hết hạn, không đến, đổi giờ, kích hoạt, chạy, xong...): sau khi commit,
     * báo mọi máy của các chặng và mọi tủ mà đơn đang / từng giữ ngăn.
     */
    public void orderChanged(UUID orderId, String reason) {
        if (orderId == null || !once("order:" + orderId)) return;
        AfterCommit.run(new Runnable() {
            @Override
            public void run() {
                publishOrder(orderId, reason);
            }
        });
    }

    /**
     * Có tin mới trong hộp thông báo của nhân viên / chủ cửa hàng / quản trị viên: sau khi commit đẩy {@code {type, at}} lên
     * {@code /topic/staff-inbox}; web đọc lại số chưa đọc. Trong một transaction mỗi loại tin chỉ thành một tin.
     */
    public void staffInbox(String type) {
        if (!once("staff-inbox:" + type)) return;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", type);
        body.put("at", Instant.now(clock).toString());
        AfterCommit.run(new Runnable() {
            @Override
            public void run() {
                deliver(RealtimeConfig.STAFF_INBOX, body);
            }
        });
    }

    /** Gửi tin của một đơn cùng mọi máy / tủ liên quan; chạy sau khi transaction commit. */
    private void publishOrder(UUID orderId, String reason) {
        try {
            // Đã commit: gửi thẳng (đăng ký thêm việc "sau commit" lúc này sẽ không bao giờ chạy).
            Map<String, Object> order = body(reason);
            order.put("orderId", orderId.toString());
            deliver(RealtimeConfig.ORDERS + "/" + orderId, order);
            for (UUID id : jdbc.queryForList("select distinct machine_id from order_legs where order_id = ?",
                    UUID.class, orderId)) {
                Map<String, Object> body = machineBody(id, reason);
                if (body != null) deliver(RealtimeConfig.MACHINES, body);
            }
            for (UUID id : jdbc.queryForList("select distinct c.locker_id from locker_assignments a "
                    + "join locker_compartments c on c.id = a.compartment_id where a.order_id = ?", UUID.class, orderId)) {
                Map<String, Object> body = lockerBody(id, reason);
                if (body != null) deliver(RealtimeConfig.LOCKERS, body);
            }
        } catch (RuntimeException ex) {
            log.debug("[REALTIME] order {} not published: {}", orderId, ex.getMessage());
        }
    }

    // ==================================================================================
    // Nội bộ
    // ==================================================================================

    private void machine(UUID id, String reason, boolean periodic) {
        if (id == null || throttled(id, periodic)) return;
        Map<String, Object> body = machineBody(id, reason);
        if (body != null) send(RealtimeConfig.MACHINES, id, body);
    }

    private void locker(UUID id, String reason, boolean periodic) {
        if (id == null || throttled(id, periodic)) return;
        Map<String, Object> body = lockerBody(id, reason);
        if (body != null) send(RealtimeConfig.LOCKERS, id, body);
    }

    private Map<String, Object> machineBody(UUID id, String reason) {
        Optional<Machine> found = machines.findById(id);
        String code = found.isPresent() ? found.get().getCode() : null;
        if (code == null) return null;
        Map<String, Object> body = body(reason);
        body.put("machineId", id.toString());
        body.put("machineCode", code);
        return body;
    }

    private Map<String, Object> lockerBody(UUID id, String reason) {
        Optional<Locker> found = lockers.findById(id);
        String code = found.isPresent() ? found.get().getCode() : null;
        if (code == null) return null;
        Map<String, Object> body = body(reason);
        body.put("lockerId", id.toString());
        body.put("lockerCode", code);
        return body;
    }

    private boolean throttled(UUID id, boolean periodic) {
        long now = clock.millis();
        if (!periodic) {
            lastSnapshot.put(id, now);
            return false;
        }
        Long last = lastSnapshot.get(id);
        if (last != null && now - last < SNAPSHOT_GAP_MS) return true;
        lastSnapshot.put(id, now);
        return false;
    }

    private Map<String, Object> body(String reason) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("changed", true);
        body.put("reason", reason == null ? "" : reason);
        body.put("at", Instant.now(clock).toString());
        return body;
    }

    /**
     * true nếu {@code key} chưa hẹn gửi trong transaction hiện tại (không có transaction thì luôn true): nhiều thay đổi
     * cùng một máy / tủ / đơn trong một transaction chỉ thành một tin.
     */
    @SuppressWarnings("unchecked")
    private static boolean once(String key) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return true;
        Set<String> pending = (Set<String>) TransactionSynchronizationManager.getResource(PENDING);
        if (pending == null) {
            pending = new HashSet<>();
            TransactionSynchronizationManager.bindResource(PENDING, pending);
            AfterCommit.cleanup(new Runnable() {
                @Override
                public void run() {
                    TransactionSynchronizationManager.unbindResourceIfPossible(PENDING);
                }
            });
        }
        return pending.add(key);
    }

    private void send(String topic, UUID id, Map<String, Object> body) {
        if (!once(topic + ":" + id)) return;
        AfterCommit.run(new Runnable() {
            @Override
            public void run() {
                deliver(topic, body);
            }
        });
    }

    private void deliver(String topic, Map<String, Object> body) {
        try {
            broker.convertAndSend(topic, (Object) body);
        } catch (RuntimeException ex) {
            log.debug("[REALTIME] {} not sent: {}", topic, ex.getMessage());
        }
    }
}
