package com.laundry.security;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Access token còn dùng được không: chữ ký và hạn do {@link JwtService} kiểm; ở đây kiểm tài khoản còn hoạt động và
 * claim ver bằng users.token_version. Kết quả đọc DB được nhớ {@link #CACHE_MILLIS}; khi phiên bản tăng
 * ({@link SessionsEndedEvent}) thì bỏ nhớ ngay sau commit, nên token cũ bị từ chối ngay ở request kế tiếp.
 */
@Component
public class TokenGate {

    static final long CACHE_MILLIS = 30_000;

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final ConcurrentHashMap<UUID, Snapshot> cache = new ConcurrentHashMap<UUID, Snapshot>();

    public TokenGate(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** Trạng thái tài khoản tại một thời điểm đọc. */
    @Getter
    @EqualsAndHashCode
    @ToString
    static final class Snapshot {
        private final boolean active;
        private final int tokenVersion;
        private final boolean mustChangePassword;
        private final long loadedAt;

        Snapshot(boolean active, int tokenVersion, boolean mustChangePassword, long loadedAt) {
            this.active = active;
            this.tokenVersion = tokenVersion;
            this.mustChangePassword = mustChangePassword;
            this.loadedAt = loadedAt;
        }
    }

    /** true khi tài khoản còn hoạt động và token mang đúng phiên bản hiện tại. */
    public boolean accepts(Actor.User user) {
        if (user == null) {
            return false;
        }
        Snapshot s = snapshot(user.getId());
        return s != null && s.isActive() && s.getTokenVersion() == user.getTokenVersion();
    }

    /** Mật khẩu do người khác đặt, chưa đổi (V58): token hợp lệ nhưng chỉ được đổi mật khẩu, xem hồ sơ, đăng xuất. */
    public boolean mustChangePassword(Actor.User user) {
        Snapshot s = snapshot(user.getId());
        return s != null && s.isMustChangePassword();
    }

    @TransactionalEventListener(fallbackExecution = true)
    public void onSessionsEnded(SessionsEndedEvent event) {
        cache.remove(event.getUserId());
    }

    private Snapshot snapshot(UUID userId) {
        long now = clock.millis();
        Snapshot cached = cache.get(userId);
        if (cached != null && now - cached.getLoadedAt() < CACHE_MILLIS) {
            return cached;
        }
        List<Snapshot> rows = jdbc.query("select status, token_version, must_change_password from users where id = ?",
                new RowMapper<Snapshot>() {
                    @Override
                    public Snapshot mapRow(ResultSet rs, int rowNum) throws SQLException {
                        return new Snapshot("ACTIVE".equals(rs.getString("status")), rs.getInt("token_version"),
                                rs.getBoolean("must_change_password"), now);
                    }
                }, userId);
        if (rows.isEmpty()) {
            cache.remove(userId);
            return null;
        }
        Snapshot fresh = rows.get(0);
        cache.put(userId, fresh);
        return fresh;
    }
}
