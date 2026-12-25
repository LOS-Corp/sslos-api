package com.laundry.auth;

import com.laundry.audit.AuditService;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.notification.EmailSender;
import com.laundry.security.Actor;
import com.laundry.security.JwtService;
import com.laundry.security.Role;
import com.laundry.security.SessionsEndedEvent;
import com.laundry.security.TokenGate;
import com.laundry.user.User;
import com.laundry.user.UserRepository;
import com.laundry.user.UserService;
import com.laundry.wallet.WalletService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.sql.ResultSet;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Đổi mật khẩu, đặt lại mật khẩu, đăng xuất, khóa tài khoản, đổi vai trò: token truy cập đã cấp bị từ chối ngay,
 * refresh token bị thu hồi; token cấp sau đó dùng bình thường.
 */
class SessionEndTest {

    final Clock clock = Clock.fixed(Instant.parse("2026-12-05T03:00:00Z"), ZoneOffset.UTC);
    final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(4);
    final UserRepository users = mock(UserRepository.class);
    final RefreshTokenRepository refreshTokens = mock(RefreshTokenRepository.class);
    final PasswordResetTokenRepository resetTokens = mock(PasswordResetTokenRepository.class);
    final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    final TokenGate gate = new TokenGate(jdbc, clock);
    final JwtService jwt = new JwtService("0123456789abcdef0123456789abcdef-test", "laundry", 900, clock);
    final UserService userService = new UserService(users, refreshTokens, resetTokens, encoder, mock(WalletService.class),
            mock(AuditService.class), clock, events);
    final AuthService auth = new AuthService(users, userService, refreshTokens, resetTokens,
            encoder, jwt, mock(EmailSender.class), mock(LoginEventService.class), mock(EmailVerificationService.class),
            mock(com.laundry.audit.AuditService.class), clock);
    final User user = new User();

    SessionEndTest() throws Exception {
        user.setFullName("An");
        user.setEmail("an@gmail.com");
        user.setPasswordHash(encoder.encode("OldPass1"));
        user.setEmailVerifiedAt(clock.instant());
        user.getRoles().add(Role.STAFF);
        when(users.findByEmail("an@gmail.com")).thenReturn(Optional.of(user));
        when(users.findById(user.getId())).thenReturn(Optional.of(user));
        // "DB" của TokenGate là chính đối tượng user.
        when(jdbc.query(anyString(), any(RowMapper.class), eq(user.getId()))).thenAnswer(inv -> {
            RowMapper<?> mapper = inv.getArgument(1);
            ResultSet rs = mock(ResultSet.class);
            when(rs.getString("status")).thenReturn(user.getStatus().name());
            when(rs.getInt("token_version")).thenReturn(user.getTokenVersion());
            return List.of(mapper.mapRow(rs, 0));
        });
        // Không có transaction trong test: chuyển sự kiện thẳng tới TokenGate như sau commit.
        doAnswer(inv -> {
            gate.onSessionsEnded(inv.getArgument(0));
            return null;
        }).when(events).publishEvent(any(SessionsEndedEvent.class));
    }

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void changingPasswordInBrowserAEndsBrowserBAtOnceButKeepsA() {
        AuthService.AuthTokens a = auth.login("an@gmail.com", "OldPass1", "A", "1.1.1.1");
        AuthService.AuthTokens b = auth.login("an@gmail.com", "OldPass1", "B", "2.2.2.2");
        assertThat(usable(b.getAccessToken())).isTrue();

        AuthService.AuthTokens fresh = auth.changePassword(user.getId(), "OldPass1", "NewPass1", "A", "1.1.1.1");

        assertThat(usable(b.getAccessToken())).isFalse();
        assertThat(usable(a.getAccessToken())).isFalse();
        assertThat(usable(fresh.getAccessToken())).isTrue();
        assertThat(fresh.getRefreshToken()).isNotBlank();
        verify(refreshTokens).revokeAll(eq(user.getId()), any(Instant.class));
        // G77: liên kết "quên mật khẩu" đã gửi trước đó cũng hết dùng được.
        verify(resetTokens).invalidateAll(eq(user.getId()), any(Instant.class));
        // Đăng nhập lại bằng mật khẩu mới cũng dùng được.
        assertThat(usable(auth.login("an@gmail.com", "NewPass1", "B", "2.2.2.2").getAccessToken())).isTrue();
    }

