package com.laundry.auth;

import com.laundry.audit.AuditService;
import com.laundry.common.Tokens;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.notification.EmailSender;
import com.laundry.security.JwtService;
import com.laundry.user.UserRepository;
import com.laundry.user.UserService;
import com.laundry.wallet.WalletService;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** UAT B10c: kiểm tra liên kết đặt lại mật khẩu khi mở trang, câu báo nói "liên kết", không nói "mã xác thực". */
class ResetLinkCheckTest {

    static final Instant NOW = Instant.parse("2026-12-11T03:00:00Z");
    final EmailVerificationTest.TestClock clock = new EmailVerificationTest.TestClock(NOW);
    final UserRepository users = mock(UserRepository.class);
    final PasswordResetTokenRepository resetTokens = mock(PasswordResetTokenRepository.class);
    final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(4);
    final UserService userService = new UserService(users, mock(RefreshTokenRepository.class), resetTokens, encoder,
            mock(WalletService.class), mock(AuditService.class), clock, mock(ApplicationEventPublisher.class));
    final AuthService auth = new AuthService(users, userService, mock(RefreshTokenRepository.class), resetTokens,
            encoder, new JwtService("0123456789abcdef0123456789abcdef-test", "laundry", 900, clock), mock(EmailSender.class),
            mock(LoginEventService.class), mock(EmailVerificationService.class), mock(com.laundry.audit.AuditService.class), clock);

    ResetLinkCheckTest() {
        when(resetTokens.findByTokenHash(anyString())).thenReturn(Optional.empty());
        when(resetTokens.readByTokenHash(anyString())).thenReturn(Optional.empty());
    }

    private void token(String raw, Instant expiresAt, Instant usedAt) {
        PasswordResetToken t = new PasswordResetToken();
        t.setUserId(UUID.randomUUID());
        t.setTokenHash(Tokens.sha256Hex(raw));
        t.setExpiresAt(expiresAt);
        t.setUsedAt(usedAt);
        when(resetTokens.findByTokenHash(Tokens.sha256Hex(raw))).thenReturn(Optional.of(t));
        when(resetTokens.readByTokenHash(Tokens.sha256Hex(raw))).thenReturn(Optional.of(t));
    }

    private void assertRefused(String raw) {
        assertThatThrownBy(() -> auth.checkResetToken(raw))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    org.assertj.core.api.Assertions.assertThat(e.code()).isEqualTo(ErrorCode.INVALID_TOKEN);
                    org.assertj.core.api.Assertions.assertThat(e.getMessage()).isEqualTo(AuthService.RESET_LINK_INVALID);
                });
    }

    @Test
    void usableLinkPasses() {
        token("good", NOW.plusSeconds(600), null);
        assertThatCode(() -> auth.checkResetToken("good")).doesNotThrowAnyException();
    }

    @Test
    void usedExpiredOrMadeUpLinksAreRefusedWithTheLinkMessage() {
        token("used", NOW.plusSeconds(600), NOW.minusSeconds(60));
        token("old", NOW.minusSeconds(1), null);
        assertRefused("used");
        assertRefused("old");
        assertRefused("abc");
        assertThatThrownBy(() -> auth.resetPassword("abc", "Abcdef12@")).hasMessage(AuthService.RESET_LINK_INVALID);
    }
}
