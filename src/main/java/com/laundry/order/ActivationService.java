package com.laundry.order;

import com.laundry.device.DeviceCommand;
import com.laundry.device.DeviceCommandService;
import com.laundry.device.link.MqttProperties;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.notification.NotificationService;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Kích hoạt máy cho một chặng (§8): gửi AUTHORIZE_START; khách có {@code windowMinutes} phút để bấm START.
 * authorizationId = commandId của lệnh, để START_REQUEST / STARTED lần ngược được về chặng.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ActivationService {

    /**
     * Máy giặt GA25 khi firmware chạy theo thời gian backend gửi (FIRMWARE_PROGRAM=false): vắt 2 phút, quay 6 s nghỉ 12 s
     * (nghỉ đủ để lồng dừng hẳn trước khi đảo chiều). Firmware wifi-6.3.0 mặc định tự chạy chương trình 3 phút của nó.
     */
    static final int SPIN_SECONDS = 120, DRUM_RUN_SECONDS = 6, DRUM_PAUSE_SECONDS = 12;

    private final DeviceCommandService commands;
    private final MachineRepository machines;
    private final BookingSupport support;
    private final OrderEventLog events;
    private final NotificationService notifications;
    private final MqttProperties mqtt;
    private final Clock clock;

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Result {
        private final boolean ok;
        private final String machineCode;
        private final Instant expiresAt;
        private final String problem;

        public Result(boolean ok, String machineCode, Instant expiresAt, String problem) {
            this.ok = ok;
            this.machineCode = machineCode;
            this.expiresAt = expiresAt;
            this.problem = problem;
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Result activate(Order order, OrderLeg leg, DeviceCommand.Source source, UUID kioskId, String reason,
                           int windowMinutes) {
        Instant now = clock.instant();
        Machine m = machines.findById(leg.getMachineId()).get();
        if (m.getAdminStatus() != Machine.AdminStatus.ACTIVE) {
            return new Result(false, m.getCode(), null, "Máy " + m.getCode() + " đang " + m.getAdminStatus());
        }
        if (!m.inService()) {
            return new Result(false, m.getCode(), null, "Máy " + m.getCode() + " chưa được đưa vào hoạt động lại ("
                    + m.getDeploymentStatus() + ")");
        }
        if (m.drumBlocked()) {
            return new Result(false, m.getCode(), null, "Lồng máy " + m.getCode() + " còn đồ của khách trước, chờ nhân viên cất");
        }
        // Máy rảnh trước giờ giữ (máy sấy của giặt + sấy, máy được đổi): kéo đầu khoảng giữ về hiện tại, không kéo dài lượt.
        if (now.isBefore(support.reservation(leg).getStartsAt())
                && !support.tryResize(leg, now, support.reservation(leg).getEndsAt())) {
            return new Result(false, m.getCode(), null, "Máy " + m.getCode() + " đang bận");
        }
        String problem = authorize(order, leg, m, windowMinutes * 60L, source, kioskId, reason);
        if (problem != null) return new Result(false, m.getCode(), null, problem);

        Instant expires = now.plusSeconds(windowMinutes * 60L);
        leg.setStatus(OrderLeg.Status.ACTIVATED);
        leg.setActivatedAt(now);
        leg.setActivationExpiresAt(expires);
        leg.setActivationCount(leg.getActivationCount() + 1);
        Order.Status before = order.getStatus();
        if (order.getStatus() == Order.Status.CONFIRMED) order.setStatus(Order.Status.IN_PROGRESS);
        if (order.getCheckedInAt() == null) {
            order.setCheckedInAt(now);
            notifications.checkedIn(order, m.getCode(), expires);
        }
        notifications.cancelReminders(order.getId());
        events.record(order.getId(), "LEG_ACTIVATED", before, order.getStatus(),
                Map.of("legNo", leg.getLegNo(), "machine", m.getCode(), "expiresAt", expires.toString(),
                        "source", source.name(), "count", leg.getActivationCount()));
        return new Result(true, m.getCode(), expires, null);
    }

    /**
     * Khách quét lại khi lượt đang mở: bo có thể đã mất quyền START (khởi động lại, rớt mạng) mà không báo. Thu quyền cũ rồi
     * mở lại với đúng thời gian còn lại; bo không nhận quyền mới khi quyền cũ còn hạn (UAT G25).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Result reopen(Order order, OrderLeg leg, DeviceCommand.Source source, UUID kioskId, String reason) {
        Instant now = clock.instant();
        Machine m = machines.findById(leg.getMachineId()).get();
        long seconds = java.time.Duration.between(now, leg.getActivationExpiresAt()).toSeconds();
        // Vừa mở xong (quét hai lần liền nhau): bo đang giữ quyền, không gửi lại.
        boolean justOpened = leg.getActivatedAt() != null && leg.getActivatedAt().isAfter(now.minusSeconds(10));
        if (seconds < 1 || justOpened) return new Result(true, m.getCode(), leg.getActivationExpiresAt(), null);
        revoke(leg, "Mở lại");
        String problem = authorize(order, leg, m, seconds, source, kioskId, reason);
        if (problem != null) return new Result(false, m.getCode(), null, problem);
        leg.setActivatedAt(now);
        return new Result(true, m.getCode(), leg.getActivationExpiresAt(), null);
    }

    /** Gửi AUTHORIZE_START; trả về lý do khi không gửi được, null khi đã gửi. */
    private String authorize(Order order, OrderLeg leg, Machine m, long seconds, DeviceCommand.Source source, UUID kioskId,
                             String reason) {
        UUID authorizationId = UUID.randomUUID();
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("authorizationId", authorizationId.toString());
        fields.put("bookingId", order.getId().toString());
        fields.put("expiresInSeconds", seconds);
        int cycleSeconds = (leg.getCycleMinutes() + leg.getExtraMinutes()) * 60;
        if (m.getMachineType() == Machine.Type.DRYER) {
            fields.put("cycleSeconds", cycleSeconds);
        } else {
            int spin = Math.min(SPIN_SECONDS, Math.max(0, cycleSeconds - 60));
            fields.put("program", Map.of("code", "WASH_STD", "washSeconds", Math.max(60, cycleSeconds - spin),
                    "spinSeconds", spin, "drumRunSeconds", DRUM_RUN_SECONDS, "drumPauseSeconds", DRUM_PAUSE_SECONDS,
                    "timeDivisor", mqtt.effectiveTimeDivisor()));
        }
        DeviceCommandService.Target target;
        try {
            target = commands.machineTarget(m.getId());
        } catch (RuntimeException e) {
            return "Máy " + m.getCode() + " chưa gắn bo mạch";
        }
        boolean sent = commands.trySend(target, new DeviceCommandService.Spec(authorizationId, "AUTHORIZE_START", fields,
                source, reason, leg.getId(), null, kioskId));
        return sent ? null : "Máy " + m.getCode() + " đang mất kết nối";
    }

    /**
     * Thu hồi quyền bấm START của chặng trên máy đang gán (gọi trước khi đổi máy). Phải gửi đúng mã quyền: bo bỏ qua mã
     * khác, và còn quyền cũ thì bo từ chối khách sau (UAT G24).
     */
    public void revoke(OrderLeg leg, String reason) {
        try {
            DeviceCommand last = commands.lastAuthorization(leg.getId());
            if (last == null) return;
            DeviceCommandService.Target target = commands.machineTarget(leg.getMachineId());
            if (!target.getDeviceId().equals(last.getDeviceId())) return;
            commands.trySend(target, DeviceCommandService.Spec.system("REVOKE_START",
                    Map.of("authorizationId", last.getId().toString(), "reason", reason)));
        } catch (RuntimeException e) {
            log.debug("revoke on {} skipped: {}", leg.getMachineId(), e.getMessage());
        }
    }
}
