package com.laundry.security;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Access token chỉ dùng được khi tài khoản còn hoạt động và ver đúng phiên bản hiện tại. */
class TokenGateTest {

    final UUID userId = UUID.randomUUID();
    final MutableClock clock = new MutableClock(Instant.parse("2026-12-05T03:00:00Z"));
    final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    final TokenGate gate = new TokenGate(jdbc, clock);
    final JwtService jwt = new JwtService("0123456789abcdef0123456789abcdef-test", "laundry", 900, clock);
    String status = "ACTIVE";
    int version = 0;
    boolean mustChange = false;

    TokenGateTest() throws Exception {
        when(jdbc.query(anyString(), any(RowMapper.class), eq(userId))).thenAnswer(inv -> {
            RowMapper<?> mapper = inv.getArgument(1);
            ResultSet rs = mock(ResultSet.class);
            when(rs.getString("status")).thenReturn(status);
            when(rs.getInt("token_version")).thenReturn(version);
            when(rs.getBoolean("must_change_password")).thenReturn(mustChange);
            return List.of(mapper.mapRow(rs, 0));
        });
    }

    @Test
    void tokenCarriesVersionAndOldTokensWithoutItCountAsZero() {
        Actor.User parsed = jwt.parse(jwt.issue(userId, "a@b.vn", Set.of(Role.CUSTOMER), 7));
        assertThat(parsed.getTokenVersion()).isEqualTo(7);
        assertThat(jwt.parse(jwt.issue(userId, "a@b.vn", Set.of(Role.CUSTOMER))).getTokenVersion()).isZero();
    }

    @Test
    void acceptsCurrentVersionOnly() {
        version = 2;
        assertThat(gate.accepts(user(2))).isTrue();
        assertThat(gate.accepts(user(1))).isFalse();
    }

    @Test
    void lockedOrMissingAccountIsRejected() {
        status = "LOCKED";
        assertThat(gate.accepts(user(0))).isFalse();
        assertThat(gate.accepts(new Actor.User(UUID.randomUUID(), "x@y.vn", Set.of(Role.STAFF), 0))).isFalse();
        assertThat(gate.accepts(null)).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void bumpTakesEffectAtOnceThroughTheEvent() {
        assertThat(gate.accepts(user(0))).isTrue();
        assertThat(gate.accepts(user(0))).isTrue();
        verify(jdbc, times(1)).query(anyString(), any(RowMapper.class), eq(userId));

        version = 1;
        gate.onSessionsEnded(new SessionsEndedEvent(userId));
        assertThat(gate.accepts(user(0))).isFalse();
        assertThat(gate.accepts(user(1))).isTrue();
    }

    /** HT8-12: đổi mật khẩu xong (kèm chấm dứt phiên cũ) thì hết bị chặn ngay, không chờ cache. */
    @Test
    void mustChangePasswordFollowsTheAccount() {
        mustChange = true;
        assertThat(gate.accepts(user(0))).isTrue();
        assertThat(gate.mustChangePassword(user(0))).isTrue();
        mustChange = false;
        gate.onSessionsEnded(new SessionsEndedEvent(userId));
        assertThat(gate.mustChangePassword(user(0))).isFalse();
    }

    @Test
    void cacheExpiresSoChangesMadeElsewhereAreSeen() {
        assertThat(gate.accepts(user(0))).isTrue();
        status = "DISABLED";
        clock.advanceMillis(TokenGate.CACHE_MILLIS + 1);
        assertThat(gate.accepts(user(0))).isFalse();
    }

    private Actor.User user(int ver) {
        return new Actor.User(userId, "a@b.vn", Set.of(Role.CUSTOMER), ver);
    }

    static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advanceMillis(long millis) {
            now = now.plusMillis(millis);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
