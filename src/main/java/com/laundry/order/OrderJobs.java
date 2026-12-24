package com.laundry.order;

import com.laundry.payment.PaymentService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/** Các mốc thời gian của đơn (§6, §8, §9, §10, §11). Mỗi việc một transaction; lỗi một đơn không chặn đơn khác. */
@Component
@ConditionalOnProperty(prefix = "app.jobs", name = "enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class OrderJobs {

    /** Máy mất kết nối quá lâu thì chuyển các lượt sắp bắt đầu sang máy khác (§12). */
    static final Duration OFFLINE_GRACE = com.laundry.device.DeviceCommandService.RECONNECT_GRACE;
    static final Duration REASSIGN_AHEAD = Duration.ofMinutes(15);

    private final OrderRepository orders;
    private final OrderLegRepository legs;
    private final BookingService booking;
    private final MachineRunService runs;
    private final PaymentService payments;
    private final OfflineReassigner offline;
    private final ReassignmentService reassignment;
    private final BookingSupport support;
    private final Clock clock;

    @Scheduled(fixedDelay = 15_000, initialDelay = 20_000)
    public void tick() {
        Instant now = clock.instant();
        // Tiền chuyển khoản về trễ ít giây vẫn nhận: chờ qua khoảng đó mới đóng đơn (UAT G17).
        Instant late = now.minusSeconds(PaymentService.LATE_TOLERANCE_SECONDS);
        each("hold", orders.expiredHolds(late), new Consumer<UUID>() {
            @Override
            public void accept(UUID id) {
                booking.expireHold(id);
            }
        });
        each("intent", payments.expiredIntents(), new Consumer<UUID>() {
            @Override
            public void accept(UUID id) {
                payments.expire(id);
            }
        });
        // Trước "no-show": đơn giữ chờ máy lỗi tới mốc thì đổi máy hoặc hủy, là việc của cửa hàng (L4-07).
        each("fault-hold", legs.onStoppedMachineBefore(now.plus(Duration.ofMinutes(FaultHold.MINUTES))), new Consumer<UUID>() {
            @Override
            public void accept(UUID id) {
                reassignment.faultHoldDue(id);
            }
        });
        List<UUID> noShows = orders.pastDeadlineNotStarted(List.of(Order.Status.CONFIRMED, Order.Status.IN_PROGRESS),
                late);
        each("no-show", noShows, new Consumer<UUID>() {
            @Override
            public void accept(UUID id) {
                booking.noShow(id);
            }
        });
        List<UUID> expiredActivations = new ArrayList<>();
        for (OrderLeg l : legs.activationExpired(now)) {
            expiredActivations.add(l.getId());
        }
        each("activation", expiredActivations, new Consumer<UUID>() {
            @Override
            public void accept(UUID id) {
                runs.expireActivation(id);
            }
        });
        // Máy sấy (chặng 2) đã có hạn bắt đầu mà chưa mở, hoặc mở rồi nhưng máy từ chối / lượt đổi sang máy khác (UAT G16).
        List<UUID> dryers = new ArrayList<>();
        for (OrderLeg l : legs.withStatus(OrderLeg.Status.SCHEDULED)) {
            if (l.getLegNo() == 2 && l.getStartDeadlineAt() != null) {
                dryers.add(l.getId());
            }
        }
        each("dryer", dryers, new Consumer<UUID>() {
            @Override
            public void accept(UUID id) {
                runs.activateDryerIfDue(id);
            }
        });
        // Trước "offline": máy giặt mất kết nối quá giờ dự kiến xong mà không báo gì thì lượt gián đoạn, không mở máy sấy.
        List<UUID> running = new ArrayList<>();
        for (OrderLeg l : legs.withStatus(OrderLeg.Status.RUNNING)) {
            running.add(l.getId());
        }
        each("link-lost", running, new Consumer<UUID>() {
            @Override
            public void accept(UUID id) {
                runs.linkLost(id);
            }
        });
        each("offline", offline.candidates(now), new Consumer<UUID>() {
            @Override
            public void accept(UUID id) {
                offline.reassign(id);
            }
        });
    }

    /** Hết thời gian lấy đồ: chặng xong, nhắn khách chưa bấm "Đã lấy hết đồ". Theo tham số của từng đơn nên lọc lại trong service. */
    @Scheduled(fixedDelay = 30_000, initialDelay = 25_000)
    public void unload() {
        // Máy giặt chờ chuyển đồ: giữ máy theo hạn chuyển mới nhất trước khi xét hết giờ (HT5-21).
        each("washer-hold", legs.washersAwaitingTransfer(), new Consumer<UUID>() {
            @Override
            public void accept(UUID id) {
                runs.holdWasherForTransfer(id);
            }
        });
        Instant now = clock.instant();
        List<UUID> due = new ArrayList<>();
        for (OrderLeg l : legs.unloadOver(now.minus(Duration.ofMinutes(1)))) {
            if (unloadDue(l, now)) {
                due.add(l.getId());
            }
        }
        each("unload", due, new Consumer<UUID>() {
            @Override
            public void accept(UUID id) {
                runs.unloadTimedOut(id);
            }
        });
        each("interrupted", legs.interruptedHoldOver(now), new Consumer<UUID>() {
            @Override
            public void accept(UUID id) {
                runs.interruptedHoldOver(id);
            }
        });
    }

    private boolean unloadDue(OrderLeg leg, Instant now) {
        Optional<Order> found = orders.findById(leg.getOrderId());
        if (!found.isPresent()) {
            return false;
        }
        Order o = found.get();
        Instant deadline = support.unloadDeadline(o, leg, support.legs(o.getId()));
        return deadline != null && deadline.isBefore(now);
    }

    private static void each(String job, List<UUID> ids, Consumer<UUID> action) {
        for (UUID id : ids) {
            try {
                action.accept(id);
            } catch (RuntimeException e) {
                log.warn("[JOB {}] {} failed: {}", job, id, e.getMessage());
            }
        }
    }

    /** Chuyển lượt sắp tới khỏi máy mất kết nối, hoặc máy đang khóa vì lồng còn đồ của khách trước. */
    @Component
    @RequiredArgsConstructor
    public static class OfflineReassigner {
        private final JdbcTemplate jdbc;
        private final OrderRepository orders;
        private final OrderLegRepository legs;
        private final ReassignmentService reassignment;
        private final BookingSupport support;
        private final com.laundry.machine.MachineRepository machines;
        private final com.laundry.device.DeviceCommandService devices;

        List<UUID> candidates(Instant now) {
            String sql = "select l.id from order_legs l\n"
                    + "join orders o on o.id = l.order_id\n"
                    + "join machine_reservations r on r.id = l.reservation_id\n"
                    + "left join devices d on d.machine_id = l.machine_id and d.link_state = 'BOUND'\n"
                    + "where l.status = 'SCHEDULED' and o.status in ('CONFIRMED', 'IN_PROGRESS')\n"
                    + "  and r.starts_at < ? and r.ends_at > ?\n"
                    + "  and (d.id is null or (not d.online and coalesce(d.last_seen_at, 'epoch') < ?)\n"
                    + "       or exists (select 1 from machines m where m.id = l.machine_id and m.drum_items_reported_at is not null))\n";
            return jdbc.queryForList(sql, UUID.class, Timestamp.from(now.plus(REASSIGN_AHEAD)), Timestamp.from(now),
                    Timestamp.from(now.minus(OFFLINE_GRACE)));
        }

        @Transactional
        public void reassign(UUID legId) {
            support.lockSchedule();
            Optional<OrderLeg> found = legs.lock(legId);
            if (!found.isPresent()) {
                return;
            }
            OrderLeg leg = found.get();
            if (leg.getStatus() != OrderLeg.Status.SCHEDULED) {
                return;
            }
            if (machines.findById(leg.getMachineId()).get().drumBlocked()) {
                Order blocked = orders.lock(leg.getOrderId()).get();
                if (blocked.isOpen()) reassignment.moveOrHoldForDrum(blocked, leg, false);
                return;
            }
            // Vừa nối lại, hoặc backend mới nối broker nên bo chưa kịp vào (UAT G3): chờ lượt sau.
            if (devices.link(leg.getMachineId()) != com.laundry.device.DeviceCommandService.Link.LOST) {
                return;
            }
            Order o = orders.lock(leg.getOrderId()).get();
            if (o.isOpen()) {
                reassignment.moveOrHold(o, leg);
            }
        }
    }
}
