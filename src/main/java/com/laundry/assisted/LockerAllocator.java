package com.laundry.assisted;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.order.QrCodes;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Giữ / nhả ngăn tủ cho đơn giặt hộ và phát vé QR (§13). Một ngăn chỉ thuộc một phiếu đang hiệu lực
 * ({@code ends_at} để trống = giữ tới khi nhả); EXCLUDE constraint ở DB là lớp chặn cuối.
 * Gọi trong transaction đã khóa lịch ({@code BookingSupport.lockSchedule}).
 */
@Component
@RequiredArgsConstructor
public class LockerAllocator {

    private final JdbcTemplate jdbc;
    private final LockerAssignmentRepository assignments;
    private final QrCodes qr;
    private final com.laundry.realtime.RealtimePublisher realtime;
    private final com.laundry.device.DeviceCommandService devices;
    private final Clock clock;

    /**
     * Ngăn đang dùng được, thuộc tủ đã gắn bo, và không có phiếu giữ nào còn hiệu lực. Ưu tiên tủ có bo đang online
     * (khách ra kiosk là mở được ngay); mọi tủ đều mất kết nối thì vẫn giữ ngăn ở tủ đầu tiên (đơn đặt trước, tới giờ
     * gửi đồ tủ có thể đã online lại; nếu chưa, kiosk báo gặp nhân viên).
     */
    public UUID freeCompartment() {
        // Ngăn trống đầu tiên của từng tủ.
        String sql = "select distinct on (l.code) l.id, c.id from locker_compartments c\n"
                + "join lockers l on l.id = c.locker_id\n"
                + "join devices d on d.locker_id = l.id and d.link_state = 'BOUND'\n"
                + "where c.admin_status = 'ACTIVE' and l.admin_status = 'ACTIVE'\n"
                + "  and not exists (select 1 from locker_assignments a where a.compartment_id = c.id and a.active)\n"
                + "order by l.code, c.compartment_no\n";
        List<UUID[]> perLocker = jdbc.query(sql, new RowMapper<UUID[]>() {
            @Override
            public UUID[] mapRow(ResultSet rs, int rowNum) throws SQLException {
                UUID lockerId = rs.getObject(1, UUID.class);
                UUID compartmentId = rs.getObject(2, UUID.class);
                return new UUID[]{lockerId, compartmentId};
            }
        });
        if (perLocker.isEmpty()) throw new BusinessException(ErrorCode.MACHINE_UNAVAILABLE, "Tủ locker đã hết ngăn trống");
        // Tủ đầu tiên có bo online; không có tủ nào online thì lấy tủ đầu tiên.
        UUID[] chosen = null;
        for (UUID[] p : perLocker) {
            if (devices.isLockerOnline(p[0])) {
                chosen = p;
                break;
            }
        }
        if (chosen == null) {
            chosen = perLocker.get(0);
        }
        return chosen[1];
    }

    /** Số ngăn còn trống (để hiện cho khách trước khi đặt). */
    public int freeCount() {
        String sql = "select count(*) from locker_compartments c\n"
                + "join lockers l on l.id = c.locker_id\n"
                + "join devices d on d.locker_id = l.id and d.link_state = 'BOUND'\n"
                + "where c.admin_status = 'ACTIVE' and l.admin_status = 'ACTIVE'\n"
                + "  and not exists (select 1 from locker_assignments a where a.compartment_id = c.id and a.active)\n";
        Integer n = jdbc.queryForObject(sql, Integer.class);
        return n == null ? 0 : n;
    }

    /** Giữ một ngăn trống cho đơn từ {@code startsAt}, vé có hiệu lực trong [validFrom, validUntil]. */
    @Transactional(propagation = Propagation.MANDATORY)
    public LockerAssignment assign(UUID orderId, LockerAssignment.Purpose purpose, Instant startsAt, Instant validFrom,
                                   Instant validUntil) {
        LockerAssignment a = new LockerAssignment();
        a.setCompartmentId(freeCompartment());
        a.setOrderId(orderId);
        a.setPurpose(purpose);
        a.setTicketTokenHash(QrCodes.hash(qr.lockerTicketToken(a.getId())));
        a.setStartsAt(startsAt);
        a.setValidFrom(validFrom);
        a.setValidUntil(validUntil);
        realtime.compartmentChanged(a.getCompartmentId(), "ASSIGNED");
        return assignments.saveAndFlush(a);
    }

    /** Nhả phiếu: ngăn trống trở lại, vé hết hiệu lực. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void release(LockerAssignment a) {
        if (!a.isActive()) return;
        Instant now = clock.instant();
        a.setActive(false);
        a.setReleasedAt(now);
        if (a.getEndsAt() == null) a.setEndsAt(now.isAfter(a.getStartsAt()) ? now : a.getStartsAt().plusSeconds(1));
        assignments.saveAndFlush(a);
        realtime.compartmentChanged(a.getCompartmentId(), "RELEASED");
    }

    /** Nhả mọi phiếu còn hiệu lực của đơn (đơn bị hủy / hết giữ chỗ / quá hạn gửi đồ). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void releaseAll(UUID orderId) {
        List<LockerAssignment> active = assignments.findByOrderIdAndActiveTrue(orderId);
        for (LockerAssignment a : active) {
            release(a);
        }
    }

    /** Đơn kết thúc trước khi hoàn tất (hủy, hết giữ chỗ, không gửi đồ): nhả ngăn và đánh dấu đơn giặt hộ đã hủy. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void onOrderClosed(UUID orderId) {
        releaseAll(orderId);
        String sql = "update laundry_jobs set stage = 'CANCELLED', updated_at = ?, version = version + 1\n"
                + "where order_id = ? and stage not in ('PICKED_UP', 'CANCELLED', 'UNCLAIMED')\n";
        jdbc.update(sql, Timestamp.from(clock.instant()), orderId);
    }

    /** Ngăn đang giữ: mã tủ + số ngăn + id tủ. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Place {
        private final UUID lockerId;
        private final String lockerCode;
        private final int compartmentNo;

        public Place(UUID lockerId, String lockerCode, int compartmentNo) {
            this.lockerId = lockerId;
            this.lockerCode = lockerCode;
            this.compartmentNo = compartmentNo;
        }

        public String label() {
            return lockerCode + "-" + compartmentNo;
        }
    }

    public Place place(UUID compartmentId) {
        String sql = "select l.id, l.code, c.compartment_no from locker_compartments c join lockers l on l.id = c.locker_id\n"
                + "where c.id = ?\n";
        return jdbc.queryForObject(sql, new RowMapper<Place>() {
            @Override
            public Place mapRow(ResultSet rs, int rowNum) throws SQLException {
                UUID lockerId = rs.getObject(1, UUID.class);
                String lockerCode = rs.getString(2);
                int compartmentNo = rs.getInt(3);
                return new Place(lockerId, lockerCode, compartmentNo);
            }
        }, compartmentId);
    }
}