    @Test
    void wrongCurrentPasswordChangesNothing() {
        String token = auth.login("an@gmail.com", "OldPass1", "A", "1.1.1.1").getAccessToken();
        assertThatThrownBy(() -> auth.changePassword(user.getId(), "Nope1234", "NewPass1", "A", "1.1.1.1"))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code()).isEqualTo(ErrorCode.WRONG_PASSWORD);
        assertThat(usable(token)).isTrue();
        verify(refreshTokens, never()).revokeAll(any(UUID.class), any(Instant.class));
    }

    /** UAT E4: mật khẩu mới trùng mật khẩu cũ bị từ chối, phiên giữ nguyên; sai mật khẩu hiện tại vẫn báo trước. */
    @Test
    void reusingTheCurrentPasswordIsRejected() {
        String token = auth.login("an@gmail.com", "OldPass1", "A", "1.1.1.1").getAccessToken();
        assertThatThrownBy(() -> auth.changePassword(user.getId(), "OldPass1", "OldPass1", "A", "1.1.1.1"))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code()).isEqualTo(ErrorCode.SAME_PASSWORD);
        assertThatThrownBy(() -> auth.changePassword(user.getId(), "Nope1234", "OldPass1", "A", "1.1.1.1"))
                .extracting(e -> ((BusinessException) e).code()).isEqualTo(ErrorCode.WRONG_PASSWORD);
        assertThat(usable(token)).isTrue();
        verify(refreshTokens, never()).revokeAll(any(UUID.class), any(Instant.class));
    }

    /** G70: 44 chữ có dấu là 88 byte, bộ mã hóa không nhận; phải báo câu rõ thay vì lỗi hệ thống. */
    @Test
    void aPasswordOverTheByteLimitIsExplained() {
        String tooLong = "Aa1@" + "ă".repeat(40);
        assertThatThrownBy(() -> auth.changePassword(user.getId(), "OldPass1", tooLong, "A", "1.1.1.1"))
                .hasMessageContaining("Mật khẩu quá dài")
                .extracting(e -> ((BusinessException) e).code()).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> userService.adminResetPassword(user.getId(), tooLong, "Khách quên"))
                .hasMessageContaining("Mật khẩu quá dài");
        assertThatThrownBy(() -> userService.create("Bình", "binh@gmail.com", "0907654321", tooLong, EnumSet.of(Role.STAFF)))
                .hasMessageContaining("Mật khẩu quá dài");
    }

    @Test
    void logoutOfAllDevicesEndsEveryDevice() {
        AuthService.AuthTokens a = auth.login("an@gmail.com", "OldPass1", "A", "1.1.1.1");
        auth.logout(user.getId(), a.getRefreshToken(), true);
        assertThat(usable(a.getAccessToken())).isFalse();
        verify(refreshTokens).revokeAll(eq(user.getId()), any(Instant.class));
    }

    @Test
    void lockingTheAccountRejectsItsTokenAtOnce() {
        String token = auth.login("an@gmail.com", "OldPass1", "A", "1.1.1.1").getAccessToken();
        signInAsAdmin();
        userService.updateStatus(user.getId(), User.Status.LOCKED, "Vi phạm nội quy");
        assertThat(usable(token)).isFalse();
    }

    @Test
    void adminPasswordResetAndRoleChangeEndSessions() {
        signInAsAdmin();
        String first = auth.login("an@gmail.com", "OldPass1", "A", "1.1.1.1").getAccessToken();
        userService.adminResetPassword(user.getId(), "Reset123", "Khách quên mật khẩu");
        assertThat(usable(first)).isFalse();
        verify(resetTokens).invalidateAll(eq(user.getId()), any(Instant.class));

        String second = auth.login("an@gmail.com", "Reset123", "A", "1.1.1.1").getAccessToken();
        userService.updateRoles(user.getId(), EnumSet.of(Role.OWNER), "Lên chủ cửa hàng");
        assertThat(usable(second)).isFalse();

        // Lưu lại đúng vai trò cũ: không đổi gì thì không đăng xuất.
        String third = auth.login("an@gmail.com", "Reset123", "A", "1.1.1.1").getAccessToken();
        userService.updateRoles(user.getId(), EnumSet.of(Role.OWNER), "Lưu lại");
        assertThat(usable(third)).isTrue();
        verify(events, times(2)).publishEvent(any(SessionsEndedEvent.class));
    }

    private boolean usable(String accessToken) {
        return gate.accepts(jwt.parse(accessToken));
    }

    private static void signInAsAdmin() {
        Actor.User admin = new Actor.User(UUID.randomUUID(), "admin@sslos.vn", Set.of(Role.ADMIN));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(admin, null, List.of()));
    }
}
