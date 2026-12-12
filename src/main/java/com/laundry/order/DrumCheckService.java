package com.laundry.order;

import com.laundry.audit.AuditService;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Kiểm tra lồng (quyết định 04/12/2026). Khách check-out ở kiosk (xác nhận lấy hết đồ, lồng sạch) hoặc bấm "Đã lấy hết
 * đồ" thì máy nhả ngay. Hết giờ lấy đồ mà không ai xác nhận thì hệ thống không biết lồng đã trống chưa: máy giữ thêm phần
 * dọn máy ({@code cleanupMinutes}) và nhân viên được nhắc ra xem lồng trước khi khách sau bỏ đồ vào
 * ({@link MachineRunService#unloadTimedOut}). Nhân viên bấm "Lồng trống" ({@link #confirmEmpty}) hoặc ghi đồ bỏ quên
 * ({@link FoundItemService}) thì máy nhả ngay cho khách sau.
 */
@Service
@RequiredArgsConstructor
public class DrumCheckService {

    private final OrderLegRepository legs;
    private final OrderRepository orders;
    private final MachineRepository machines;
    private final BookingSupport support;
    private final OrderEventLog events;
    private final AuditService audit;
    private final NotificationService notifications;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    /**
     * Một lồng cần xem: máy, đơn vừa hết giờ lấy đồ, hạn xem (cuối phần dọn máy), và lượt kế tiếp trên máy (nếu có) để
     * nhân viên biết gấp tới đâu.
     */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class DrumCheck {
        private final UUID legId;
        private final UUID machineId;
        private final String machineCode;
        private final String orderCode;
        private final Instant finishedAt;
        private final Instant dueAt;
        private final Instant nextStartAt;
        private final String nextOrderCode;

        public DrumCheck(UUID legId, UUID machineId, String machineCode, String orderCode, Instant finishedAt, Instant dueAt, Instant nextStartAt, String nextOrderCode) {
            this.legId = legId;
            this.machineId = machineId;
            this.machineCode = machineCode;
            this.orderCode = orderCode;
            this.finishedAt = finishedAt;
            this.dueAt = dueAt;
            this.nextStartAt = nextStartAt;
            this.nextOrderCode = nextOrderCode;
        }
    }

    /** Lồng đang chờ nhân viên xem (24 giờ gần nhất), gấp nhất trước. Máy đã có khách sau chạy thì không cần nữa. */
    @Transactional(readOnly = true)
    public List<DrumCheck> pending() {
        String sql = "select l.id, l.machine_id, m.code, o.code, l.finished_at, l.drum_check_due_at, n.starts_at, n.code\n"
                + "from order_legs l\n"
                + "join machines m on m.id = l.machine_id\n"
                + "join orders o on o.id = l.order_id\n"
                + "left join lateral (\n"
                + "    select r.starts_at, o2.code from machine_reservations r\n"
                + "    join order_legs l2 on l2.reservation_id = r.id join orders o2 on o2.id = l2.order_id\n"
                + "    where r.machine_id = l.machine_id and r.active and l2.id <> l.id and r.ends_at > now()\n"
                + "    order by r.starts_at limit 1) n on true\n"
                + "where l.drum_check_due_at is not null and l.drum_checked_at is null\n"
                + "  and l.done_at > now() - interval '24 hours'\n"
                + "  and not exists (select 1 from order_legs x where x.machine_id = l.machine_id"
                + " and x.started_at > l.done_at)\n"
                + "order by l.drum_check_due_at\n";
        RowMapper<DrumCheck> mapper = new RowMapper<DrumCheck>() {
            @Override
            public DrumCheck mapRow(ResultSet rs, int rowNum) throws SQLException {
                UUID legId = rs.getObject(1, UUID.class);
                UUID machineId = rs.getObject(2, UUID.class);
                String machineCode = rs.getString(3);
                String orderCode = rs.getString(4);
                Instant finishedAt = instant(rs.getTimestamp(5));
                Instant dueAt = instant(rs.getTimestamp(6));
                Instant nextStartAt = instant(rs.getTimestamp(7));
                String nextOrderCode = rs.getString(8);
                return new DrumCheck(legId, machineId, machineCode, orderCode, finishedAt, dueAt, nextStartAt,
                        nextOrderCode);
            }
        };
        return jdbc.query(sql, mapper);
    }

    /** Nhân viên xem lồng: trống. Máy nhả ngay cho khách sau. Trả số lượt vừa xử lý (0: máy không có lồng cần xem). */
    @Transactional
    public int confirmEmpty(UUID machineId) {
        support.lockSchedule();
        int n = resolve(machineId, "EMPTY");
        if (n > 0) {
            String code = machineCode(machineId);
            audit.user("MACHINE_DRUM_CHECKED", "machine", machineId.toString(), "Xác nhận lồng máy " + code + " trống",
                    null, Map.of("machine", code, "legs", n));
        }
        return n;
    }

    /** Nhân viên vừa lấy đồ bỏ quên ra khỏi máy (đã cất kệ): lồng đã xem, máy nhả ngay. */
    @Transactional(propagation = Propagation.MANDATORY)
    public int resolvedByFoundItem(UUID machineId) {
        return resolve(machineId, "FOUND_ITEM");
    }

    private int resolve(UUID machineId, String result) {
        List<OrderLeg> pending = legs.lockDrumChecks(machineId);
        if (pending.isEmpty()) {
            return 0;
        }
        Instant now = clock.instant();
        String code = machineCode(machineId);
        for (OrderLeg leg : pending) {
            leg.setDrumCheckedAt(now);
            legs.saveAndFlush(leg);
            support.release(leg);
            Optional<Order> found = orders.findById(leg.getOrderId());
            if (found.isPresent()) {
                Order o = found.get();
                events.record(o.getId(), "DRUM_CHECKED", o.getStatus(), o.getStatus(),
                        Map.of("machine", code, "result", result));
                // UAT A3c: khách từng chỉ nhận "nhân viên sẽ lấy đồ ra cất giữ" rồi không được báo lồng trống.
                // Có đồ bỏ quên thì FoundItemService đã báo riêng (FOUND_ITEM_NOTICE).
                if ("EMPTY".equals(result)) {
                    notifications.order(o, Notification.Type.UNLOAD_OVERDUE, "Lồng máy " + code + " đã được kiểm tra",
                            "Nhân viên đã kiểm tra lồng máy " + code + " của đơn " + o.getCode() + ": không còn đồ của bạn trong máy."
                                    + " Nếu bạn thấy thiếu đồ, gửi báo lỗi cho cửa hàng.", null,
                            "DRUM_CHECKED:" + leg.getLegNo());
                }
            }
        }
        return pending.size();
    }

    /** Mã máy để hiển thị; "?" nếu không tìm thấy máy. */
    private String machineCode(UUID machineId) {
        Optional<Machine> machine = machines.findById(machineId);
        if (!machine.isPresent()) {
            return "?";
        }
        String code = machine.get().getCode();
        if (code == null) {
            return "?";
        }
        return code;
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Nhân viên · Kiểm tra lồng")
    public static class Controller {
        private final DrumCheckService service;

        @GetMapping("/api/staff/drum-checks")
        @Operation(summary = "Lồng máy cần nhân viên xem: khách hết giờ lấy đồ mà không check-out, gấp nhất trước")
        public List<DrumCheck> pending() {
            return service.pending();
        }

        @PostMapping("/api/staff/machines/{machineId}/drum-checked")
        @Operation(summary = "Nhân viên đã xem lồng, lồng trống: máy nhả ngay cho khách sau")
        public Map<String, Integer> confirmEmpty(@PathVariable UUID machineId) {
            return Map.of("checked", service.confirmEmpty(machineId));
        }
    }
}
