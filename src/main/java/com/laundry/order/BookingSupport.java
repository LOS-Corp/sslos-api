package com.laundry.order;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.machine.MachineReservation;
import com.laundry.machine.MachineReservationRepository;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Công cụ dùng chung của module đơn: khóa lịch, ảnh chụp lịch, giữ / nhả / chuyển khoảng giữ máy. */
@Component
@RequiredArgsConstructor
public class BookingSupport {

    private final NamedParameterJdbcTemplate jdbc;
    private final MachineReservationRepository reservations;
    private final OrderLegRepository legs;
    private final ObjectMapper mapper;
    private final EntityManager em;
    private final com.laundry.realtime.RealtimePublisher realtime;
    private final Clock clock;

    /**
     * Lượt chưa chạy đang được giữ vì bo của máy báo lỗi ({@link FaultHold}): mốc chót chờ máy hoạt động lại; null = không giữ. Máy
     * đã hoạt động lại rồi sau đó ngừng vì việc khác thì không còn tính là đang giữ.
     */
    public Instant faultHoldUntil(OrderLeg leg) {
        return faultHolds(List.of(leg)).get(leg.getId());
    }

    /** Như {@link #faultHoldUntil} cho nhiều lượt, theo mã lượt; lượt không giữ thì không có trong kết quả. */
    public Map<UUID, Instant> faultHolds(Collection<OrderLeg> list) {
        List<OrderLeg> stopped = new ArrayList<>();
        for (OrderLeg leg : list) {
            if (!leg.notStarted()) continue;
            com.laundry.machine.Machine m = em.find(com.laundry.machine.Machine.class, leg.getMachineId());
            if (m != null && !m.inService()) stopped.add(leg);
        }
        Set<UUID> held = faultHeld(stopped);
        Map<UUID, Instant> result = new HashMap<>();
        for (OrderLeg leg : stopped) {
            if (held.contains(leg.getId())) result.put(leg.getId(), FaultHold.until(reservation(leg).getStartsAt()));
        }
        return result;
    }

    /** Lần gần nhất ghi về lỗi của máy này ở lượt là "giữ đơn", chưa có "máy hoạt động lại". Không xét máy lúc này ra sao. */
    boolean faultHeld(OrderLeg leg) {
        return faultHeld(List.of(leg)).contains(leg.getId());
    }

    private Set<UUID> faultHeld(Collection<OrderLeg> list) {
        Set<UUID> result = new HashSet<>();
        if (list.isEmpty()) return result;
        Set<String> held = new HashSet<>();
        String sql = "select distinct on (order_id, data->>'legNo', data->>'machineId')\n"
                + "       order_id, data->>'legNo', data->>'machineId', event_type from order_events\n"
                + "where order_id in (:orders) and event_type in (:types)\n"
                + "order by order_id, data->>'legNo', data->>'machineId', id desc\n";
        MapSqlParameterSource p = new MapSqlParameterSource("orders", list.stream().map(OrderLeg::getOrderId).distinct().toList())
                .addValue("types", List.of(FaultHold.HELD, FaultHold.OVER));
        jdbc.query(sql, p, (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
            if (FaultHold.HELD.equals(rs.getString(4))) held.add(rs.getString(1) + "/" + rs.getString(2) + "/" + rs.getString(3));
        });
        for (OrderLeg leg : list) {
            if (held.contains(leg.getOrderId() + "/" + leg.getLegNo() + "/" + leg.getMachineId())) result.add(leg.getId());
        }
        return result;
    }

    /** Đọc sẵn khoảng giữ máy của nhiều lượt một lần: trong cùng giao dịch, {@link #reservation} sau đó không đọc lại từng cái. */
    void loadReservations(Collection<OrderLeg> list) {
        reservations.findAllById(list.stream().map(OrderLeg::getReservationId).toList());
    }

