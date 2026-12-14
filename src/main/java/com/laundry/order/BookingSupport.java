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
import java.util.List;
import java.util.Optional;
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
        Optional<MachineReservation> found = reservations.findById(leg.getReservationId());
        if (found.isPresent()) {
            MachineReservation r = found.get();
            r.setActive(false);
            reservations.saveAndFlush(r);
            realtime.machineChanged(r.getMachineId(), "RELEASED");
        }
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
