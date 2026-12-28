package com.laundry.assisted;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.order.QrCodes;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Giữ / nhả ngăn tủ cho đơn giặt hộ (và đồ bỏ quên) và phát vé QR (§13). Một ngăn chỉ thuộc một phiếu đang hiệu lực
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
     * Ngăn trống đầu tiên ở tủ đang kết nối (khách đứng ở tủ là mở được ngay). Không giữ ngăn ở tủ mất kết nối: mọi tủ mất
     * kết nối và tủ đã đầy là hai lỗi khác nhau để khách biết nên gặp nhân viên hay quay lại sau.
     */
    public UUID freeCompartment() {
        UUID[] chosen = firstOnline(freePerLocker());
        if (chosen != null) return chosen[1];
        if (!anyLockerOnline()) {
            throw new BusinessException(ErrorCode.DEVICE_NOT_CONNECTED, "Tủ đang mất kết nối, mời gặp nhân viên");
        }
        throw new BusinessException(ErrorCode.MACHINE_UNAVAILABLE, "Tủ đang hết ngăn trống, vui lòng thử lại sau");
    }

    /** Có ít nhất một tủ đang dùng được và đang kết nối (không xét còn ngăn trống hay không). */
    public boolean anyLockerOnline() {
        return !onlineLockers().isEmpty();
    }

    private UUID[] firstOnline(List<UUID[]> perLocker) {
        for (UUID[] p : perLocker) {
            if (devices.isLockerOnline(p[0])) {
                return p;
            }
        }
        return null;
    }

    /** Ngăn trống đầu tiên của từng tủ: {id tủ, id ngăn}. */
    private List<UUID[]> freePerLocker() {
        String sql = "select distinct on (l.code) l.id, c.id from locker_compartments c\n"
                + "join lockers l on l.id = c.locker_id\n"
                + "join devices d on d.locker_id = l.id and d.link_state = 'BOUND'\n"
                + "where c.admin_status = 'ACTIVE' and l.admin_status = 'ACTIVE'\n"
                + "  and not exists (select 1 from locker_assignments a where a.compartment_id = c.id and a.active)\n"
                + "order by l.code, c.compartment_no\n";
        return jdbc.query(sql, new RowMapper<UUID[]>() {
            @Override
            public UUID[] mapRow(ResultSet rs, int rowNum) throws SQLException {
                UUID lockerId = rs.getObject(1, UUID.class);
                UUID compartmentId = rs.getObject(2, UUID.class);
                return new UUID[]{lockerId, compartmentId};
            }
        });
    }

    /**
     * Vì sao lúc này chưa cất thêm đồ bỏ quên vào tủ được; null = cất được. Đồ bỏ quên dùng nhiều nhất một nửa số ngăn của
     * các tủ đang kết nối, phần còn lại luôn dành cho giặt hộ (quyết định 13/12/2026).
     */
    public String foundItemRefusal() {
        int connected = 0;
        for (int[] locker : onlineLockers()) connected += locker[0];
        if (connected == 0) return "Tủ đồ đang mất kết nối";
        int limit = connected / 2;
        if (limit == 0) return "Tủ chỉ còn 1 ngăn, để dành cho giặt hộ";
        Integer used = jdbc.queryForObject("select count(*) from locker_assignments where active and purpose = 'FOUND_ITEM'",
                Integer.class);
        if (used != null && used >= limit) {
            return "Đồ bỏ quên đã dùng hết phần ngăn cho phép (" + used + "/" + limit + " ngăn)";
        }
        return firstOnline(freePerLocker()) == null ? "Tủ đồ đã hết ngăn trống" : null;
    }

    /** Số ngăn khách đặt được ngay lúc này: ngăn trống ở các tủ đang kết nối. */
    public int freeCount() {
        int free = 0;
        for (int[] locker : onlineLockers()) free += locker[1];
        return free;
    }

    /** {số ngăn dùng được, số ngăn còn trống} của từng tủ đang dùng được và đang kết nối. */
    private List<int[]> onlineLockers() {
        String sql = "select l.id, count(*), count(*) filter (where not exists (select 1 from locker_assignments a\n"
                + "  where a.compartment_id = c.id and a.active)) from locker_compartments c\n"
                + "join lockers l on l.id = c.locker_id\n"
                + "join devices d on d.locker_id = l.id and d.link_state = 'BOUND'\n"
                + "where c.admin_status = 'ACTIVE' and l.admin_status = 'ACTIVE' group by l.id\n";
        List<int[]> online = new ArrayList<>();
        jdbc.query(sql, new RowCallbackHandler() {
            @Override
            public void processRow(ResultSet rs) throws SQLException {
                if (devices.isLockerOnline(rs.getObject(1, UUID.class))) {
                    online.add(new int[]{rs.getInt(2), rs.getInt(3)});
                }
            }
        });
        return online;
    }

    /** Ngăn đang ngừng dùng, hoặc tủ của ngăn đang bảo trì / ngừng dùng (người đặt, không phải mất kết nối). */
    public boolean outOfService(UUID compartmentId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("select c.admin_status <> 'ACTIVE' or l.admin_status <> 'ACTIVE'\n"
                + "from locker_compartments c join lockers l on l.id = c.locker_id where c.id = ?\n", Boolean.class, compartmentId));
    }

    /**
     * Ngăn đang giữ không dùng được (tủ mất kết nối, ngăn ngừng dùng, tủ bảo trì): chuyển phiếu sang ngăn trống ở tủ đang
     * kết nối, vé QR giữ nguyên. Chỉ dùng cho phiếu chưa từng mở ngăn (ngăn cũ chắc chắn chưa có đồ). Trả về false khi ngăn
     * đang giữ vẫn dùng được hoặc không còn ngăn nào để chuyển.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean moveToUsableCompartment(LockerAssignment a) {
        if (a.getOpenCount() > 0) return false;
        if (!outOfService(a.getCompartmentId()) && devices.isLockerOnline(place(a.getCompartmentId()).getLockerId())) return false;
        UUID[] chosen = firstOnline(freePerLocker());
        if (chosen == null) return false;
        UUID old = a.getCompartmentId();
        a.setCompartmentId(chosen[1]);
        assignments.saveAndFlush(a);
        realtime.compartmentChanged(old, "RELEASED");
        realtime.compartmentChanged(chosen[1], "ASSIGNED");
        return true;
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
        issueOtp(a);
        a.setStartsAt(startsAt);
        a.setValidFrom(validFrom);
        a.setValidUntil(validUntil);
        realtime.compartmentChanged(a.getCompartmentId(), "ASSIGNED");
        return assignments.saveAndFlush(a);
    }

    /**
     * Gắn mã mở tủ 6 số cho vé gửi / nhận đồ (vé đồ bỏ quên không có). Mã trùng một vé đang hiệu lực khác thì lấy biến thể
     * kế tiếp; index duy nhất partial ở DB là lớp chặn cuối.
     */
    public void issueOtp(LockerAssignment a) {
        if (a.getPurpose() == LockerAssignment.Purpose.FOUND_ITEM) return;
        for (int v = 0; v < QrCodes.LOCKER_OTP_VARIANTS; v++) {
            String hash = qr.lockerOtpHash(qr.lockerOtp(a.getId(), v));
            if (!assignments.existsByOtpHashAndActiveTrue(hash)) {
                a.setOtpHash(hash);
                return;
            }
        }
        // Không còn biến thể nào trống (gần như không thể): vé vẫn mở bằng QR.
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

    /** Nhả mọi phiếu giặt hộ còn hiệu lực của đơn (đơn bị hủy / hết giữ chỗ / quá hạn gửi đồ). Ngăn giữ đồ bỏ quên thì không. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void releaseAll(UUID orderId) {
        List<LockerAssignment> active = assignments.findByOrderIdAndActiveTrue(orderId);
        for (LockerAssignment a : active) {
            if (a.getPurpose() != LockerAssignment.Purpose.FOUND_ITEM) release(a);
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

    /** Nhãn ngăn ({@link Place#label}) của nhiều ngăn, đọc một lần cho màn danh sách. */
    public Map<UUID, String> labels(Collection<UUID> compartmentIds) {
        Map<UUID, String> result = new HashMap<>();
        if (compartmentIds.isEmpty()) return result;
        String sql = "select c.id, l.id, l.code, c.compartment_no from locker_compartments c join lockers l on l.id = c.locker_id\n"
                + "where c.id in (" + String.join(",", Collections.nCopies(compartmentIds.size(), "?")) + ")\n";
        jdbc.query(sql, (RowCallbackHandler) rs -> result.put(rs.getObject(1, UUID.class),
                new Place(rs.getObject(2, UUID.class), rs.getString(3), rs.getInt(4)).label()), compartmentIds.toArray());
        return result;
    }
}