    /** Nhắc lịch tới giờ gửi thì làm gì: gửi, chờ (chưa biết đơn còn hay mất), hay bỏ. */
    public enum Reminder { SEND, WAIT, DROP }

    /**
     * Nhắc "sắp tới giờ" của đơn (L7-01): đơn đã đóng thì bỏ; lượt đầu còn nằm trên máy đang lỗi thì chờ tới khi đơn được đổi máy, máy
     * hoạt động lại (gửi) hoặc đơn bị hủy (bỏ). Chỉ máy sấy của giặt + sấy lỗi thì vẫn nhắc: khách vẫn phải tới giặt đúng giờ.
     */
    public Reminder reminder(UUID orderId) {
        // Đọc lượt trước, trạng thái đơn sau: đơn vừa bị hủy ở giữa thì thấy đơn đã đóng chứ không gửi nhầm.
        for (OrderLeg l : legs(orderId)) {
            if (l.getLegNo() == 1 && faultHoldUntil(l) != null) return Reminder.WAIT;
        }
        List<String> status = jdbc.getJdbcTemplate().queryForList("select status from orders where id = ?", String.class, orderId);
        boolean open = !status.isEmpty() && List.of("HOLD", "CONFIRMED", "IN_PROGRESS").contains(status.get(0));
        return open ? Reminder.SEND : Reminder.DROP;
    }

    /** Câu cho khách khi lượt đang được giữ vì máy lỗi; null = không giữ. */
    public String faultHoldNote(Order o, OrderLeg leg, String machineCode) {
        Instant until = faultHoldUntil(leg);
        return until == null ? null : faultHoldNote(o, leg, legs(o.getId()), until, machineCode);
    }

    /** Như trên khi đã có sẵn mọi lượt của đơn và mốc giữ ({@link #faultHolds}). */
    String faultHoldNote(Order o, OrderLeg leg, List<OrderLeg> all, Instant until, String machineCode) {
        if (until == null) return null;
        return FaultHold.note(machineCode, comboDryer(o, leg) && washRan(all), until, clock.instant());
    }

    /** Đơn giặt + sấy mà lượt giặt đã chạy hoặc đã kết thúc: mất máy sấy thì chỉ mất lượt sấy. */
    boolean washRan(Order o) {
        return washRan(legs(o.getId()));
    }

    private static boolean washRan(List<OrderLeg> all) {
        for (OrderLeg l : all) {
            if (l.getLegNo() == 1) return !l.notStarted() && l.getStatus() != OrderLeg.Status.CANCELLED;
        }
        return false;
    }

    /** Khóa lịch của cửa hàng. Thứ tự khóa ở mọi nơi: lịch, đơn, lượt, phiếu thu. */
    public static final String LOCK_SCHEDULE = "select pg_advisory_xact_lock(424242)";

    /** Mỗi lần thu qua cổng thanh toán tối thiểu bấy nhiêu. */
    public static final long MIN_PAYMENT_VND = 2000;

    /** Tiền giữ chỗ của tổng {@code total}: theo tỷ lệ của đơn, không dưới mức thu tối thiểu; phần còn lại quá nhỏ thì thu đủ. */
    public static long deposit(long total, OrderPolicy p) {
        long d = com.laundry.common.Money.percentRoundedUp(total, p.getDepositPercent(), p.getDepositRoundingVnd());
        d = Math.min(total, Math.max(d, MIN_PAYMENT_VND));
        return total - d < MIN_PAYMENT_VND ? total : d;
    }

    /**
     * Mọi thao tác đổi lịch máy chạy tuần tự (một cửa hàng, lượng đặt nhỏ): tránh hai người cùng giữ một máy và
     * tránh vượt hạn mức đặt trước khi đặt đồng thời. EXCLUDE constraint ở DB vẫn là lớp chặn cuối.
     */
    public void lockSchedule() {
        jdbc.getJdbcTemplate().queryForObject(LOCK_SCHEDULE, Object.class);
    }

