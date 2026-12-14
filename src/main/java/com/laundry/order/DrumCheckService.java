package com.laundry.order;

import com.laundry.audit.AuditService;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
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
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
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
 * <p>Nhân viên chưa kịp xem thì khách sau tự xem ở kiosk, trước khi trả tiền hoặc khi quét vé (quyết định 14/12/2026): lồng
 * trống thì máy dùng tiếp, còn đồ thì máy khóa ({@link Machine#drumBlocked}) tới khi nhân viên xử lý.
 */
@Service
@RequiredArgsConstructor
public class DrumCheckService {

    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.of("Asia/Ho_Chi_Minh"));

    private final OrderLegRepository legs;
    private final OrderRepository orders;
    private final MachineRepository machines;
    private final BookingSupport support;
    private final OrderEventLog events;
    private final AuditService audit;
    private final NotificationService notifications;
    private final JdbcTemplate jdbc;
    private final com.laundry.realtime.RealtimePublisher realtime;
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
        /** Khách báo lồng còn đồ lúc này, máy đang khóa; null = chỉ chưa ai xem. */
        private final Instant itemsReportedAt;

        public DrumCheck(UUID legId, UUID machineId, String machineCode, String orderCode, Instant finishedAt, Instant dueAt, Instant nextStartAt, String nextOrderCode, Instant itemsReportedAt) {
            this.legId = legId;
            this.machineId = machineId;
            this.machineCode = machineCode;
            this.orderCode = orderCode;
            this.finishedAt = finishedAt;
            this.dueAt = dueAt;
            this.nextStartAt = nextStartAt;
            this.nextOrderCode = nextOrderCode;
            this.itemsReportedAt = itemsReportedAt;
        }
    }

    /**
     * Lồng đang chờ nhân viên: máy khách báo còn đồ (đang khóa, bao lâu cũng hiện) trước, rồi máy chưa ai xem trong 24 giờ
     * gần nhất, gấp nhất trước. Máy đã có khách sau chạy thì không cần nữa. Máy bị báo mà không có lượt nào chờ xem (khách
     * trước đã bấm "Đã lấy hết đồ") thì kèm lượt xong gần nhất để tìm chủ đồ; chưa có lượt nào thì legId, orderCode null.
     */
    @Transactional(readOnly = true)
    public List<DrumCheck> pending() {
        String unchecked = "l.drum_check_due_at is not null and l.drum_checked_at is null\n"
                + "  and l.done_at > now() - interval '24 hours'\n"
                + "  and not exists (select 1 from order_legs x where x.machine_id = l.machine_id"
                + " and x.started_at > l.done_at)\n";
        String sql = "select l.id, m.id, m.code, o.code, l.finished_at,\n"
                + "       coalesce(l.drum_check_due_at, m.drum_items_reported_at), n.starts_at, n.code, m.drum_items_reported_at\n"
                + "from machines m\n"
                + "left join lateral (\n"
                + "    select l.* from order_legs l where l.machine_id = m.id and " + unchecked
                + "    union all\n"
                + "    (select l.* from order_legs l where l.machine_id = m.id and m.drum_items_reported_at is not null\n"
                + "       and l.done_at is not null and l.started_at is not null\n"
                + "       and not exists (select 1 from order_legs l where l.machine_id = m.id and " + unchecked + ")\n"
                + "     order by l.done_at desc limit 1)) l on true\n"
                + "left join orders o on o.id = l.order_id\n"
                + "left join lateral (\n"
                + "    select r.starts_at, o2.code from machine_reservations r\n"
                + "    join order_legs l2 on l2.reservation_id = r.id join orders o2 on o2.id = l2.order_id\n"
                + "    where r.machine_id = m.id and r.active and l2.id is distinct from l.id and r.ends_at > now()\n"
                + "    order by r.starts_at limit 1) n on true\n"
                + "where l.id is not null or m.drum_items_reported_at is not null\n"
                + "order by m.drum_items_reported_at nulls last, 6\n";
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
                Instant itemsReportedAt = instant(rs.getTimestamp(9));
                return new DrumCheck(legId, machineId, machineCode, orderCode, finishedAt, dueAt, nextStartAt,
                        nextOrderCode, itemsReportedAt);
            }
        };
        return jdbc.query(sql, mapper);
    }

    /** Nhân viên xem lồng: trống. Máy nhả ngay cho khách sau. Trả số lượt vừa xử lý (0: máy không có lồng cần xem). */
    @Transactional
    public int confirmEmpty(UUID machineId) {
        support.lockSchedule();
        int n = resolve(machineId, "EMPTY");
        if (unlock(machineId)) n = Math.max(n, 1);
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
        int n = resolve(machineId, "FOUND_ITEM");
        return unlock(machineId) ? Math.max(n, 1) : n;
    }

    /**
     * Khách chưa trả tiền xem lồng của máy vừa chọn ở kiosk. Chỉ hỏi với máy chưa ai xem lồng: máy đã sẵn sàng thì không
     * khóa được bằng đường này, máy đã khóa thì chỉ nhân viên mở.
     */
    @Transactional
    public void checkedAtKiosk(UUID machineId, boolean empty) {
        support.lockSchedule();
        Optional<Machine> found = machines.lock(machineId);
        if (!found.isPresent()) {
            throw BusinessException.notFound("máy");
        }
        Machine m = found.get();
        if (m.drumBlocked()) {
            if (!empty) return;
            throw new BusinessException(ErrorCode.MACHINE_UNAVAILABLE, "Máy " + m.getCode()
                    + " đang chờ nhân viên lấy đồ của khách trước ra. Mời chọn máy khác.");
        }
        // Máy đang mở cho khách khác (người này chọn lượt sau đó): đồ trong lồng có thể là của khách đó.
        boolean inUse = !legs.onMachine(machineId, List.of(OrderLeg.Status.ACTIVATED, OrderLeg.Status.RUNNING)).isEmpty();
        boolean waiting = !inUse && support.drumUnchecked(List.of(machineId)).contains(machineId);
        if (empty) {
            if (waiting) resolve(machineId, "EMPTY_BY_CUSTOMER");
            return;
        }
        if (!waiting) {
            throw new BusinessException(ErrorCode.MACHINE_UNAVAILABLE, inUse
                    ? "Máy " + m.getCode() + " đang có khách khác dùng. Mời chọn máy khác."
                    : "Lồng máy " + m.getCode() + " vừa có người kiểm tra. Nếu vẫn thấy đồ, mời chọn máy khác và gọi nhân viên.");
        }
        lock(m, null);
    }

    /** Khách có đơn thấy lồng trống lúc quét vé. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void emptyByCustomer(UUID machineId) {
        resolve(machineId, "EMPTY_BY_CUSTOMER");
    }

    /** Khách của đơn {@code o} thấy lồng còn đồ: khóa máy. Đổi máy / giữ đơn là việc của {@link CheckInService}. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void itemsReported(Order o, OrderLeg leg) {
        Machine m = machines.lock(leg.getMachineId()).get();
        if (m.drumBlocked()) return;
        lock(m, o);
        events.record(o.getId(), "DRUM_ITEMS_REPORTED", o.getStatus(), o.getStatus(),
                Map.of("legNo", leg.getLegNo(), "machine", m.getCode()));
    }

    private void lock(Machine m, Order reporter) {
        m.setDrumItemsReportedAt(clock.instant());
        machines.saveAndFlush(m);
        audit.system("MACHINE_DRUM_ITEMS_REPORTED", "machine", m.getId().toString(),
                "Khách báo ở kiosk: lồng máy " + m.getCode() + " còn đồ của khách trước, máy khóa chờ nhân viên", null,
                reporter == null ? Map.of("machine", m.getCode()) : Map.of("machine", m.getCode(), "order", reporter.getCode()));
        realtime.machineChanged(m.getId(), "DRUM_ITEMS_REPORTED");
    }

    /** Nhân viên đã lấy đồ ra / thấy lồng trống: mở khóa máy, báo khách đang chờ đúng máy này. false = máy không khóa. */
    private boolean unlock(UUID machineId) {
        Optional<Machine> found = machines.lock(machineId);
        if (!found.isPresent() || !found.get().drumBlocked()) {
            return false;
        }
        Machine m = found.get();
        m.setDrumItemsReportedAt(null);
        machines.saveAndFlush(m);
        realtime.machineChanged(machineId, "DRUM_ITEMS_CLEARED");
        Instant now = clock.instant();
        for (OrderLeg leg : legs.onMachine(machineId, List.of(OrderLeg.Status.SCHEDULED))) {
            Order o = orders.lock(leg.getOrderId()).get();
            // Máy sấy của giặt + sấy: MachineRunService.activateDryerIfDue tự mở và nhắn khách.
            if (!o.isOpen() || BookingSupport.comboDryer(o, leg)
                    || !events.has(o.getId(), ReassignmentService.DRUM_ITEMS_HOLD)) continue;
            support.extendStart(o, leg, now.plus(Timeline.minutes(support.policy(o).getGraceMinutes())));
            events.record(o.getId(), "DRUM_ITEMS_CLEARED", o.getStatus(), o.getStatus(), Map.of("machine", m.getCode()));
            notifications.order(o, Notification.Type.MACHINE_REASSIGNED, "Máy " + m.getCode() + " đã sẵn sàng",
                    "Nhân viên đã dọn lồng máy " + m.getCode() + ". Quét lại vé đơn " + o.getCode() + " ở kiosk trước "
                            + HHMM.format(leg.getStartDeadlineAt()) + " để mở máy.", null, "DRUM_CLEARED:" + leg.getLegNo());
        }
        return true;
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
                if (!"FOUND_ITEM".equals(result)) {
                    notifications.order(o, Notification.Type.UNLOAD_OVERDUE, "Lồng máy " + code + " đã được kiểm tra",
                            ("EMPTY".equals(result) ? "Nhân viên" : "Khách dùng máy sau bạn") + " đã kiểm tra lồng máy " + code + " của đơn " + o.getCode() + ": không còn đồ của bạn trong máy."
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
