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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** KT-13: cửa ngăn mở quá 60 giây thì nhân viên được báo, mỗi ngăn nhiều nhất một lần trong 10 phút. */
class LockerDoorAlertTest {
    private static final Instant NOW = Instant.parse("2026-12-22T03:00:00Z");

    private final LockerRepository lockers = mock(LockerRepository.class);
    private final LockerCompartmentRepository compartments = mock(LockerCompartmentRepository.class);
    private final LockerAssignmentRepository assignments = mock(LockerAssignmentRepository.class);
    private final OrderRepository orders = mock(OrderRepository.class);
    private final NotificationRepository sent = mock(NotificationRepository.class);
    private final NotificationService notifications = mock(NotificationService.class);
    private final OrderEventLog events = mock(OrderEventLog.class);
    private final LockerDoorAlert alert = new LockerDoorAlert(lockers, compartments, assignments, orders, sent, notifications,
            events, Clock.fixed(NOW, ZoneOffset.UTC));
    private final Locker locker = new Locker();
    private final LockerCompartment compartment = new LockerCompartment();

    @BeforeEach
    void setUp() {
        locker.setCode("L1");
        when(lockers.findById(locker.getId())).thenReturn(Optional.of(locker));
        when(compartments.findByLockerIdAndCompartmentNo(locker.getId(), 3)).thenReturn(Optional.of(compartment));
        when(assignments.findFirstByCompartmentIdAndActiveTrue(any())).thenReturn(Optional.empty());
    }

    private void doorEvent(UUID lockerId, String type, int no) {
        alert.onEvent(new DeviceEvents.Event("ESP-TU", null, lockerId, type,
                JsonMapper.builder().build().readTree("{\"compartment\":" + no + "}")));
    }

    @Test
    void staffAreToldOnceInTenMinutes() {
        String prefix = "locker-door:" + compartment.getId() + ":";
        when(sent.existsByTypeAndDedupeKeyStartingWithAndScheduledAtAfter(Notification.Type.LOCKER_DOOR_OPEN, prefix,
                NOW.minus(LockerDoorAlert.REPEAT_AFTER))).thenReturn(false, true);
        doorEvent(locker.getId(), "DOOR_TIMEOUT_ALERT", 3);
        doorEvent(locker.getId(), "DOOR_TIMEOUT_ALERT", 3);
        verify(notifications, times(1)).notifyRole(Set.of(Role.STAFF), Notification.Type.LOCKER_DOOR_OPEN,
                "Ngăn 3 tủ L1 mở quá 1 phút", "Ra kiểm tra và đóng cửa ngăn.", "/lockers", NotificationService.MEDIUM,
                prefix + NOW.getEpochSecond());
        verifyNoInteractions(events);
    }

    @Test
    void aCompartmentInUseIsUrgentAndNotedOnTheOrder() {
        Order o = new Order();
        o.setCode("K6GY94");
        LockerAssignment a = new LockerAssignment();
        a.setOrderId(o.getId());
        when(assignments.findFirstByCompartmentIdAndActiveTrue(compartment.getId())).thenReturn(Optional.of(a));
        when(orders.findById(o.getId())).thenReturn(Optional.of(o));
        doorEvent(locker.getId(), "DOOR_TIMEOUT_ALERT", 3);
        verify(events).device(o.getId(), "LOCKER_DOOR_LEFT_OPEN", "ESP-TU", Map.of("compartment", "L1-3"));
        verify(notifications).notifyRole(any(), any(), any(), eq("Ngăn đang dùng cho đơn K6GY94. Ra kiểm tra và đóng cửa ngăn."),
                any(), eq(NotificationService.HIGH), any());
    }

    @Test
    void otherEventsAndUnknownCompartmentsAreIgnored() {
        doorEvent(locker.getId(), "DOOR_OPENED", 3);
        doorEvent(locker.getId(), "DOOR_TIMEOUT_ALERT", 9);
        doorEvent(null, "DOOR_TIMEOUT_ALERT", 3);
        verifyNoInteractions(notifications, events);
    }
}
