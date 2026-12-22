package com.laundry.assisted;

import com.laundry.device.Device;
import com.laundry.device.DeviceCommand;
import com.laundry.device.DeviceCommandRepository;
import com.laundry.device.DeviceEvents;
import com.laundry.device.DeviceRepository;
import com.laundry.machine.Machine;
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
import com.laundry.order.Timeline;
import com.laundry.realtime.RealtimePublisher;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Bo lắp thêm trên máy hãng khác không tự tắt được máy: bo từ chối lệnh dừng trong khi hệ thống đã ghi "đã dừng". Máy vẫn
 * quay nên phải giữ ở trạng thái bận (lượt vừa dừng trở lại "đang chạy", máy không bán cho khách khác) và báo nhân viên ra
 * dừng tại máy. Khi máy dừng thật, bo báo về và lượt kết thúc như bình thường.
 */
@Component
@RequiredArgsConstructor
public class StopRefusedListener {

    static final String STOP_AT_MACHINE = "Máy không nhận lệnh dừng từ xa và vẫn đang chạy. Ra dừng trực tiếp tại máy.";
    /** Lượt vừa được đóng cùng lúc gửi lệnh; cũ hơn thì lệnh dừng không phải cho lượt đó. */
    private static final Duration JUST_CLOSED = Duration.ofMinutes(2);
    /** Máy còn quay mà không còn lượt nào mở: giữ từng đoạn ngắn, bo còn từ chối thì giữ tiếp. */
    private static final Duration HOLD = Duration.ofMinutes(5);

    private final DeviceCommandRepository commands;
    private final DeviceRepository devices;
    private final MachineRepository machines;
    private final MachineReservationRepository reservations;
    private final OrderRepository orders;
    private final OrderLegRepository legs;
    private final LaundryMachineRunRepository runs;
    private final BookingSupport support;
    private final OrderEventLog events;
    private final NotificationService notifications;
    private final RealtimePublisher realtime;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    @EventListener
    @Transactional
    public void onAck(DeviceEvents.CommandAck e) {
        if (e.isSuccess() || e.getCommandId() == null || !"STOP".equals(e.getCommand())) return;
        Optional<DeviceCommand> foundCommand = commands.findById(e.getCommandId());
        Optional<Device> device = devices.findById(e.getDeviceId());
        if (!foundCommand.isPresent() || !device.isPresent() || device.get().getMachineId() == null
                || !foundCommand.get().getDeviceId().equals(e.getDeviceId())) return;
        DeviceCommand command = foundCommand.get();
        UUID machineId = device.get().getMachineId();
        // Cùng thứ tự khóa với nơi đặt lịch: lịch, đơn, rồi lượt.
        support.lockSchedule();
        boolean stillRunning = command.getOrderLegId() != null ? resumeLeg(command, machineId) : resumeLaundry(command, machineId);
        if (!stillRunning) hold(machineId);
        realtime.machineChanged(machineId, "STOP_AT_MACHINE");
    }

    /** Lượt của khách: nhân viên dừng lượt (không phải lỗi cửa hàng) thì trở lại đang chạy; lỗi cửa hàng thì khách giữ quyền chạy lại. */
    private boolean resumeLeg(DeviceCommand command, UUID machineId) {
        Optional<OrderLeg> seen = legs.findById(command.getOrderLegId());
        if (!seen.isPresent()) return false;
        Order o = orders.lock(seen.get().getOrderId()).get();
        OrderLeg leg = legs.lock(seen.get().getId()).get();
        if (command.getSource() == DeviceCommand.Source.STAFF) notice(o, machineId);
        if (!leg.getMachineId().equals(machineId)) return false;
        if (leg.getStatus() == OrderLeg.Status.RUNNING) return true;
        if (leg.getStatus() != OrderLeg.Status.AWAITING_UNLOAD || !o.isOpen() || !justClosed(leg.getFinishedAt())) return false;
        leg.setStatus(OrderLeg.Status.RUNNING);
        leg.setFinishedAt(null);
        leg.setInterruptionReason(null);
        notifications.cancelUnloadReminders(o.getId());
        holdWhileRunning(o, leg);
        return true;
    }

