package com.laundry.auth;

import com.laundry.audit.AuditService;
import com.laundry.common.Tokens;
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

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * N1: tải lại trang khi yêu cầu làm mới chưa về làm web gửi lại mã vừa bị thay. Trong ân hạn thì cấp lại, không đăng
 * xuất; quá ân hạn, hoặc mã bị thu hồi do đăng xuất / đổi mật khẩu thì vẫn coi là lộ như cũ.
 */
class RefreshReuseGraceTest {

    /** Đồng hồ chỉnh được để vượt ân hạn mà không phải chờ. */
    static final class MovableClock extends Clock {
        Instant now = Instant.parse("2026-12-16T12:00:00Z");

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

        void advance(Duration d) {
            now = now.plus(d);
        }
    }

    final MovableClock clock = new MovableClock();
    final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(4);
    final UserRepository users = mock(UserRepository.class);
    final RefreshTokenRepository refreshTokens = mock(RefreshTokenRepository.class);
    final PasswordResetTokenRepository resetTokens = mock(PasswordResetTokenRepository.class);
    final JwtService jwt = new JwtService("0123456789abcdef0123456789abcdef-test", "laundry", 900, clock);
    final UserService userService = new UserService(users, refreshTokens, resetTokens, encoder, mock(WalletService.class),
            mock(AuditService.class), clock, mock(ApplicationEventPublisher.class));
    final AuthService auth = new AuthService(users, userService, refreshTokens, resetTokens,
            encoder, jwt, mock(EmailSender.class), mock(LoginEventService.class), mock(EmailVerificationService.class),
            mock(com.laundry.audit.AuditService.class), clock);
    final User user = new User();
    /** "Bảng refresh_tokens" trong bộ nhớ, theo id. */
    final Map<UUID, RefreshToken> table = new LinkedHashMap<>();

    RefreshReuseGraceTest() {
        ReflectionTestUtils.setField(auth, "refreshSeconds", 604800L);
        ReflectionTestUtils.setField(auth, "refreshReuseGraceSeconds", 30L);
        user.setFullName("An");
        user.setEmail("an@gmail.com");
        user.setPasswordHash(encoder.encode("OldPass1"));
        user.setEmailVerifiedAt(clock.instant());
        user.getRoles().add(Role.STAFF);
        when(users.findByEmail("an@gmail.com")).thenReturn(Optional.of(user));
        when(users.findById(user.getId())).thenReturn(Optional.of(user));

        when(refreshTokens.save(any(RefreshToken.class))).thenAnswer(inv -> {
            RefreshToken t = inv.getArgument(0);
            table.put(t.getId(), t);
            return t;
        });
        when(refreshTokens.findById(any(UUID.class))).thenAnswer(inv -> Optional.ofNullable(table.get(inv.getArgument(0))));
        when(refreshTokens.findByTokenHash(anyString())).thenAnswer(inv -> byHash(inv.getArgument(0)));
        when(refreshTokens.findUserId(anyString())).thenAnswer(inv -> byHash(inv.getArgument(0)).map(RefreshToken::getUserId));
        when(refreshTokens.revokeFamily(any(UUID.class), any(Instant.class))).thenAnswer(inv -> revokeWhere(
                t -> t.getFamilyId().equals(inv.getArgument(0)), inv.getArgument(1)));
        when(refreshTokens.revokeAll(any(UUID.class), any(Instant.class))).thenAnswer(inv -> revokeWhere(
                t -> t.getUserId().equals(inv.getArgument(0)), inv.getArgument(1)));
    }

    private Optional<RefreshToken> byHash(String hash) {
        return table.values().stream().filter(t -> t.getTokenHash().equals(hash)).findFirst();
    }

    private int revokeWhere(java.util.function.Predicate<RefreshToken> match, Instant at) {
        int n = 0;
        for (RefreshToken t : table.values()) {
            if (match.test(t) && t.getRevokedAt() == null) {
                t.setRevokedAt(at);
                n++;
            }
        }
        return n;
    }