    public OrderPolicy policy(Order o) {
        return mapper.readValue(o.getPolicySnapshot(), OrderPolicy.class);
    }

    public String json(OrderPolicy p) {
        return mapper.writeValueAsString(p);
    }

    public List<OrderLeg> legs(UUID orderId) {
        return legs.findByOrderIdOrderByLegNo(orderId);
    }

    public ScheduleSnapshot snapshot(Collection<UUID> machineIds, Instant from, Instant to) {
        if (machineIds.isEmpty()) {
            return new ScheduleSnapshot(List.of());
        }
        MapSqlParameterSource p = new MapSqlParameterSource("ids", machineIds)
                .addValue("from", Timestamp.from(from)).addValue("to", Timestamp.from(to))
                .addValue("now", Timestamp.from(clock.instant()));
        String sql = "select r.id, r.machine_id, r.starts_at, r.ends_at, o.id as order_id, (o.channel = 'APP') as advance\n"
                + "from machine_reservations r\n"
                + "left join order_legs l on l.reservation_id = r.id\n"
                + "left join orders o on o.id = l.order_id\n"
                + "where r.machine_id in (:ids) and r.active and r.starts_at < :to and r.ends_at > :from\n"
                + "  and not coalesce(o.status = 'HOLD' and o.hold_expires_at < :now, false)\n";
        RowMapper<ScheduleSnapshot.Busy> busyMapper = new RowMapper<ScheduleSnapshot.Busy>() {
            @Override
            public ScheduleSnapshot.Busy mapRow(ResultSet rs, int rowNum) throws SQLException {
                UUID reservationId = rs.getObject(1, UUID.class);
                UUID machineId = rs.getObject(2, UUID.class);
                Instant startsAt = rs.getTimestamp(3).toInstant();
                Instant endsAt = rs.getTimestamp(4).toInstant();
                UUID orderId = rs.getObject(5, UUID.class);
                boolean advance = rs.getBoolean(6);
                return new ScheduleSnapshot.Busy(reservationId, machineId, startsAt, endsAt, orderId, advance);
            }
        };
        List<ScheduleSnapshot.Busy> busy = jdbc.query(sql, p, busyMapper);
        return new ScheduleSnapshot(busy);
    }

    /** Nhả các khoảng của đơn HOLD đã hết giữ chỗ trên máy này (job sẽ đóng đơn sau), để giữ chỗ mới không đụng. */
    public void releaseExpiredHolds(UUID machineId, Instant from, Instant to) {
        releaseExpiredHolds(machineId, from, to, null);
    }

    /** Như trên, trừ các khoảng của đơn {@code keepOrderId} (null = không trừ đơn nào). */
    private void releaseExpiredHolds(UUID machineId, Instant from, Instant to, UUID keepOrderId) {
        String sql = "update machine_reservations set active = false, version = version + 1\n"
                + "where id in (select r.id from machine_reservations r\n"
                + "             join order_legs l on l.reservation_id = r.id join orders o on o.id = l.order_id\n"
                + "             where r.machine_id = :machine and r.active and o.status = 'HOLD' and o.hold_expires_at < :now\n"
                + "               and r.starts_at < :to and r.ends_at > :from\n"
                + "               and o.id <> cast(:keep as uuid))\n";
        // Không trừ đơn nào: dùng id không thể có (cột id là uuid, không bao giờ toàn số 0).
        String keep = keepOrderId == null ? "00000000-0000-0000-0000-000000000000" : keepOrderId.toString();
        jdbc.update(sql, new MapSqlParameterSource("machine", machineId).addValue("now", Timestamp.from(clock.instant()))
                .addValue("from", Timestamp.from(from)).addValue("to", Timestamp.from(to)).addValue("keep", keep));
        realtime.machineChanged(machineId, "HOLDS_RELEASED");
    }