    /**
     * Lúc dừng, khoảng giữ máy đã rút về giờ dừng + lấy đồ + dọn; máy còn quay thì giữ lại tới lúc lượt xong thật + lấy đồ +
     * dọn. Khách sau đã đặt chen vào thì giữ tới sát giờ của họ và ghi vào đơn để nhân viên xử lý.
     */
    private void holdWhileRunning(Order o, OrderLeg leg) {
        OrderPolicy p = support.policy(o);
        Instant now = clock.instant();
        Instant wanted = Timeline.endAfterFinish(now, p);
        if (leg.getStartedAt() != null) {
            wanted = later(wanted, Timeline.endAfterStart(leg.getStartedAt(), leg.getCycleMinutes(), leg.getExtraMinutes(), p));
        }
        // Giờ xong bo báo gần nhất, khi muộn hơn giờ tính theo chu trình.
        if (leg.getExpectedEndAt() != null) wanted = later(wanted, Timeline.endAfterFinish(leg.getExpectedEndAt(), p));
        MachineReservation r = support.reservation(leg);
        if (!wanted.isAfter(r.getEndsAt()) || support.tryResize(leg, r.getStartsAt(), wanted)) return;
        Instant end = untilNext(r.getMachineId(), r.getId(), now, wanted);
        if (end != null && end.isAfter(r.getEndsAt())) support.tryResize(leg, r.getStartsAt(), end);
        events.record(o.getId(), "MACHINE_RUNNING_INTO_NEXT_BOOKING", o.getStatus(), o.getStatus(),
                Map.of("legNo", leg.getLegNo(), "machine", machineCode(leg.getMachineId()),
                        "heldUntil", r.getEndsAt().toString(), "neededUntil", wanted.toString()));
    }

    private static Instant later(Instant a, Instant b) {
        return a.isAfter(b) ? a : b;
    }

    /** Mẻ giặt hộ vừa hủy / hoàn thành (lệnh dừng của giặt hộ không ghi lượt): mở lại mẻ và khoảng giữ máy. */
    private boolean resumeLaundry(DeviceCommand command, UUID machineId) {
        if (command.getSource() != DeviceCommand.Source.STAFF) return false;
        List<UUID> last = jdbc.queryForList("select id from laundry_machine_runs where machine_id = ? and started_at is not null\n"
                + "order by started_at desc limit 1", UUID.class, machineId);
        if (last.isEmpty()) return false;
        Order o = orders.lock(runs.findById(last.get(0)).get().getOrderId()).get();
        LaundryMachineRun run = runs.lock(last.get(0)).get();
        boolean closed = (run.getStatus() == LaundryMachineRun.Status.CANCELLED || run.getStatus() == LaundryMachineRun.Status.DONE)
                && justClosed(run.getFinishedAt());
        if (run.getStatus() != LaundryMachineRun.Status.RUNNING && !(closed && o.isOpen())) return false;
        notice(o, machineId);
        run.setStatus(LaundryMachineRun.Status.RUNNING);
        run.setFinishedAt(null);
        run.setFailureReason(STOP_AT_MACHINE);
        Instant now = clock.instant();
        Instant until = run.getExpectedEndAt() == null || run.getExpectedEndAt().isBefore(now) ? now : run.getExpectedEndAt();
        Optional<MachineReservation> held = run.getReservationId() == null ? Optional.empty()
                : reservations.findById(run.getReservationId());
        if (held.isPresent()) extend(held.get(), now, until.plus(Duration.ofMinutes(LaundryMachineService.UNLOAD_MINUTES)));
        return true;
    }

    private void extend(MachineReservation r, Instant now, Instant wanted) {
        Instant end = untilNext(r.getMachineId(), r.getId(), now, wanted);
        if (end == null || !end.isAfter(r.getStartsAt())) return;
        r.setActive(true);
        r.setEndsAt(end);
        reservations.saveAndFlush(r);
    }

    private void hold(UUID machineId) {
        Instant now = clock.instant();
        Instant end = untilNext(machineId, null, now, now.plus(HOLD));
        if (end == null || !end.isAfter(now)) return;
        MachineReservation r = new MachineReservation();
        r.setMachineId(machineId);
        r.setKind(MachineReservation.Kind.LAUNDRY_JOB);
        r.setStartsAt(now);
        r.setEndsAt(end);
        r.setNote("Máy chưa dừng hẳn, chờ nhân viên dừng tại máy");
        reservations.saveAndFlush(r);
    }

    /** Giữ được tới đâu mà không chạm khoảng kế tiếp trên máy; null khi ngay lúc này đã có khoảng khác giữ máy. */
    private Instant untilNext(UUID machineId, UUID own, Instant from, Instant wanted) {
        Instant end = wanted;
        for (MachineReservation x : reservations.overlapping(machineId, from, wanted)) {
            if (x.getId().equals(own)) continue;
            if (!x.getStartsAt().isAfter(from)) return null;
            if (x.getStartsAt().isBefore(end)) end = x.getStartsAt();
        }
        return end;
    }

    private boolean justClosed(Instant finishedAt) {
        return finishedAt != null && finishedAt.isAfter(clock.instant().minus(JUST_CLOSED));
    }

    private void notice(Order o, UUID machineId) {
        events.record(o.getId(), "MACHINE_STOP_REFUSED", o.getStatus(), o.getStatus(),
                Map.of("machine", machineCode(machineId), "reason", STOP_AT_MACHINE));
    }

    private String machineCode(UUID machineId) {
        Optional<Machine> m = machines.findById(machineId);
        return m.isPresent() ? m.get().getCode() : "?";
    }
}