    private RefreshToken row(String raw) {
        return byHash(Tokens.sha256Hex(raw)).orElseThrow();
    }

    private String login() {
        return auth.login("an@gmail.com", "OldPass1", "X", "1.1.1.1").getRefreshToken();
    }

    private String refresh(String raw) {
        return auth.refresh(raw, "X", "1.1.1.1").getRefreshToken();
    }

    private static ErrorCode codeOf(Runnable call) {
        try {
            call.run();
        } catch (BusinessException e) {
            return e.code();
        }
        throw new AssertionError("expected BusinessException");
    }

    @Test
    void replayingTheJustReplacedTokenWithinGraceReissuesAndKeepsTheFamily() {
        String a = login();
        String b = refresh(a);
        clock.advance(Duration.ofSeconds(5)); // F5 trước khi web kịp lưu B: lần tải sau gửi lại A

        String c = refresh(a);

        assertThat(c).isNotEqualTo(b);
        assertThat(row(b).getRevokedAt()).isEqualTo(clock.instant()); // B client chưa nhận: bị thu hồi
        assertThat(row(c).getRevokedAt()).isNull();
        assertThat(row(c).getFamilyId()).isEqualTo(row(a).getFamilyId());
        assertThat(row(a).getReplacedBy()).isEqualTo(row(c).getId());
        // C dùng tiếp bình thường, chuỗi không bị hủy.
        String d = refresh(c);
        assertThat(row(d).getRevokedAt()).isNull();
        assertThat(row(c).getReplacedBy()).isEqualTo(row(d).getId());
    }

    @Test
    void replayingAfterTheGraceStillRevokesTheWholeFamily() {
        String a = login();
        String b = refresh(a);
        clock.advance(Duration.ofSeconds(31));

        assertThat(codeOf(() -> refresh(a))).isEqualTo(ErrorCode.INVALID_TOKEN);
        assertThat(row(b).getRevokedAt()).isNotNull();
        assertThat(codeOf(() -> refresh(b))).isEqualTo(ErrorCode.INVALID_TOKEN);
    }

    @Test
    void aTokenRevokedByLogoutIsRejectedEvenWithinTheGrace() {
        String a = login();
        auth.logout(user.getId(), a, false);
        clock.advance(Duration.ofSeconds(2));

        assertThat(row(a).getReplacedBy()).isNull();
        assertThat(codeOf(() -> refresh(a))).isEqualTo(ErrorCode.INVALID_TOKEN);
    }

    @Test
    void logoutRightAfterARotationAlsoBlocksTheGraceReplay() {
        String a = login();
        refresh(a); // A có replacedBy
        auth.logout(user.getId(), a, false); // gửi A đã bị thay vẫn thu hồi cả chuỗi: B bị thu hồi, replacedBy trống
        clock.advance(Duration.ofSeconds(2));

        assertThat(codeOf(() -> refresh(a))).isEqualTo(ErrorCode.INVALID_TOKEN);
        assertThat(table.values()).allMatch(t -> t.getRevokedAt() != null);
    }

    /** VN-22: đăng xuất một thiết bị, thiết bị kia vẫn làm mới phiên được. */
    @Test
    void logoutEndsOnlyTheDeviceThatSentItsToken() {
        String phone = login();
        String laptop = login();
        auth.logout(user.getId(), phone, false);

        assertThat(codeOf(() -> refresh(phone))).isEqualTo(ErrorCode.INVALID_TOKEN);
        assertThat(row(refresh(laptop)).getRevokedAt()).isNull();
    }

    @Test
    void logoutOfAllDevicesEndsTheOtherOneToo() {
        String phone = login();
        String laptop = login();
        auth.logout(user.getId(), phone, true);

        assertThat(codeOf(() -> refresh(phone))).isEqualTo(ErrorCode.INVALID_TOKEN);
        assertThat(codeOf(() -> refresh(laptop))).isEqualTo(ErrorCode.INVALID_TOKEN);
    }

