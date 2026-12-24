package com.laundry.auth;

import com.laundry.audit.AuditService;
import com.laundry.notification.EmailContent;
import com.laundry.notification.EmailSender;
import com.laundry.security.JwtService;
import com.laundry.user.User;
import com.laundry.user.UserRepository;
import com.laundry.user.UserService;
import com.laundry.wallet.WalletService;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** UAT B10b: gửi lại email quên mật khẩu liên tục chỉ ra một email mỗi 60 giây. */
class ForgotPasswordCooldownTest {

    final EmailVerificationTest.TestClock clock = new EmailVerificationTest.TestClock(Instant.parse("2026-12-11T03:00:00Z"));
    final UserRepository users = mock(UserRepository.class);
    final PasswordResetTokenRepository resetTokens = mock(PasswordResetTokenRepository.class);
    final EmailSender email = mock(EmailSender.class);
    final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(4);
    final UserService userService = new UserService(users, mock(RefreshTokenRepository.class), resetTokens, encoder,
            mock(WalletService.class), mock(AuditService.class), clock, mock(ApplicationEventPublisher.class));
    final AuthService auth = new AuthService(users, userService, mock(RefreshTokenRepository.class), resetTokens,
            encoder, new JwtService("0123456789abcdef0123456789abcdef-test", "laundry", 900, clock), email,
            mock(LoginEventService.class), mock(EmailVerificationService.class), mock(com.laundry.audit.AuditService.class), clock);

    ForgotPasswordCooldownTest() {
        ReflectionTestUtils.setField(auth, "resetSeconds", 1800L);
        ReflectionTestUtils.setField(auth, "resetUrl", "http://web.test/reset-password");
        User user = new User();
        ReflectionTestUtils.setField(user, "id", UUID.randomUUID());
        user.setEmail("an@example.test");
        user.setFullName("An");
        when(users.findByEmail("an@example.test")).thenReturn(Optional.of(user));
        when(resetTokens.save(any(PasswordResetToken.class))).thenAnswer(inv -> {
            PasswordResetToken t = inv.getArgument(0);
            when(resetTokens.findFirstByUserIdOrderByExpiresAtDesc(t.getUserId())).thenReturn(Optional.of(t));
            return t;
        });
    }

    @Test
    void secondRequestWithinSixtySecondsSendsNothing() {
        auth.forgotPassword("an@example.test");
        clock.plusSeconds(30);
        auth.forgotPassword("an@example.test");
        verify(email, times(1)).sendAsync(anyString(), any(EmailContent.class));
        verify(resetTokens, times(1)).save(any(PasswordResetToken.class));
    }

    @Test
    void afterSixtySecondsANewLinkIsSent() {
        auth.forgotPassword("an@example.test");
        clock.plusSeconds(60);
        auth.forgotPassword("an@example.test");
        verify(email, times(2)).sendAsync(anyString(), any(EmailContent.class));
    }

    @Test
    void unknownEmailStillAnswersTheSameAndSendsNothing() {
        auth.forgotPassword("nobody@example.test");
        verify(email, never()).sendAsync(anyString(), any(EmailContent.class));
    }
}
