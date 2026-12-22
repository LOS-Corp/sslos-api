package com.laundry.assisted;

import com.laundry.device.DeviceEvents;
import com.laundry.locker.Locker;
import com.laundry.locker.LockerCompartment;
import com.laundry.locker.LockerCompartmentRepository;
import com.laundry.locker.LockerRepository;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationRepository;
import com.laundry.notification.NotificationService;
import com.laundry.order.Order;
import com.laundry.order.OrderEventLog;
import com.laundry.order.OrderRepository;
import com.laundry.security.Role;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * KT-13: bo tủ báo cửa ngăn mở quá 60 giây (DOOR_TIMEOUT_ALERT {compartment}). Báo nhân viên ra đóng cửa; ngăn đang thuộc
 * một đơn thì ghi thêm vào đơn đó, để tra khi khách báo mất đồ.
 */
@Component
@RequiredArgsConstructor
public class LockerDoorAlert {

    /** Mỗi ngăn báo nhiều nhất một lần trong khoảng này (cửa mở / đóng chập chờn). */
    static final Duration REPEAT_AFTER = Duration.ofMinutes(10);

    private final LockerRepository lockers;
    private final LockerCompartmentRepository compartments;
    private final LockerAssignmentRepository assignments;
    private final OrderRepository orders;
    private final NotificationRepository sent;
    private final NotificationService notifications;
    private final OrderEventLog events;
    private final Clock clock;

    @EventListener
    @Transactional
    public void onEvent(DeviceEvents.Event e) {
        if (e.getLockerId() == null || !"DOOR_TIMEOUT_ALERT".equals(e.getType())) return;
        int no = e.getBody().path("compartment").asInt(0);
        Optional<Locker> locker = lockers.findById(e.getLockerId());
        Optional<LockerCompartment> compartment = compartments.findByLockerIdAndCompartmentNo(e.getLockerId(), no);
        if (!locker.isPresent() || !compartment.isPresent()) return;
        Instant now = clock.instant();
        String key = "locker-door:" + compartment.get().getId() + ":";
        if (sent.existsByTypeAndDedupeKeyStartingWithAndScheduledAtAfter(Notification.Type.LOCKER_DOOR_OPEN, key,
                now.minus(REPEAT_AFTER))) return;
        String code = locker.get().getCode();
        Optional<LockerAssignment> held = assignments.findFirstByCompartmentIdAndActiveTrue(compartment.get().getId());
        String body = "Ra kiểm tra và đóng cửa ngăn.";
        if (held.isPresent()) {
            Optional<Order> o = orders.findById(held.get().getOrderId());
            if (o.isPresent()) body = "Ngăn đang dùng cho đơn " + o.get().getCode() + ". " + body;
            events.device(held.get().getOrderId(), "LOCKER_DOOR_LEFT_OPEN", e.getDeviceId(),
                    Map.of("compartment", code + "-" + no));
        }
        notifications.notifyRole(Set.of(Role.STAFF), Notification.Type.LOCKER_DOOR_OPEN,
                "Ngăn " + no + " tủ " + code + " mở quá 1 phút", body, "/lockers",
                held.isPresent() ? NotificationService.HIGH : NotificationService.MEDIUM, key + now.getEpochSecond());
    }
}
