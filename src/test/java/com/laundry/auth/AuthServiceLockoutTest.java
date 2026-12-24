package com.laundry.auth;

import com.laundry.audit.AuditService;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.notification.EmailSender;
import com.laundry.security.JwtService;
import com.laundry.security.Role;
import com.laundry.user.User;
import com.laundry.user.UserRepository;
import com.laundry.user.UserService;
import com.laundry.wallet.WalletService;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Hạ-1 (H3b): sai mật khẩu 5 lần trong 15 phút thì tài khoản tạm khóa đăng nhập 15 phút, kể cả khi nhập đúng. */
class AuthServiceLockoutTest {

    private static final String EMAIL = "an@example.test";
    private static final String PASSWORD = "Dung12345@";

    final EmailVerificationTest.TestClock clock = new EmailVerificationTest.TestClock(Instant.parse("2026-12-20T03:00:00Z"));
    final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(4);
    final UserRepository users = mock(UserRepository.class);
    final PasswordResetTokenRepository resetTokens = mock(PasswordResetTokenRepository.class);
    final LoginEventService loginEvents = mock(LoginEventService.class);
    final UserService userService = new UserService(users, mock(RefreshTokenRepository.class), resetTokens, encoder,
            mock(WalletService.class), mock(AuditService.class), clock, mock(ApplicationEventPublisher.class));
    final AuthService auth = new AuthService(users, userService, mock(RefreshTokenRepository.class), resetTokens,
            encoder, new JwtService("0123456789abcdef0123456789abcdef-test", "laundry", 900, clock),
            mock(EmailSender.class), loginEvents, mock(EmailVerificationService.class), mock(com.laundry.audit.AuditService.class), clock);

    /** Lịch sử đăng nhập giả: ghi lại mọi lần record, recentFailures đọc từ đây như câu SQL thật. */
    final List<Object[]> events = new ArrayList<>();
    final User user = new User();