    /** Client cũ không gửi token, token lạ hoặc của người khác: như đăng xuất mọi thiết bị, không đụng phiên người kia. */
    @Test
    void logoutWithoutAValidOwnTokenEndsEveryDevice() {
        RefreshToken other = new RefreshToken();
        other.setUserId(UUID.randomUUID());
        other.setFamilyId(UUID.randomUUID());
        other.setTokenHash(Tokens.sha256Hex("cua-nguoi-khac"));
        table.put(other.getId(), other);
        for (String sent : new String[]{null, "khong-co", "cua-nguoi-khac"}) {
            String laptop = login();
            auth.logout(user.getId(), sent, false);
            assertThat(codeOf(() -> refresh(laptop))).as(sent).isEqualTo(ErrorCode.INVALID_TOKEN);
        }
        assertThat(other.getRevokedAt()).isNull();
    }

    @Test
    void reusingATokenRevokedWithoutReplacementWithinGraceIsStillTheft() {
        String a = login();
        String b = refresh(a);
        clock.advance(Duration.ofSeconds(1));
        refresh(a); // B bị thu hồi khi cấp lại (không có replacedBy)

        assertThat(codeOf(() -> refresh(b))).isEqualTo(ErrorCode.INVALID_TOKEN);
        assertThat(table.values()).allMatch(t -> t.getRevokedAt() != null);
    }

    /** Review N1: kẻ giữ A gửi lại A sau khi client thật đã xoay tiếp B thành C: không được mở nhánh thứ hai. */
    @Test
    void replayingAfterTheReplacementWasRotatedAgainIsTheft() {
        String a = login();
        String b = refresh(a);
        String c = refresh(b);
        clock.advance(Duration.ofSeconds(3));

        assertThat(codeOf(() -> refresh(a))).isEqualTo(ErrorCode.INVALID_TOKEN);
        assertThat(table.values()).allMatch(t -> t.getRevokedAt() != null);
        assertThat(codeOf(() -> refresh(c))).isEqualTo(ErrorCode.INVALID_TOKEN);
    }

    @Test
    void replayingTwiceBeforeTheReissuedTokenIsUsedStillWorks() {
        String a = login();
        refresh(a);
        String c = refresh(a);
        String e = refresh(a); // C chưa được dùng: vẫn trong ân hạn

        assertThat(row(c).getRevokedAt()).isNotNull();
        assertThat(row(e).getRevokedAt()).isNull();
        assertThat(row(a).getReplacedBy()).isEqualTo(row(e).getId());
    }

    @Test
    void normalRotationIsUnchanged() {
        String a = login();
        String b = refresh(a);
        String c = refresh(b);

        assertThat(row(a).getRevokedAt()).isNotNull();
        assertThat(row(a).getReplacedBy()).isEqualTo(row(b).getId());
        assertThat(row(b).getReplacedBy()).isEqualTo(row(c).getId());
        assertThat(row(c).getRevokedAt()).isNull();
    }

    @Test
    void aLockedAccountCannotUseTheGrace() {
        String a = login();
        refresh(a);
        user.setStatus(User.Status.LOCKED);

        assertThat(codeOf(() -> refresh(a))).isEqualTo(ErrorCode.ACCOUNT_LOCKED);
        assertThatThrownBy(() -> refresh(a)).isInstanceOf(BusinessException.class);
    }

    @Test
    void replayingExactlyThirtySecondsAfterTheRotationStillReissues() {
        String a = login();
        refresh(a);
        clock.advance(Duration.ofSeconds(30));

        String c = refresh(a);

        assertThat(row(c).getRevokedAt()).isNull();
        assertThat(row(c).getFamilyId()).isEqualTo(row(a).getFamilyId());
    }
}
