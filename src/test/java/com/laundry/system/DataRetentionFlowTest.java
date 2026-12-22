package com.laundry.system;

import com.laundry.user.User;
import com.laundry.user.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** TK-29 trên PostgreSQL thật: xóa đúng dòng, không vướng khóa ngoại. Mỗi test tự hoàn tác dữ liệu. */
@SpringBootTest(properties = {"app.mqtt.enabled=false", "app.jobs.enabled=false"})
@Transactional
class DataRetentionFlowTest {

    static final Instant NOW = Instant.now();

    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    UserRepository users;
    DataRetentionJob job;
    UUID user;

    @BeforeEach
    void setup() {
        job = new DataRetentionJob(jdbc, Clock.fixed(NOW, ZoneOffset.UTC));
        User u = new User();
        u.setEmail("tk29-" + UUID.randomUUID() + "@test.local");
        u.setFullName("Khách TK29");
        u.setPhone("+8490" + (1_000_000 + new java.util.Random().nextInt(8_999_999)));
        u.setPasswordHash("x");
        user = users.saveAndFlush(u).getId();
    }

    private static Timestamp daysAgo(Integer days) {
        return days == null ? null : Timestamp.from(NOW.minus(Duration.ofDays(days)));
    }

    private UUID session(Integer revokedDaysAgo, int expiredDaysAgo, UUID replacedBy) {
        UUID id = UUID.randomUUID();
        jdbc.update("insert into refresh_tokens (id, user_id, token_hash, family_id, expires_at, revoked_at, replaced_by) values (?, ?, ?, ?, ?, ?, ?)",
                id, user, id.toString(), UUID.randomUUID(), daysAgo(expiredDaysAgo), daysAgo(revokedDaysAgo), replacedBy);
        return id;
    }

    private UUID notice(String status, int days, UUID orderId) {
        UUID id = UUID.randomUUID();
        jdbc.update("insert into notifications (id, user_id, order_id, type, channel, scheduled_at, status, dedupe_key) values (?, ?, ?, 'ORDER_CONFIRMED', 'IN_APP', ?, ?, ?)",
                id, user, orderId, daysAgo(days), status, "tk29:" + id);
        return id;
    }

    private UUID order(String status) {
        UUID id = UUID.randomUUID();
        jdbc.update("insert into orders (id, code, qr_token_hash, channel, service, customer_id, status, scheduled_start_at, hold_expires_at,"
                        + " checkin_opens_at, checkin_deadline_at, policy_snapshot, total_amount, deposit_amount)"
                        + " values (?, ?, ?, 'APP', 'WASH', ?, ?, now(), now(), now(), now(), '{}'::jsonb, 0, 0)",
                id, com.laundry.common.Tokens.orderCode(), id.toString(), user, status);
        return id;
    }

    private boolean exists(String table, UUID id) {
        return jdbc.queryForObject("select count(*) from " + table + " where id = ?", Integer.class, id) == 1;
    }

    private String login(int days) {
        String email = UUID.randomUUID() + "@tk29.test";
        jdbc.update("insert into login_events (email, success, occurred_at) values (?, true, now() - make_interval(days => ?))", email, days);
        return email;
    }

    private int logins(String email) {
        return jdbc.queryForObject("select count(*) from login_events where email = ?", Integer.class, email);
    }

    @Test
    void loginHistoryGoesAfterAHundredAndEightyDays() {
        String old = login(181);
        String recent = login(179);
        job.purgeLoginEvents();
        assertThat(logins(old)).isZero();
        assertThat(logins(recent)).isEqualTo(1);
    }

    @Test
    void recentLoginHistoryCannotBeDeleted() {
        String recent = login(179);
        assertThatThrownBy(() -> jdbc.update("delete from login_events where email = ?", recent)).hasMessageContaining("append-only");
    }

    @Test
    void loginHistoryCannotBeChangedHoweverOld() {
        String old = login(181);
        assertThatThrownBy(() -> jdbc.update("update login_events set success = true where email = ?", old)).hasMessageContaining("append-only");
    }

    @Test
    void sessionsGoThirtyDaysAfterTheyEnd() {
        UUID next = session(31, 25, null);
        UUID rotated = session(38, 31, next);
        UUID expired = session(null, 31, null);
        UUID recentlyRevoked = session(29, 22, null);
        UUID live = session(null, -7, null);
        job.purgeSessions();
        assertThat(exists("refresh_tokens", next)).isFalse();
        assertThat(exists("refresh_tokens", rotated)).isFalse();
        assertThat(exists("refresh_tokens", expired)).isFalse();
        assertThat(exists("refresh_tokens", recentlyRevoked)).isTrue();
        assertThat(exists("refresh_tokens", live)).isTrue();
    }

    @Test
    void finishedNoticesGoAfterNinetyDaysUnlessTheOrderIsStillOpen() {
        UUID sent = notice("SENT", 91, null);
        UUID failed = notice("FAILED", 91, null);
        UUID cancelled = notice("CANCELLED", 91, order("COMPLETED"));
        UUID recent = notice("SENT", 89, null);
        UUID waiting = notice("PENDING", 91, null);
        UUID openOrder = notice("SENT", 91, order("IN_PROGRESS"));
        job.purgeNotifications();
        assertThat(exists("notifications", sent)).isFalse();
        assertThat(exists("notifications", failed)).isFalse();
        assertThat(exists("notifications", cancelled)).isFalse();
        assertThat(exists("notifications", recent)).isTrue();
        assertThat(exists("notifications", waiting)).isTrue();
        assertThat(exists("notifications", openOrder)).isTrue();
    }
}
