package com.laundry.auth;

import com.laundry.audit.AuditService;
import com.laundry.common.Tokens;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.notification.EmailContent;
import com.laundry.notification.EmailSender;
import com.laundry.security.JwtService;
import com.laundry.user.User;
import com.laundry.user.UserDtos.UserView;
import com.laundry.user.UserRepository;
import com.laundry.user.UserService;
import com.laundry.wallet.WalletService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Khách tự đăng ký phải bấm liên kết trong email mới đăng nhập được. */
class EmailVerificationTest {

    final TestClock clock = new TestClock(Instant.parse("2026-12-05T03:00:00Z"));
    final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(4);
    final UserRepository users = mock(UserRepository.class);
    final EmailVerificationTokenRepository tokens = mock(EmailVerificationTokenRepository.class);
    final PasswordResetTokenRepository resetTokens = mock(PasswordResetTokenRepository.class);
    final EmailSender email = mock(EmailSender.class);
    final LoginEventService loginEvents = mock(LoginEventService.class);
    final EmailVerificationService verification = new EmailVerificationService(tokens, users, email, clock);
    final UserService userService = new UserService(users, mock(RefreshTokenRepository.class), resetTokens, encoder,
            mock(WalletService.class), mock(AuditService.class), clock, mock(ApplicationEventPublisher.class));
    final AuthService auth = new AuthService(users, userService, mock(RefreshTokenRepository.class), resetTokens,
            encoder, new JwtService("0123456789abcdef0123456789abcdef-test", "laundry", 900, clock), email, loginEvents,
            verification, mock(com.laundry.audit.AuditService.class), clock);
    final List<EmailVerificationToken> saved = new ArrayList<>();
    User registered;

    EmailVerificationTest() {
        ReflectionTestUtils.setField(verification, "verifyUrl", "http://api.test/api/auth/verify-email");
        ReflectionTestUtils.setField(verification, "expirationSeconds", 86400L);
        when(users.saveAndFlush(any(User.class))).thenAnswer(inv -> {
            registered = inv.getArgument(0);
            when(users.findByEmail(registered.getEmail())).thenReturn(Optional.of(registered));
            when(users.findById(registered.getId())).thenReturn(Optional.of(registered));
            return registered;
        });
        when(tokens.save(any(EmailVerificationToken.class))).thenAnswer(inv -> {
            EmailVerificationToken t = inv.getArgument(0);
            saved.add(t);
            when(tokens.findByTokenHash(t.getTokenHash())).thenReturn(Optional.of(t));
            when(tokens.findFirstByUserIdOrderByCreatedAtDesc(t.getUserId())).thenReturn(Optional.of(t));
            return t;
        });
    }

    @Test
    void registeringSendsALinkAndBlocksLoginUntilItIsOpened() {
        UserView view = auth.register("An", "an@gmail.com", "0901234567", "Abcdef12");
        assertThat(view.isEmailVerified()).isFalse();
        String token = lastLinkToken();

        assertThatThrownBy(() -> auth.login("an@gmail.com", "Abcdef12", "ua", "1.1.1.1"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("an@gmail.com")
                .extracting(e -> ((BusinessException) e).code()).isEqualTo(ErrorCode.EMAIL_NOT_VERIFIED);
        verify(loginEvents).record(registered.getId(), "an@gmail.com", LoginEventService.Failure.EMAIL_NOT_VERIFIED,
                "1.1.1.1", "ua");

        assertThat(verification.verify(token)).isEqualTo(EmailVerificationService.Result.VERIFIED);
        assertThat(registered.getEmailVerifiedAt()).isEqualTo(clock.instant());
        assertThat(auth.login("an@gmail.com", "Abcdef12", "ua", "1.1.1.1").getAccessToken()).isNotBlank();
        // Bấm lại liên kết cũ: báo đã xác thực, không báo lỗi.
        assertThat(verification.verify(token)).isEqualTo(EmailVerificationService.Result.ALREADY_VERIFIED);
    }

    @Test
    void loginResendsTheLinkAtMostOncePerMinute() {
        auth.register("An", "an@gmail.com", "0901234567", "Abcdef12");
        tryLogin();
        assertThat(saved).hasSize(1);
        clock.plusSeconds(EmailVerificationService.RESEND_SECONDS + 1);
        tryLogin();
        tryLogin();
        assertThat(saved).hasSize(2);
        verify(email, times(2)).sendAsync(eq("an@gmail.com"), any(EmailContent.class));
    }

    @Test
    void expiredOrUnknownLinksDoNotVerify() {
        auth.register("An", "an@gmail.com", "0901234567", "Abcdef12");
        String token = lastLinkToken();
        clock.plusSeconds(86400 + 1);
        assertThat(verification.verify(token)).isEqualTo(EmailVerificationService.Result.INVALID);
        assertThat(verification.verify("khong-co")).isEqualTo(EmailVerificationService.Result.INVALID);
        assertThat(verification.verify(null)).isEqualTo(EmailVerificationService.Result.INVALID);
        assertThat(registered.getEmailVerifiedAt()).isNull();
    }

    @Test
    void resendIsSilentForUnknownEmails() {
        verification.resend("ai-do@gmail.com");
        verify(email, never()).sendAsync(anyString(), any(EmailContent.class));
    }

    @Test
    void resettingThePasswordProvesTheInbox() {
        auth.register("An", "an@gmail.com", "0901234567", "Abcdef12");
        PasswordResetToken reset = new PasswordResetToken();
        reset.setUserId(registered.getId());
        reset.setExpiresAt(clock.instant().plusSeconds(900));
        when(resetTokens.findByTokenHash(Tokens.sha256Hex("reset-raw"))).thenReturn(Optional.of(reset));
        auth.resetPassword("reset-raw", "NewPass12");
        assertThat(registered.getEmailVerifiedAt()).isNotNull();
    }

    @Test
    void accountsCreatedByStaffAreAlreadyVerified() {
        User staff = userService.create("Bình", "binh@gmail.com", "0907654321", "Abcdef12",
                java.util.EnumSet.of(com.laundry.security.Role.STAFF));
        assertThat(staff.getEmailVerifiedAt()).isNotNull();
    }

    private void tryLogin() {
        try {
            auth.login("an@gmail.com", "Abcdef12", "ua", "1.1.1.1");
        } catch (BusinessException expected) {
            assertThat(expected.code()).isEqualTo(ErrorCode.EMAIL_NOT_VERIFIED);
        }
    }

    private String lastLinkToken() {
        ArgumentCaptor<EmailContent> sent = ArgumentCaptor.forClass(EmailContent.class);
        verify(email, org.mockito.Mockito.atLeastOnce()).sendAsync(eq(registered.getEmail()), sent.capture());
        EmailContent last = sent.getValue();
        assertThat(last.getSubject()).isEqualTo("LaundryOS - Xác thực email");
        assertThat(last.getHtml()).contains("Xác thực email").contains("http://api.test/api/auth/verify-email?token=");
        String text = last.getText();
        int at = text.indexOf("?token=") + "?token=".length();
        int end = text.indexOf('\n', at);
        return text.substring(at, end < 0 ? text.length() : end).trim();
    }

    static final class TestClock extends Clock {
        private Instant now;

        TestClock(Instant now) {
            this.now = now;
        }

        void plusSeconds(long seconds) {
            now = now.plusSeconds(seconds);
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
