package com.laundry.auth;

import com.laundry.audit.AuditService;
import com.laundry.common.Phones;
import com.laundry.common.Reasons;
import com.laundry.common.Tokens;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.notification.EmailSender;
import com.laundry.notification.EmailTemplates;
import com.laundry.security.JwtService;
import com.laundry.security.Role;
import com.laundry.user.User;
import com.laundry.user.UserDtos;
import com.laundry.user.UserDtos.UserView;
import com.laundry.user.UserRepository;
import com.laundry.user.UserService;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.EnumSet;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class AuthService {

    private final UserRepository users;
    private final UserService userService;
    private final RefreshTokenRepository refreshTokens;
    private final PasswordResetTokenRepository resetTokens;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwt;
    private final EmailSender email;
    private final LoginEventService loginEvents;
    private final EmailVerificationService verification;
    private final AuditService audit;
    private final Clock clock;

    @Value("${app.jwt.refresh-expiration-seconds}")
    private long refreshSeconds;
    /**
     * N1: mã vừa bị thay (xoay vòng) mà gửi lại trong khoảng này được coi là client mất phản hồi lần làm mới trước (tải
     * lại trang giữa chừng), không phải bị lộ.
     */
    @Value("${app.auth.refresh-reuse-grace-seconds:30}")
    private long refreshReuseGraceSeconds;
    /** Khoảng chờ tối thiểu giữa hai email đặt lại mật khẩu của cùng một tài khoản (UAT B10b). */
    static final long RESET_RESEND_SECONDS = 60;

    @Value("${app.auth.reset-token-expiration-seconds}")
    private long resetSeconds;
    @Value("${app.auth.reset-url}")
    private String resetUrl;

    /** Một mật khẩu băm sẵn để so khi email không tồn tại: thời gian trả lời như nhau, không lộ email nào có. */
    private static final String DUMMY_HASH = "$2a$10$7EqJtq98hPqEX7fNZaFWoOhi5BVNCj5iNXfFvbWBzQuLhAI9hpLBi";

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class AuthTokens {
        private final String accessToken;
        private final String refreshToken;
        private final long expiresIn;
        private final String tokenType;
        private final UserView user;

        public AuthTokens(String accessToken, String refreshToken, long expiresIn, String tokenType, UserView user) {
            this.accessToken = accessToken;
            this.refreshToken = refreshToken;
            this.expiresIn = expiresIn;
            this.tokenType = tokenType;
            this.user = user;
        }
    }

    /** Khách tự đăng ký: chưa bấm liên kết xác thực trong email thì chưa đăng nhập được. */
    @Transactional
    public UserView register(String fullName, String email, String phone, String password) {
        Optional<User> holder = users.findByPhone(Phones.normalize(phone));
        User user;
        if (holder.isPresent() && verification.linkExpired(holder.get()) && userService.unusedAndUnverified(holder.get())) {
            user = userService.replaceUnverified(holder.get(), fullName, email, password);
        } else {
            user = userService.create(fullName, email, phone, password, EnumSet.of(Role.CUSTOMER));
            user.setEmailVerifiedAt(null);
        }
        verification.send(user);
        return UserView.of(user);
    }

    /** Không rollback khi báo lỗi: liên kết xác thực gửi lại lúc đăng nhập (email chưa xác thực) vẫn được lưu. */
    @Transactional(noRollbackFor = BusinessException.class)
    public AuthTokens login(String rawEmail, String password, String userAgent, String ip) {
        Optional<User> found = users.findByEmail(rawEmail.trim());
        Instant now = clock.instant();
        if (!found.isPresent()) {
            Optional<Instant> locked = LoginThrottle.lockedUntil(
                    loginEvents.recentUnknownEmailFailures(rawEmail, LoginThrottle.since(now, null)), now);
            if (locked.isPresent()) {
                loginEvents.record(null, rawEmail, LoginEventService.Failure.TOO_MANY_ATTEMPTS, ip, userAgent);
                throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS, LoginThrottle.lockedMessage(locked.get()));
            }
            passwordEncoder.matches(password, DUMMY_HASH);
            loginEvents.record(null, rawEmail, LoginEventService.Failure.UNKNOWN_EMAIL, ip, userAgent);
            throw new BusinessException(ErrorCode.INVALID_CREDENTIALS);
        }
        User user = found.get();
        // H3b: đang tạm khóa vì sai nhiều lần thì chặn trước khi so mật khẩu (nhập đúng cũng bị chặn).
        Optional<Instant> locked = LoginThrottle.lockedUntil(
                loginEvents.recentFailures(user.getId(), LoginThrottle.since(now, user.getPasswordChangedAt())), now);
        if (locked.isPresent()) {
            loginEvents.record(user.getId(), user.getEmail(), LoginEventService.Failure.TOO_MANY_ATTEMPTS, ip, userAgent);
            throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS, LoginThrottle.lockedMessage(locked.get()));
        }
        if (!passwordEncoder.matches(password, user.getPasswordHash())) {
            loginEvents.record(user.getId(), user.getEmail(), LoginEventService.Failure.WRONG_PASSWORD, ip, userAgent);
            throw new BusinessException(ErrorCode.INVALID_CREDENTIALS);
        }
        if (!user.isActive()) {
            loginEvents.record(user.getId(), user.getEmail(), LoginEventService.Failure.ACCOUNT_LOCKED, ip, userAgent);
            throw new BusinessException(ErrorCode.ACCOUNT_LOCKED);
        }
        if (user.getEmailVerifiedAt() == null) {
            // Gửi lại liên kết (tối đa 1 lần/phút) để khách không phải tìm nút "gửi lại".
            verification.sendIfDue(user);
            loginEvents.record(user.getId(), user.getEmail(), LoginEventService.Failure.EMAIL_NOT_VERIFIED, ip, userAgent);
            throw new BusinessException(ErrorCode.EMAIL_NOT_VERIFIED, "Email chưa được xác thực. Mở email LaundryOS gửi tới "
                    + user.getEmail() + " (xem cả mục Thư rác), bấm Xác thực email rồi đăng nhập lại");
        }
        user.setLastLoginAt(now);
        AuthTokens tokens = issue(user, UUID.randomUUID(), userAgent, ip);
        loginEvents.record(user.getId(), user.getEmail(), null, ip, userAgent);
        return tokens;
    }

    /**
     * Xoay vòng: token cũ bị thu hồi; dùng lại một token đã thu hồi = bị lộ, thu hồi cả chuỗi. Ngoại lệ (N1): mã vừa bị
     * thay gửi lại trong ân hạn thì cấp cặp mới cùng chuỗi, thu hồi mã thay thế mà client chưa nhận.
     */
    @Transactional(noRollbackFor = BusinessException.class)
    public AuthTokens refresh(String rawToken, String userAgent, String ip) {
        // Khóa tài khoản trước token (cùng thứ tự với UserService.endSessions): đổi mật khẩu cùng lúc thì hoặc token này đã
        // bị thu hồi, hoặc token mới phát ra kịp nằm trong danh sách bị thu hồi.
        Optional<UUID> owner = refreshTokens.findUserId(Tokens.sha256Hex(rawToken));
        if (owner.isPresent()) users.lockRow(owner.get());
        Optional<RefreshToken> foundToken = refreshTokens.findByTokenHash(Tokens.sha256Hex(rawToken));
        if (!foundToken.isPresent()) {
            throw new BusinessException(ErrorCode.INVALID_TOKEN);
        }
        RefreshToken token = foundToken.get();
        Instant now = clock.instant();
        boolean replay = false;
        if (token.getRevokedAt() != null) {
            if (!replayedWithinGrace(token, now)) {
                refreshTokens.revokeFamily(token.getFamilyId(), now);
                log.warn("Refresh token reuse detected for user {}; family revoked", token.getUserId());
                throw new BusinessException(ErrorCode.INVALID_TOKEN);
            }
            replay = true;
        }
        if (token.getExpiresAt().isBefore(now)) {
            throw new BusinessException(ErrorCode.INVALID_TOKEN);
        }
        Optional<User> foundUser = users.findById(token.getUserId());
        if (!foundUser.isPresent()) {
            throw new BusinessException(ErrorCode.INVALID_TOKEN);
        }
        User user = foundUser.get();
        if (!user.isActive()) {
            throw new BusinessException(ErrorCode.ACCOUNT_LOCKED);
        }
        if (replay) {
            // Client chưa từng nhận mã thay thế: thu hồi đúng mã đó (không đuổi theo chuỗi), giữ nguyên lúc thu hồi mã cũ
            // để ân hạn không bị kéo dài qua mỗi lần gửi lại.
            Optional<RefreshToken> lost = refreshTokens.findById(token.getReplacedBy());
            if (lost.isPresent() && lost.get().getRevokedAt() == null) {
                lost.get().setRevokedAt(now);
            }
            log.info("Refresh token replayed within grace for user {}; reissued", token.getUserId());
        }
        AuthTokens next = issue(user, token.getFamilyId(), userAgent, ip);
        if (!replay) {
            token.setRevokedAt(now);
        }
        Optional<RefreshToken> replacement = refreshTokens.findByTokenHash(Tokens.sha256Hex(next.getRefreshToken()));
        if (replacement.isPresent()) {
            token.setReplacedBy(replacement.get().getId());
        }
        return next;
    }

    /**
     * Mã đã bị thay bằng xoay vòng (không phải đăng xuất, đổi mật khẩu, thu hồi cả chuỗi: các lệnh đó để trống
     * replacedBy), gửi lại chưa quá ân hạn, và mã thay thế vẫn chưa bị thu hồi, tức client chưa từng dùng nó. Mã thay thế
     * đã bị thu hồi (đã xoay tiếp, đăng xuất, đổi mật khẩu ngay sau đó) thì vẫn coi là lộ: nếu không, kẻ giữ mã cũ mở được
     * nhánh thứ hai song song với nhánh thật và phát hiện lộ mã mất tác dụng.
     * <p>
     * Đánh đổi: hai yêu cầu làm mới cùng một mã gần như đồng thời đều thành công, nhưng bên nhận mã bị thu hồi khi cấp
     * lại sẽ giữ một mã chết (dùng nó là bị coi là lộ, hủy cả chuỗi). Client phải làm mới đơn luồng (web quản lý và web
     * khách đã khóa bằng Web Locks / single-flight).
     */
    private boolean replayedWithinGrace(RefreshToken token, Instant now) {
        if (token.getReplacedBy() == null || now.isAfter(token.getRevokedAt().plusSeconds(refreshReuseGraceSeconds))) {
            return false;
        }
        Optional<RefreshToken> replacement = refreshTokens.findById(token.getReplacedBy());
        return replacement.isPresent() && replacement.get().getRevokedAt() == null;
    }

    /**
     * Đăng xuất. Mặc định chỉ thiết bị gửi kèm refresh token của mình: thu hồi chuỗi token của lần đăng nhập đó, thiết bị khác vẫn
     * dùng được (VN-22); access token vừa bỏ còn hạn tối đa 15 phút phía máy chủ. {@code allDevices}, hoặc không
     * có refresh token của đúng người gọi (client cũ): đăng xuất mọi thiết bị, access token bị từ chối ngay.
     */
    @Transactional
    public void logout(UUID userId, String rawRefreshToken, boolean allDevices) {
        if (!allDevices && rawRefreshToken != null) {
            String hash = Tokens.sha256Hex(rawRefreshToken);
            if (refreshTokens.findUserId(hash).filter(userId::equals).isPresent()) {
                // Khóa tài khoản trước như refresh: token đang được làm mới cùng lúc cũng nằm trong chuỗi bị thu hồi.
                users.lockRow(userId);
                refreshTokens.findByTokenHash(hash).ifPresent(t -> refreshTokens.revokeFamily(t.getFamilyId(), clock.instant()));
                return;
            }
        }
        userService.endSessions(userService.get(userId));
    }

    /** Luôn trả lời giống nhau, không cho biết email có tồn tại hay không. */
    @Transactional
    public void forgotPassword(String rawEmail) {
        Optional<User> found = users.findByEmail(rawEmail.trim());
        if (!found.isPresent()) {
            return;
        }
        User user = found.get();
        if (!user.isActive()) {
            return;
        }
        Instant now = clock.instant();
        if (resetLinkJustSent(user, now)) {
            return;
        }
        emailResetLink(user, now);
    }

    /**
     * Quản trị viên bấm gửi liên kết đặt lại mật khẩu cho khách (HT8-12): cùng email với "Quên mật khẩu", nhưng báo rõ khi
     * chưa gửi được thay vì im lặng.
     */
    @Transactional
    public void sendResetLink(UUID userId, String rawReason) {
        String reason = Reasons.require(rawReason);
        User user = userService.get(userId);
        if (user.isDeleted()) throw new BusinessException(ErrorCode.ACCOUNT_DELETED);
        if (!user.isActive()) {
            throw new BusinessException(ErrorCode.ACCOUNT_LOCKED, "Tài khoản đang bị khóa. Mở khóa trước rồi gửi liên kết");
        }
        Instant now = clock.instant();
        if (resetLinkJustSent(user, now)) {
            throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS, "Liên kết vừa được gửi. Đợi 1 phút rồi gửi lại");
        }
        emailResetLink(user, now);
        audit.user("USER_RESET_LINK_SENT", "user", userId.toString(), reason, null, null);
    }

    private boolean resetLinkJustSent(User user, Instant now) {
        // UAT B10b: mỗi tài khoản chỉ nhận một email đặt lại mật khẩu mỗi 60 giây (tải lại trang hay đổi email không lách
        // được). Vẫn trả lời như mọi lần để không lộ email nào có tồn tại; liên kết đã gửi trước đó vẫn dùng được.
        Optional<PasswordResetToken> latest = resetTokens.findFirstByUserIdOrderByExpiresAtDesc(user.getId());
        return latest.isPresent() && latest.get().getExpiresAt().minusSeconds(resetSeconds)
                .isAfter(now.minusSeconds(RESET_RESEND_SECONDS));
    }

    private void emailResetLink(User user, Instant now) {
        resetTokens.invalidateAll(user.getId(), now);
        String raw = Tokens.random(32);
        PasswordResetToken t = new PasswordResetToken();
        t.setUserId(user.getId());
        t.setTokenHash(Tokens.sha256Hex(raw));
        t.setExpiresAt(now.plusSeconds(resetSeconds));
        resetTokens.save(t);
        email.sendAsync(user.getEmail(), EmailTemplates.passwordReset(user.getFullName(), resetUrl + "?token=" + raw,
                t.getExpiresAt(), ZoneId.of("Asia/Ho_Chi_Minh")));
    }

    /** UAT B10c: câu báo riêng cho liên kết đặt lại mật khẩu (khách nhận liên kết, không phải "mã xác thực"). */
    static final String RESET_LINK_INVALID = "Liên kết đặt lại mật khẩu không hợp lệ, đã được dùng hoặc đã hết hạn.";

    /** UAT B10c: kiểm tra liên kết khi mở trang, trước khi người dùng nhập mật khẩu mới. Không đổi gì. */
    @Transactional(readOnly = true)
    public void checkResetToken(String rawToken) {
        usable(resetTokens.readByTokenHash(Tokens.sha256Hex(rawToken)), clock.instant());
    }

    private PasswordResetToken usableResetToken(String rawToken, Instant now) {
        return usable(resetTokens.findByTokenHash(Tokens.sha256Hex(rawToken)), now);
    }

    private PasswordResetToken usable(Optional<PasswordResetToken> foundToken, Instant now) {
        if (!foundToken.isPresent()) {
            throw new BusinessException(ErrorCode.INVALID_TOKEN, RESET_LINK_INVALID);
        }
        PasswordResetToken t = foundToken.get();
        if (t.getUsedAt() != null || t.getExpiresAt().isBefore(now)) {
            throw new BusinessException(ErrorCode.INVALID_TOKEN, RESET_LINK_INVALID);
        }
        return t;
    }

    @Transactional
    public void resetPassword(String rawToken, String newPassword) {
        Instant now = clock.instant();
        PasswordResetToken t = usableResetToken(rawToken, now);
        Optional<User> foundUser = users.findById(t.getUserId());
        if (!foundUser.isPresent()) {
            throw new BusinessException(ErrorCode.INVALID_TOKEN, RESET_LINK_INVALID);
        }
        User user = foundUser.get();
        UserDtos.requirePasswordFits(newPassword);
        resetTokens.invalidateAll(user.getId(), now);
        user.setPasswordHash(passwordEncoder.encode(newPassword));
        user.setMustChangePassword(false);
        user.setPasswordChangedAt(now); // mở khóa đăng nhập: mở được liên kết trong hộp thư = chủ tài khoản (LoginThrottle)
        t.setUsedAt(now);
        if (user.getEmailVerifiedAt() == null) {
            // Mở được liên kết đặt lại mật khẩu trong hộp thư = email là thật.
            user.setEmailVerifiedAt(now);
        }
        userService.endSessions(user);
    }

    /**
     * Đổi mật khẩu: mọi phiên khác (thiết bị khác, token cũ) bị đăng xuất ngay; thiết bị vừa đổi nhận cặp token mới để
     * không phải đăng nhập lại.
     */
    @Transactional
    public AuthTokens changePassword(UUID userId, String current, String next, String userAgent, String ip) {
        User user = userService.get(userId);
        if (!passwordEncoder.matches(current, user.getPasswordHash())) {
            throw new BusinessException(ErrorCode.WRONG_PASSWORD);
        }
        UserDtos.requirePasswordFits(next);
        // Kiểm sau mật khẩu hiện tại. Đặt lại mật khẩu (quên, Quản trị viên đặt) không áp quy tắc này (UAT E4).
        if (passwordEncoder.matches(next, user.getPasswordHash())) {
            throw new BusinessException(ErrorCode.SAME_PASSWORD);
        }
        resetTokens.invalidateAll(userId, clock.instant()); // liên kết "quên mật khẩu" đã gửi trước đó không dùng được nữa
        user.setPasswordHash(passwordEncoder.encode(next));
        user.setPasswordChangedAt(clock.instant());
        user.setMustChangePassword(false);
        userService.endSessions(user);
        return issue(user, UUID.randomUUID(), userAgent, ip);
    }

    private AuthTokens issue(User user, UUID familyId, String userAgent, String ip) {
        String raw = Tokens.random(32);
        RefreshToken token = new RefreshToken();
        token.setUserId(user.getId());
        token.setTokenHash(Tokens.sha256Hex(raw));
        token.setFamilyId(familyId);
        token.setExpiresAt(clock.instant().plusSeconds(refreshSeconds));
        token.setUserAgent(userAgent == null ? null : userAgent.substring(0, Math.min(255, userAgent.length())));
        token.setIpAddress(ip);
        refreshTokens.save(token);
        String access = jwt.issue(user.getId(), user.getEmail(), user.roleSet(), user.getTokenVersion());
        return new AuthTokens(access, raw, jwt.expirationSeconds(), "Bearer", UserView.of(user));
    }
}