    AuthServiceLockoutTest() {
        ReflectionTestUtils.setField(auth, "refreshSeconds", 3600L);
        user.setEmail(EMAIL);
        user.setFullName("An");
        user.setPasswordHash(encoder.encode(PASSWORD));
        user.setEmailVerifiedAt(clock.instant());
        user.setRoles(EnumSet.of(Role.CUSTOMER));
        when(users.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        doAnswer(inv -> {
            events.add(new Object[] {inv.getArgument(0), inv.getArgument(2), clock.instant()});
            return null;
        }).when(loginEvents).record(any(), anyString(), any(), any(), any());
        when(loginEvents.recentFailures(any(UUID.class), any(Instant.class))).thenAnswer(inv -> {
            UUID id = inv.getArgument(0);
            Instant since = inv.getArgument(1);
            return events.stream()
                    .filter(e -> id.equals(e[0]) && e[1] == LoginEventService.Failure.WRONG_PASSWORD
                            && !((Instant) e[2]).isBefore(since))
                    .map(e -> (Instant) e[2]).collect(Collectors.toList());
        });
    }

    /** HT8-02: quản trị viên đặt lại mật khẩu thì khóa đăng nhập tạm hết ngay, và người đó phải đổi mật khẩu (HT8-12). */
    @Test
    void adminResetLiftsTheLockAndAsksForANewPassword() {
        user.setRoles(EnumSet.of(Role.STAFF));
        when(users.findById(user.getId())).thenReturn(Optional.of(user));
        failTimes(5);
        assertThat(loginCode(PASSWORD)).isEqualTo(ErrorCode.TOO_MANY_REQUESTS);
        userService.adminResetPassword(user.getId(), "MatKhau9", "Quên mật khẩu");
        assertThat(user.isMustChangePassword()).isTrue();
        clock.plusSeconds(1);
        assertThat(loginCode("MatKhau9")).isNull();
        auth.changePassword(user.getId(), "MatKhau9", "TuDat123", "ua", "1.1.1.1");
        assertThat(user.isMustChangePassword()).isFalse();
    }

    private ErrorCode loginCode(String password) {
        try {
            auth.login(EMAIL, password, "ua", "1.1.1.1");
            return null;
        } catch (BusinessException e) {
            return e.code();
        }
    }

    private void failTimes(int n) {
        for (int i = 0; i < n; i++) {
            assertThat(loginCode("sai")).isEqualTo(ErrorCode.INVALID_CREDENTIALS);
            clock.plusSeconds(10);
        }
    }

    /** Đặt lại mật khẩu (mốc passwordChangedAt) mở khóa ngay: các lần sai trước đó không còn tính. */
    @Test
    void resettingThePasswordLiftsTheLock() {
        failTimes(5);
        assertThat(loginCode(PASSWORD)).isEqualTo(ErrorCode.TOO_MANY_REQUESTS);
        clock.plusSeconds(10);
        user.setPasswordChangedAt(clock.instant());
        clock.plusSeconds(1);
        assertThat(loginCode(PASSWORD)).isNull();
    }

    /** Mốc đổi mật khẩu cũ hơn LOOKBACK thì không ảnh hưởng. */
    @Test
    void sinceIsTheLaterOfLookbackAndPasswordChange() {
        Instant now = Instant.parse("2026-12-20T02:00:00Z");
        assertThat(LoginThrottle.since(now, null)).isEqualTo(now.minus(LoginThrottle.LOOKBACK));
        assertThat(LoginThrottle.since(now, now.minusSeconds(3600 * 5))).isEqualTo(now.minus(LoginThrottle.LOOKBACK));
        assertThat(LoginThrottle.since(now, now.minusSeconds(60))).isEqualTo(now.minusSeconds(60));
    }

    @Test
    void sixthAttemptAfterFiveWrongPasswordsIsBlocked() {
        failTimes(4);
        assertThat(loginCode("sai")).isEqualTo(ErrorCode.INVALID_CREDENTIALS);
        assertThatThrownBy(() -> auth.login(EMAIL, "sai", "ua", "1.1.1.1"))
                .isInstanceOf(BusinessException.class)
                // Lần sai thứ năm lúc 10:00:40 giờ Việt Nam: khóa tới 10:15:40, giờ báo làm tròn lên phút.
                .hasMessage("Bạn đã nhập sai quá nhiều lần. Thử lại sau 10:16, hoặc chọn Quên mật khẩu để đặt mật khẩu mới và vào ngay.")
                .extracting(e -> ((BusinessException) e).code()).isEqualTo(ErrorCode.TOO_MANY_REQUESTS);
    }

    @Test
    void correctPasswordIsBlockedWhileLockedAndTheBlockIsRecorded() {
        failTimes(5);
        assertThat(loginCode(PASSWORD)).isEqualTo(ErrorCode.TOO_MANY_REQUESTS);
        verify(loginEvents).record(eq(user.getId()), eq(EMAIL), eq(LoginEventService.Failure.TOO_MANY_ATTEMPTS),
                eq("1.1.1.1"), eq("ua"));
        verify(loginEvents, never()).record(eq(user.getId()), eq(EMAIL), isNull(), any(), any());
    }

    @Test
    void attemptsWhileLockedDoNotExtendTheLock() {
        failTimes(5); // lần sai thứ năm lúc 03:00:40
        for (int i = 0; i < 10; i++) {
            clock.plusSeconds(60);
            assertThat(loginCode("sai")).isEqualTo(ErrorCode.TOO_MANY_REQUESTS);
        }
        clock.plusSeconds(Duration.ofMinutes(16).getSeconds() - 600);
        assertThat(loginCode(PASSWORD)).isNull();
    }

    @Test
    void afterTheLockoutTheCorrectPasswordSignsIn() {
        failTimes(5);
        clock.plusSeconds(Duration.ofMinutes(16).getSeconds());
        assertThat(auth.login(EMAIL, PASSWORD, "ua", "1.1.1.1").getAccessToken()).isNotBlank();
    }

    @Test
    void fourWrongPasswordsDoNotLock() {
        failTimes(4);
        assertThat(loginCode(PASSWORD)).isNull();
    }

    @Test
    void wrongPasswordsSpreadBeyondTheWindowDoNotLock() {
        for (int i = 0; i < 6; i++) {
            assertThat(loginCode("sai")).isEqualTo(ErrorCode.INVALID_CREDENTIALS);
            clock.plusSeconds(Duration.ofMinutes(4).getSeconds());
        }
        assertThat(loginCode(PASSWORD)).isNull();
    }

    /** HT8-01: email không có tài khoản bị khóa y như email thật, để không dò được email nào đã đăng ký. */
    @Test
    void unknownEmailIsLockedTheSameWay() {
        String unknown = "nobody@example.test";
        List<Instant> tries = new ArrayList<>();
        when(loginEvents.recentUnknownEmailFailures(eq(unknown), any(Instant.class))).thenAnswer(inv -> tries.stream()
                .filter(t -> !t.isBefore(inv.getArgument(1))).collect(Collectors.toList()));
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> auth.login(unknown, "sai", "ua", "1.1.1.1"))
                    .extracting(e -> ((BusinessException) e).code()).isEqualTo(ErrorCode.INVALID_CREDENTIALS);
            tries.add(clock.instant());
            clock.plusSeconds(10);
        }
        assertThatThrownBy(() -> auth.login(unknown, "sai", "ua", "1.1.1.1"))
                .hasMessageContaining("Thử lại sau 10:16")
                .extracting(e -> ((BusinessException) e).code()).isEqualTo(ErrorCode.TOO_MANY_REQUESTS);
        verify(loginEvents).record(isNull(), eq(unknown), eq(LoginEventService.Failure.TOO_MANY_ATTEMPTS), any(), any());
    }

    @Test
    void lockedUntilIsFifteenMinutesAfterTheFifthFailure() {
        Instant t0 = Instant.parse("2026-12-20T03:00:00Z");
        List<Instant> failures = new ArrayList<>();
        for (int i = 0; i < 5; i++) failures.add(t0.plusSeconds(60L * i));
        assertThat(LoginThrottle.lockedUntil(failures, t0.plusSeconds(300)))
                .contains(t0.plusSeconds(240).plus(LoginThrottle.LOCKOUT));
        assertThat(LoginThrottle.lockedUntil(failures, t0.plusSeconds(240).plus(LoginThrottle.LOCKOUT))).isEmpty();
        assertThat(LoginThrottle.lockedUntil(failures.subList(0, 4), t0.plusSeconds(300))).isEmpty();
    }
}
