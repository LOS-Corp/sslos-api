package com.laundry.order;

import com.laundry.common.Search;
import com.laundry.common.error.BusinessException;
import com.laundry.store.StoreService;
import com.laundry.store.StoreSettings;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Quản lý vi phạm (§11.1): khách không đến hoặc hủy muộn đơn đặt trước. Chính sách tự động: đủ ngưỡng trong cửa sổ
 * thì phải trả 100% khi đặt trước trong thời gian phạt. Quản trị viên xem danh sách, và khi cần thì khóa hẳn quyền
 * đặt lịch (PUT /api/admin/users/{id}/booking-ban), hoặc miễn vi phạm cho đơn bị tính oan do lỗi hệ thống.
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "Admin · Vi phạm")
public class ViolationController {

    private final JdbcTemplate jdbc;
    private final StoreService store;
    private final Clock clock;
    private final BookingService booking;

    /**
     * recentCount: số lần vi phạm trong cửa sổ đang tính; prepayPenalty: đang bị buộc trả 100% theo chính sách;
     * bookingBannedUntil: đang bị khóa đặt lịch thủ công.
     */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ViolatorView {
        private final UUID userId;
        private final String fullName;
        private final String email;
        private final String phone;
        private final String accountStatus;
        private final long totalCount;
        private final long recentCount;
        private final long noShowCount;
        private final Instant lastViolationAt;
        private final boolean prepayPenalty;
        /** Phải trả đủ khi đặt trước tới lúc này; null khi {@link #prepayPenalty} là false (HT8-07). */
        private final Instant prepayPenaltyUntil;
        private final Instant bookingBannedUntil;
        private final String bookingBanReason;
        /** Khách đã xóa tài khoản: email, phone null, không khóa đặt lịch được nữa. */
        private final boolean accountDeleted;

        public ViolatorView(UUID userId, String fullName, String email, String phone, String accountStatus, long totalCount, long recentCount, long noShowCount, Instant lastViolationAt, Instant prepayPenaltyUntil, Instant bookingBannedUntil, String bookingBanReason, boolean accountDeleted) {
            this.userId = userId;
            this.fullName = fullName;
            this.email = email;
            this.phone = phone;
            this.accountStatus = accountStatus;
            this.totalCount = totalCount;
            this.recentCount = recentCount;
            this.noShowCount = noShowCount;
            this.lastViolationAt = lastViolationAt;
            this.prepayPenalty = prepayPenaltyUntil != null;
            this.prepayPenaltyUntil = prepayPenaltyUntil;
            this.bookingBannedUntil = bookingBannedUntil;
            this.bookingBanReason = bookingBanReason;
            this.accountDeleted = accountDeleted;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ViolationSummary {
        private final int threshold;
        private final int windowDays;
        private final int penaltyDays;
        private final long violators;
        private final long penalized;
        private final long banned;
        private final List<ViolatorView> items;

        public ViolationSummary(int threshold, int windowDays, int penaltyDays, long violators, long penalized, long banned, List<ViolatorView> items) {
            this.threshold = threshold;
            this.windowDays = windowDays;
            this.penaltyDays = penaltyDays;
            this.violators = violators;
            this.penalized = penalized;
            this.banned = banned;
            this.items = items;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ViolationOrder {
        private final UUID orderId;
        private final String code;
        private final String service;
        private final String cancellationKind;
        private final Instant scheduledStartAt;
        private final Instant cancelledAt;
        private final long paidAmount;
        private final String cancelReason;

        public ViolationOrder(UUID orderId, String code, String service, String cancellationKind, Instant scheduledStartAt, Instant cancelledAt, long paidAmount, String cancelReason) {
            this.orderId = orderId;
            this.code = code;
            this.service = service;
            this.cancellationKind = cancellationKind;
            this.scheduledStartAt = scheduledStartAt;
            this.cancelledAt = cancelledAt;
            this.paidAmount = paidAmount;
            this.cancelReason = cancelReason;
        }
    }

    @GetMapping("/api/admin/violations")
    @Operation(summary = "Khách có vi phạm (không đến, hủy muộn) hoặc đang bị khóa đặt lịch; q lọc theo tên/email/SĐT")
    @Transactional(readOnly = true)
    public ViolationSummary list(@RequestParam(required = false) String q,
                                 @RequestParam(defaultValue = "false") boolean onlyActive) {
        StoreSettings s = store.settings();
        Instant now = clock.instant();
        Instant windowStart = now.minus(Duration.ofDays(s.getViolationWindowDays()));
        Instant since = now.minus(Duration.ofDays(s.getViolationWindowDays() + s.getViolationPenaltyDays()));
        String like = Search.like(q);

        // Mốc thời gian các lần vi phạm của từng khách (cũ trước).
        final Map<UUID, List<Instant>> times = new HashMap<>();
        String timesSql = "select customer_id, cancelled_at from orders\n"
                + "where counts_as_violation and cancelled_at >= ? order by cancelled_at\n";
        RowCallbackHandler collectTimes = new RowCallbackHandler() {
            @Override
            public void processRow(ResultSet rs) throws SQLException {
                UUID customerId = rs.getObject(1, UUID.class);
                List<Instant> list = times.get(customerId);
                if (list == null) {
                    list = new ArrayList<>();
                    times.put(customerId, list);
                }
                list.add(rs.getTimestamp(2).toInstant());
            }
        };
        jdbc.query(timesSql, collectTimes, Timestamp.from(since));

        String rowsSql = "with v as (\n"
                + "    select customer_id,\n"
                + "           count(*) as total,\n"
                + "           count(*) filter (where cancelled_at >= ?) as recent,\n"
                + "           count(*) filter (where cancellation_kind = 'NO_SHOW') as no_shows,\n"
                + "           max(cancelled_at) as last_at\n"
                + "    from orders where counts_as_violation group by customer_id)\n"
                + "select u.id, u.full_name, case when u.deleted_at is null then u.email end,\n"
                + "       case when u.deleted_at is null then u.phone end, u.status,\n"
                + "       coalesce(v.total, 0), coalesce(v.recent, 0), coalesce(v.no_shows, 0),\n"
                + "       v.last_at, u.booking_banned_until, u.booking_ban_reason,\n"
                + "       u.deleted_at is not null\n"
                + "from users u left join v on v.customer_id = u.id\n"
                + "where (v.customer_id is not null or u.booking_banned_until > ?)\n"
                + "  and (" + Search.sql("u.full_name") + " like ? or lower(u.email) like ? or u.phone like ?)\n"
                + "order by coalesce(v.recent, 0) desc, v.last_at desc nulls last\n"
                + "limit 500\n";
        RowMapper<ViolatorView> violatorMapper = new RowMapper<ViolatorView>() {
            @Override
            public ViolatorView mapRow(ResultSet rs, int rowNum) throws SQLException {
                UUID id = rs.getObject(1, UUID.class);
                Timestamp banned = rs.getTimestamp(10);
                Instant bannedUntil;
                if (banned == null || !banned.toInstant().isAfter(now)) {
                    bannedUntil = null;
                } else {
                    bannedUntil = banned.toInstant();
                }
                List<Instant> customerTimes = times.getOrDefault(id, List.of());
                Instant penalty = ViolationPolicy.penaltyUntil(customerTimes, now,
                        s.getViolationThreshold(), s.getViolationWindowDays(), s.getViolationPenaltyDays());
                Timestamp last = rs.getTimestamp(9);
                String fullName = rs.getString(2);
                String email = rs.getString(3);
                String phone = rs.getString(4);
                String accountStatus = rs.getString(5);
                long total = rs.getLong(6);
                long recent = rs.getLong(7);
                long noShows = rs.getLong(8);
                Instant lastAt = last == null ? null : last.toInstant();
                String banReason = bannedUntil == null ? null : rs.getString(11);
                return new ViolatorView(id, fullName, email, phone, accountStatus, total, recent, noShows,
                        lastAt, penalty, bannedUntil, banReason, rs.getBoolean(12));
            }
        };
        List<ViolatorView> rows = jdbc.query(rowsSql, violatorMapper, Timestamp.from(windowStart), Timestamp.from(now),
                like, like, "%" + Search.phone(q) + "%");

        List<ViolatorView> items;
        if (onlyActive) {
            items = new ArrayList<>();
            for (ViolatorView r : rows) {
                if (r.isPrepayPenalty() || r.getBookingBannedUntil() != null
                        || r.getRecentCount() >= s.getViolationThreshold()) {
                    items.add(r);
                }
            }
        } else {
            items = rows;
        }
        long penalized = 0;
        long banned = 0;
        for (ViolatorView r : rows) {
            if (r.isPrepayPenalty()) {
                penalized++;
            }
            if (r.getBookingBannedUntil() != null) {
                banned++;
            }
        }
        return new ViolationSummary(s.getViolationThreshold(), s.getViolationWindowDays(), s.getViolationPenaltyDays(),
                rows.size(), penalized, banned, items);
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class WaiveBody {
        @NotBlank
        private final String reason;

        public WaiveBody(String reason) {
            this.reason = reason;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class WaiveResult {
        private final UUID orderId;
        private final String code;

        public WaiveResult(UUID orderId, String code) {
            this.orderId = orderId;
            this.code = code;
        }
    }

    @PostMapping("/api/admin/violations/orders/{orderId}/waive")
    @Operation(summary = "Miễn vi phạm do lỗi hệ thống: đơn thôi tính vi phạm (không hoàn tiền)")
    public WaiveResult waive(@PathVariable UUID orderId, @Valid @RequestBody WaiveBody body) {
        Order o = booking.waiveViolation(orderId, body.getReason());
        return new WaiveResult(o.getId(), o.getCode());
    }

    @GetMapping("/api/admin/violations/{userId}")
    @Operation(summary = "Các đơn tính vi phạm của một khách, mới nhất trước")
    @Transactional(readOnly = true)
    public List<ViolationOrder> orders(@PathVariable UUID userId) {
        Integer exists = jdbc.queryForObject("select count(*) from users where id = ?", Integer.class, userId);
        if (exists == null || exists == 0) {
            throw BusinessException.notFound("tài khoản");
        }
        String sql = "select id, code, service, cancellation_kind, scheduled_start_at, cancelled_at, paid_amount,\n"
                + "       cancel_reason\n"
                + "from orders where customer_id = ? and counts_as_violation order by cancelled_at desc limit 200\n";
        RowMapper<ViolationOrder> orderMapper = new RowMapper<ViolationOrder>() {
            @Override
            public ViolationOrder mapRow(ResultSet rs, int rowNum) throws SQLException {
                UUID orderId = rs.getObject(1, UUID.class);
                String code = rs.getString(2);
                String service = rs.getString(3);
                String cancellationKind = rs.getString(4);
                Instant scheduledStartAt = rs.getTimestamp(5).toInstant();
                Instant cancelledAt = rs.getTimestamp(6).toInstant();
                long paidAmount = rs.getLong(7);
                String cancelReason = rs.getString(8);
                return new ViolationOrder(orderId, code, service, cancellationKind, scheduledStartAt, cancelledAt,
                        paidAmount, cancelReason);
            }
        };
        return jdbc.query(sql, orderMapper, userId);
    }
}