    /** Giữ máy [start, end); đã kiểm trống trước (dưới khóa lịch). */
    public MachineReservation reserve(UUID machineId, Instant start, Instant end) {
        releaseExpiredHolds(machineId, start, end);
        if (!reservations.overlapping(machineId, start, end).isEmpty()) {
            throw new BusinessException(ErrorCode.MACHINE_UNAVAILABLE);
        }
        MachineReservation r = new MachineReservation();
        r.setMachineId(machineId);
        r.setKind(MachineReservation.Kind.ORDER_LEG);
        r.setStartsAt(start);
        r.setEndsAt(end);
        realtime.machineChanged(machineId, "RESERVED");
        return reservations.saveAndFlush(r);
    }

    /**
     * Giữ lại đúng khoảng cũ của chặng nếu nó đã bị nhả (đơn HOLD hết giữ chỗ, tiền về trong thời gian nhận trễ).
     * Gọi dưới {@link #lockSchedule}. false khi máy đã có khoảng giữ khác trùng giờ (đơn khác đã giữ).
     */
    public boolean reclaim(OrderLeg leg) {
        MachineReservation r = reservation(leg);
        if (r.isActive()) {
            return true;
        }
        releaseExpiredHolds(r.getMachineId(), r.getStartsAt(), r.getEndsAt(), leg.getOrderId());
        if (!reservations.overlapping(r.getMachineId(), r.getStartsAt(), r.getEndsAt()).isEmpty()) {
            return false;
        }
        r.setActive(true);
        reservations.saveAndFlush(r);
        realtime.machineChanged(r.getMachineId(), "RESERVED");
        return true;
    }

    public MachineReservation reservation(OrderLeg leg) {
        return reservations.findById(leg.getReservationId()).get();
    }

    /** Đổi khoảng giữ (co / giãn / dời). Không trống thì ném MACHINE_UNAVAILABLE. */
    public void resize(OrderLeg leg, Instant start, Instant end) {
        MachineReservation r = reservation(leg);
        if (!end.isAfter(start)) {
            end = start.plusSeconds(60);
        }
        if (start.isBefore(r.getStartsAt()) || end.isAfter(r.getEndsAt())) {
            List<MachineReservation> others = othersOverlapping(r, start, end);
            if (!others.isEmpty()) {
                throw new BusinessException(ErrorCode.MACHINE_UNAVAILABLE);
            }
        }
        r.setStartsAt(start);
        r.setEndsAt(end);
        reservations.saveAndFlush(r);
        realtime.machineChanged(r.getMachineId(), "RESCHEDULED");
    }

    /** Như {@link #resize} nhưng chỉ giãn được tới chỗ trống; trả false khi không giãn được. */
    public boolean tryResize(OrderLeg leg, Instant start, Instant end) {
        MachineReservation r = reservation(leg);
        List<MachineReservation> others = othersOverlapping(r, start, end);
        if (!others.isEmpty()) {
            return false;
        }
        r.setStartsAt(start);
        r.setEndsAt(end);
        reservations.saveAndFlush(r);
        realtime.machineChanged(r.getMachineId(), "RESCHEDULED");
        return true;
    }

    /** Máy (trong {@code machineIds}) mà lồng chưa ai xem sau khi khách trước hết giờ lấy đồ. */
    public java.util.Set<UUID> drumUnchecked(Collection<UUID> machineIds) {
        return new java.util.HashSet<>(legs.machinesAwaitingDrumCheck(machineIds));
    }

    /** Máy sấy của đơn giặt + sấy: hạn của lượt là hạn bấm START, không liên quan hạn check-in. */
    static boolean comboDryer(Order o, OrderLeg leg) {
        return o.getService() == Order.Service.WASH_DRY && leg.getLegNo() == 2;
    }

