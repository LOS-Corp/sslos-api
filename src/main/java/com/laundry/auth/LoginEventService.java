package com.laundry.auth;

import com.laundry.common.Search;
import com.laundry.common.PageResponse;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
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
 * Lịch sử đăng nhập (Audit Logs → Đăng nhập): mọi lần đăng nhập, kể cả sai mật khẩu hoặc tài khoản bị khóa.
 * Ghi trong transaction riêng: lần thất bại vẫn được lưu dù thao tác đăng nhập bị hủy.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class LoginEventService {

    /** TOO_MANY_ATTEMPTS: bị chặn vì đang tạm khóa sau nhiều lần sai mật khẩu ({@link LoginThrottle}). */
    public enum Failure { UNKNOWN_EMAIL, WRONG_PASSWORD, ACCOUNT_LOCKED, EMAIL_NOT_VERIFIED, TOO_MANY_ATTEMPTS }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class LoginEventView {
        private final long id;
        private final Instant occurredAt;
        private final UUID userId;
        private final String fullName;
        private final String email;
        private final boolean success;
        private final String failureReason;
        private final String ipAddress;
        private final String userAgent;

        public LoginEventView(long id, Instant occurredAt, UUID userId, String fullName, String email, boolean success, String failureReason, String ipAddress, String userAgent) {
            this.id = id;
            this.occurredAt = occurredAt;
            this.userId = userId;
            this.fullName = fullName;
            this.email = email;
            this.success = success;
            this.failureReason = failureReason;
            this.ipAddress = ipAddress;
            this.userAgent = userAgent;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class LoginStats {
        private final long success24h;
        private final long failed24h;
        private final long distinctUsers24h;
        private final long suspiciousIps24h;

        public LoginStats(long success24h, long failed24h, long distinctUsers24h, long suspiciousIps24h) {
            this.success24h = success24h;
            this.failed24h = failed24h;
            this.distinctUsers24h = distinctUsers24h;
            this.suspiciousIps24h = suspiciousIps24h;
        }
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(UUID userId, String email, Failure failure, String ip, String userAgent) {
        try {
            jdbc.update("insert into login_events (user_id, email, success, failure_reason, ip_address, user_agent, occurred_at)\n"
                    + "values (?, ?, ?, ?, ?, ?, ?)\n",
                    userId, normalize(email), failure == null,
                    failure == null ? null : failure.name(), truncate(ip, 45), truncate(userAgent, 255),
                    Timestamp.from(clock.instant()));
        } catch (RuntimeException e) {
            // Không để lỗi ghi nhật ký chặn đăng nhập.
            log.warn("Could not record login event for {}: {}", email, e.getMessage());
        }
    }

    /**
     * Các lần sai mật khẩu ({@code WRONG_PASSWORD}) của tài khoản từ {@code since}, dùng index ix_login_events_user.
     * Không tính TOO_MANY_ATTEMPTS: lần bị chặn trong lúc khóa không kéo dài khóa ({@link LoginThrottle}).
     */
    @Transactional(readOnly = true)
    public List<Instant> recentFailures(UUID userId, Instant since) {
        return jdbc.query("select occurred_at from login_events\n"
                        + "where user_id = ? and occurred_at >= ? and failure_reason = 'WRONG_PASSWORD'\n"
                        + "order by occurred_at desc limit 100\n",
                new RowMapper<Instant>() {
                    @Override
                    public Instant mapRow(ResultSet rs, int rowNum) throws SQLException {
                        return rs.getTimestamp(1).toInstant();
                    }
                }, userId, Timestamp.from(since));
    }

    /** Các lần đăng nhập bằng một email không có tài khoản từ {@code since}, đếm như {@link #recentFailures} (HT8-01). */
    @Transactional(readOnly = true)
    public List<Instant> recentUnknownEmailFailures(String email, Instant since) {
        return jdbc.query("select occurred_at from login_events\n"
                        + "where email = ? and occurred_at >= ? and failure_reason = 'UNKNOWN_EMAIL'\n"
                        + "order by occurred_at desc limit 100\n",
                (rs, n) -> rs.getTimestamp(1).toInstant(), normalize(email), Timestamp.from(since));
    }

    /** Lúc hết khóa đăng nhập tạm của từng tài khoản đang bị khóa ({@link LoginThrottle}); tài khoản không khóa thì không có. */
    @Transactional(readOnly = true)
    public Map<UUID, Instant> lockedUntil(Collection<UUID> userIds) {
        Map<UUID, Instant> locked = new HashMap<>();
        if (userIds.isEmpty()) return locked;
        Instant now = clock.instant();
        Map<UUID, List<Instant>> failures = new HashMap<>();
        List<Object> args = new ArrayList<>(userIds);
        args.add(Timestamp.from(now.minus(LoginThrottle.LOOKBACK)));
        jdbc.query("select e.user_id, e.occurred_at from login_events e join users u on u.id = e.user_id\n"
                        + "where e.user_id in (" + String.join(",", Collections.nCopies(userIds.size(), "?")) + ")\n"
                        + "  and e.occurred_at >= ? and e.failure_reason = 'WRONG_PASSWORD'\n"
                        + "  and (u.password_changed_at is null or e.occurred_at >= u.password_changed_at)\n",
                (RowCallbackHandler) rs -> failures.computeIfAbsent(rs.getObject(1, UUID.class), id -> new ArrayList<>())
                        .add(rs.getTimestamp(2).toInstant()), args.toArray());
        failures.forEach((id, times) -> LoginThrottle.lockedUntil(times, now).ifPresent(until -> locked.put(id, until)));
        return locked;
    }

    @Transactional(readOnly = true)
    public PageResponse<LoginEventView> search(String q, Boolean success, UUID userId, int page, int size) {
        int limit = Math.min(Math.max(size, 1), 200);
        int offset = Math.max(page, 0) * limit;
        StringBuilder where = new StringBuilder(" where true");
        List<Object> args = new ArrayList<>();
        if (q != null && !q.isBlank()) {
            where.append(" and (lower(e.email) like ? or e.ip_address like ? or " + Search.sql("u.full_name") + " like ?)");
            String like = Search.like(q);
            args.add(like);
            args.add(like);
            args.add(like);
        }
        if (success != null) {
            where.append(" and e.success = ?");
            args.add(success);
        }
        if (userId != null) {
            where.append(" and e.user_id = ?");
            args.add(userId);
        }
        String from = " from login_events e left join users u on u.id = e.user_id";
        Long total = jdbc.queryForObject("select count(*)" + from + where, Long.class, args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(limit);
        pageArgs.add(offset);
        List<LoginEventView> items = jdbc.query("select e.id, e.occurred_at, e.user_id, u.full_name, e.email, e.success, e.failure_reason,\n"
                + "       e.ip_address, e.user_agent" + from + where + " order by e.id desc limit ? offset ?",
                new RowMapper<LoginEventView>() {
                    @Override
                    public LoginEventView mapRow(ResultSet rs, int rowNum) throws SQLException {
                        return new LoginEventView(rs.getLong(1), rs.getTimestamp(2).toInstant(),
                                rs.getObject(3, UUID.class), rs.getString(4), rs.getString(5), rs.getBoolean(6),
                                rs.getString(7), rs.getString(8), rs.getString(9));
                    }
                }, pageArgs.toArray());
        long totalItems = total == null ? 0 : total;
        return new PageResponse<>(items, Math.max(page, 0), limit, totalItems, (int) Math.ceil(totalItems / (double) limit));
    }

    /** suspiciousIps24h: IP sai mật khẩu từ 5 lần trở lên trong 24 giờ. */
    @Transactional(readOnly = true)
    public LoginStats stats() {
        Timestamp since = Timestamp.from(clock.instant().minusSeconds(86_400));
        return jdbc.queryForObject("select count(*) filter (where success),\n"
                + "       count(*) filter (where not success),\n"
                + "       count(distinct user_id) filter (where success),\n"
                + "       (select count(*) from (select ip_address from login_events\n"
                + "                              where not success and occurred_at >= ? and ip_address is not null\n"
                + "                              group by ip_address having count(*) >= 5) s)\n"
                + "from login_events where occurred_at >= ?\n", new RowMapper<LoginStats>() {
            @Override
            public LoginStats mapRow(ResultSet rs, int rowNum) throws SQLException {
                return new LoginStats(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4));
            }
        }, since, since);
    }

    /** Email như lưu trong nhật ký. */
    private static String normalize(String email) {
        return truncate(email.trim().toLowerCase(), 254);
    }

    private static String truncate(String value, int max) {
        return value == null ? null : value.substring(0, Math.min(max, value.length()));
    }
}
