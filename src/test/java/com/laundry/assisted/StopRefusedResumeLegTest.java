package com.laundry.assisted;

import com.laundry.device.Device;
import com.laundry.device.DeviceCommand;
import com.laundry.device.DeviceCommandRepository;
import com.laundry.device.DeviceEvents;
import com.laundry.device.DeviceRepository;
import com.laundry.machine.MachineRepository;
import com.laundry.machine.MachineReservation;
import com.laundry.machine.MachineReservationRepository;
import com.laundry.notification.NotificationService;
import com.laundry.order.BookingSupport;
import com.laundry.order.Order;
import com.laundry.order.OrderEventLog;
import com.laundry.order.OrderLeg;
import com.laundry.order.OrderLegRepository;
import com.laundry.order.OrderPolicy;
import com.laundry.order.OrderRepository;
import com.laundry.realtime.RealtimePublisher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** SC-26: lượt trở lại "đang chạy" sau lệnh STOP bị từ chối / thất lạc thì máy phải được giữ tới lúc lượt xong thật. */
class StopRefusedResumeLegTest {
    private static final Instant NOW = Instant.parse("2026-12-22T03:00:00Z");
    /** Lấy đồ 10 phút, dọn 5 phút. */
    private static final OrderPolicy POLICY = new OrderPolicy(15, 3, 10, 5, 10, 10, 50, 1000, 60, 60);

    private final DeviceCommandRepository commands = mock(DeviceCommandRepository.class);
    private final DeviceRepository devices = mock(DeviceRepository.class);
    private final MachineReservationRepository reservations = mock(MachineReservationRepository.class);
    private final OrderRepository orders = mock(OrderRepository.class);
    private final OrderLegRepository legs = mock(OrderLegRepository.class);
    private final BookingSupport support = mock(BookingSupport.class);
    private final OrderEventLog events = mock(OrderEventLog.class);
    private final NotificationService notifications = mock(NotificationService.class);
    private final StopRefusedListener listener = new StopRefusedListener(commands, devices, mock(MachineRepository.class),
            reservations, orders, legs, mock(LaundryMachineRunRepository.class), support, events, notifications,
            mock(RealtimePublisher.class), mock(JdbcTemplate.class), Clock.fixed(NOW, ZoneOffset.UTC));

    private final UUID machineId = UUID.randomUUID();
    private final Order order = new Order();
    private final OrderLeg leg = new OrderLeg();
    private final DeviceCommand stop = new DeviceCommand();
    private final MachineReservation held = slot(NOW.minusSeconds(600), minutes(15));
    /** Khoảng của khách sau; null = không có. */
    private MachineReservation next;

    private static Instant minutes(long m) {
        return NOW.plusSeconds(m * 60);
    }

    private MachineReservation slot(Instant from, Instant to) {
        MachineReservation r = new MachineReservation();
        r.setId(UUID.randomUUID());
        r.setMachineId(machineId);
        r.setStartsAt(from);
        r.setEndsAt(to);
        return r;
    }

    @BeforeEach
    void setUp() {
        order.setId(UUID.randomUUID());
        order.setStatus(Order.Status.IN_PROGRESS);
        leg.setId(UUID.randomUUID());
        leg.setOrderId(order.getId());
        leg.setLegNo(1);
        leg.setMachineId(machineId);
        leg.setStatus(OrderLeg.Status.AWAITING_UNLOAD);
        leg.setStartedAt(minutes(-5));
        leg.setCycleMinutes(40);
        leg.setExtraMinutes(10);
        leg.setExpectedEndAt(minutes(45));
        leg.setFinishedAt(NOW);
        stop.setDeviceId("ESP-1");
        stop.setCommandType("STOP");
        stop.setOrderLegId(leg.getId());
        stop.setSource(DeviceCommand.Source.STAFF);
        Device board = new Device();
        board.setMachineId(machineId);
        when(commands.findById(stop.getId())).thenReturn(Optional.of(stop));
        when(devices.findById("ESP-1")).thenReturn(Optional.of(board));
        when(orders.lock(order.getId())).thenReturn(Optional.of(order));
        when(legs.findById(leg.getId())).thenReturn(Optional.of(leg));
        when(legs.lock(leg.getId())).thenReturn(Optional.of(leg));
        when(support.policy(order)).thenReturn(POLICY);
        when(support.reservation(leg)).thenReturn(held);
        when(reservations.overlapping(eq(machineId), any(Instant.class), any(Instant.class))).thenAnswer(inv ->
                next != null && next.getStartsAt().isBefore(inv.getArgument(2)) ? List.of(held, next) : List.of(held));
        when(support.tryResize(eq(leg), any(), any())).thenAnswer(inv -> {
            Instant end = inv.getArgument(2);
            if (next != null && next.getStartsAt().isBefore(end)) return false;
            held.setEndsAt(end);
            return true;
        });
    }

    private void refused() {
        listener.onAck(new DeviceEvents.CommandAck("ESP-1", stop.getId(), "STOP", false, "STOP_AT_MACHINE"));
        assertThat(leg.getStatus()).isEqualTo(OrderLeg.Status.RUNNING);
        assertThat(leg.getFinishedAt()).isNull();
    }

    @Test
    void theMachineIsHeldUntilTheCycleEndsPlusUnloadAndCleanup() {
        refused();
        assertThat(held.getEndsAt()).isEqualTo(minutes(-5 + 40 + 10 + 15));
        verify(notifications).cancelUnloadReminders(order.getId());
        verify(events, never()).record(any(), eq("MACHINE_RUNNING_INTO_NEXT_BOOKING"), any(), any(), any());
    }

    /** Chu trình đáng lẽ đã xong: giữ ít nhất từ bây giờ + lấy đồ + dọn. */
    @Test
    void anOverdueCycleIsHeldFromNow() {
        leg.setStartedAt(minutes(-90));
        leg.setExpectedEndAt(minutes(-40));
        held.setEndsAt(minutes(2));
        refused();
        assertThat(held.getEndsAt()).isEqualTo(minutes(15));
    }

    @Test
    void theNextCustomersSlotIsKeptAndStaffAreTold() {
        next = slot(minutes(30), minutes(90));
        refused();
        assertThat(held.getEndsAt()).isEqualTo(minutes(30));
        verify(events).record(eq(order.getId()), eq("MACHINE_RUNNING_INTO_NEXT_BOOKING"), any(), any(), any());
    }

    /** Khách sau sát ngay sau khoảng đã rút: không kéo dài được, cũng không rút thêm, không ném lỗi. */
    @Test
    void aSlotRightBehindLeavesTheHoldAsItIs() {
        next = slot(minutes(15), minutes(75));
        refused();
        assertThat(held.getEndsAt()).isEqualTo(minutes(15));
        verify(events).record(eq(order.getId()), eq("MACHINE_RUNNING_INTO_NEXT_BOOKING"), any(), any(), any());
    }
}