    /**
     * Cho khách thêm giờ, tới {@code deadline}, để quét vé / bấm START, miễn là máy còn trống đủ một lượt sau đó. Hạn đang
     * muộn hơn thì giữ nguyên. false = sát lượt sau, không dời được.
     */
    public boolean extendStart(Order o, OrderLeg leg, Instant deadline) {
        if (leg.getStartDeadlineAt() != null && !leg.getStartDeadlineAt().isBefore(deadline)) {
            return true;
        }
        MachineReservation r = reservation(leg);
        Instant needed = Timeline.endAfterSwitch(r.getEndsAt(), deadline, comboDryer(o, leg),
                leg.getCycleMinutes() + leg.getExtraMinutes(), policy(o));
        if (needed.isAfter(r.getEndsAt()) && !tryResize(leg, r.getStartsAt(), needed)) {
            return false;
        }
        startBefore(o, leg, deadline);
        return true;
    }

    /** Ghi hạn mới của lượt; lượt đầu thì hạn check-in của đơn đi theo. */
    static void startBefore(Order o, OrderLeg leg, Instant deadline) {
        leg.setStartDeadlineAt(deadline);
        if (!comboDryer(o, leg) && o.getCheckinDeadlineAt().isBefore(deadline)) {
            o.setCheckinDeadlineAt(deadline);
        }
    }

    public void release(OrderLeg leg) {
        releaseReservation(leg.getReservationId());
    }

    /** Nhả một khoảng giữ máy (lượt của khách hoặc mẻ giặt hộ đã xong). */
    public void releaseReservation(UUID reservationId) {
        Optional<MachineReservation> found = reservationId == null ? Optional.empty() : reservations.findById(reservationId);
        if (found.isPresent()) {
            MachineReservation r = found.get();
            r.setActive(false);
            reservations.saveAndFlush(r);
            realtime.machineChanged(r.getMachineId(), "RELEASED");
        }
    }

    /**
     * Máy giặt {@code leg} của đơn giặt + sấy đã xong mà lượt sấy chưa chạy: hạn chuyển đồ sang máy sấy, tính cả gia hạn. null:
     * không phải trường hợp này, hoặc máy sấy chưa có hạn.
     */
    static Instant transferBy(Order o, OrderLeg leg, List<OrderLeg> all) {
        if (o.getService() != Order.Service.WASH_DRY || leg.getLegNo() != 1
                || leg.getStatus() != OrderLeg.Status.AWAITING_UNLOAD) return null;
        for (OrderLeg l : all) {
            if (comboDryer(o, l) && l.notStarted()) return l.getStartDeadlineAt();
        }
        return null;
    }

    /** Hạn lấy đồ của lượt đang chờ lấy đồ; null khi lượt không ở bước đó. */
    public Instant unloadDeadline(Order o, OrderLeg leg, List<OrderLeg> all) {
        if (leg.getStatus() != OrderLeg.Status.AWAITING_UNLOAD || leg.getFinishedAt() == null) return null;
        Instant transferBy = transferBy(o, leg, all);
        // Khách vừa bỏ lượt sấy: giữ nguyên hạn đang có, không rút ngắn khi đồ còn trong máy giặt (HT3-03).
        for (OrderLeg l : all) {
            if (transferBy == null && leg.getLegNo() == 1 && comboDryer(o, l) && l.skipped()) transferBy = l.getStartDeadlineAt();
        }
        return Timeline.unloadEnd(leg.getFinishedAt(), policy(o).getUnloadMinutes(), transferBy,
                transferBy == null ? null : heldUntil(leg));
    }

    /** Máy giặt chờ chuyển đồ mà không giữ được tới hạn chuyển: lúc khách kế tiếp bắt đầu; null = giữ được. */
    public Instant nextCustomerAt(Order o, OrderLeg leg, List<OrderLeg> all) {
        Instant transferBy = transferBy(o, leg, all);
        Instant held = transferBy == null ? null : heldUntil(leg);
        return held != null && transferBy.isAfter(held) ? held : null;
    }

    /** Máy xong thì khách có bấy nhiêu phút: chuyển đồ sang máy sấy (máy giặt của giặt + sấy còn lượt sấy), nếu không thì lấy đồ. */
    public int minutesAfterEnd(Order o, OrderLeg leg, List<OrderLeg> all) {
        if (o.getService() == Order.Service.WASH_DRY && leg.getLegNo() == 1) {
            for (OrderLeg l : all) {
                if (comboDryer(o, l) && l.notStarted()) return policy(o).getTransferMinutes();
            }
        }
        return policy(o).getUnloadMinutes();
    }

    private Instant heldUntil(OrderLeg leg) {
        MachineReservation r = reservation(leg);
        return r.isActive() ? r.getEndsAt() : null;
    }

    /**
     * Kéo dài khoảng giữ tới {@code end}; vướng khách sau thì chỉ kéo tới lúc họ bắt đầu và trả về giờ đó, null = kéo đủ.
     */
    public Instant extendEnd(OrderLeg leg, Instant end) {
        MachineReservation r = reservation(leg);
        releaseExpiredHolds(r.getMachineId(), r.getEndsAt(), end, leg.getOrderId());
        if (tryResize(leg, r.getStartsAt(), end)) return null;
        Instant next = end;
        for (MachineReservation x : othersOverlapping(r, r.getEndsAt(), end)) {
            if (x.getStartsAt().isBefore(next)) next = x.getStartsAt();
        }
        if (next.isAfter(r.getEndsAt())) tryResize(leg, r.getStartsAt(), next);
        return next;
    }

    /** Các khoảng giữ khác (trừ chính r) chồng lên [start, end) trên cùng máy. */
    private List<MachineReservation> othersOverlapping(MachineReservation r, Instant start, Instant end) {
        List<MachineReservation> overlapping = reservations.overlapping(r.getMachineId(), start, end);
        List<MachineReservation> others = new ArrayList<>();
        for (MachineReservation x : overlapping) {
            if (!x.getId().equals(r.getId())) {
                others.add(x);
            }
        }
        return others;
    }

    /**
     * Chuyển chặng sang máy khác giữ nguyên khung giờ (có thể dời). machine_id của chặng đi theo khoảng giữ
     * (FK kép ON UPDATE CASCADE), nên cập nhật bằng SQL rồi nạp lại entity.
     */
    public void move(OrderLeg leg, UUID machineId, Instant start, Instant end) {
        releaseExpiredHolds(machineId, start, end, leg.getOrderId());
        move(leg, machineId, start, end, false);
    }

    /**
     * Như {@link #move} cho lượt bị gián đoạn chạy lại: khoảng giữ cũ đã nhả được bật lại cùng lúc với đổi máy / giờ. Bật
     * trước rồi mới dời thì đụng khách đã giữ máy cũ trong lúc đó.
     */
    public void moveReleased(OrderLeg leg, UUID machineId, Instant start, Instant end) {
        releaseExpiredHolds(machineId, start, end, leg.getOrderId());
        move(leg, machineId, start, end, true);
    }

    private void move(OrderLeg leg, UUID machineId, Instant start, Instant end, boolean activate) {
        em.flush();
        MachineReservation r = reservation(leg);
        String sql = "update machine_reservations set machine_id = :machine, starts_at = :start, ends_at = :end,\n"
                + (activate ? "       active = true,\n" : "")
                + "       version = version + 1, updated_at = now() where id = :id\n";
        jdbc.update(sql, new MapSqlParameterSource("machine", machineId).addValue("start", Timestamp.from(start))
                .addValue("end", Timestamp.from(end)).addValue("id", r.getId()));
        realtime.machineChanged(r.getMachineId(), "MOVED_AWAY");
        realtime.machineChanged(machineId, "MOVED_IN");
        em.refresh(r);
        em.refresh(leg);
    }
}
