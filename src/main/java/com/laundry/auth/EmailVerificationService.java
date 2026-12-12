package com.laundry.auth;

import com.laundry.common.Tokens;
import com.laundry.notification.EmailSender;
import com.laundry.notification.EmailTemplates;
import com.laundry.user.User;
import com.laundry.user.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Optional;

/**
 * Xác thực email của tài khoản khách tự đăng ký: gửi liên kết dùng một lần; bấm liên kết thì users.email_verified_at
 * được ghi và khách đăng nhập được. Gửi lại tối đa một lần mỗi {@link #RESEND_SECONDS} giây cho mỗi tài khoản.
 */
@Service
@RequiredArgsConstructor
public class EmailVerificationService {

    static final long RESEND_SECONDS = 60;
    static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    /** Kết quả bấm liên kết. */
    public enum Result { VERIFIED, ALREADY_VERIFIED, INVALID }

    private final EmailVerificationTokenRepository tokens;
    private final UserRepository users;
    private final EmailSender email;
    private final Clock clock;

    @Value("${app.auth.verify-url}")
    private String verifyUrl;
    @Value("${app.auth.verify-token-expiration-seconds:86400}")
    private long expirationSeconds;

    /** Gửi liên kết mới; liên kết cũ chưa dùng hết hiệu lực. */
    @Transactional
    public void send(User user) {
        Instant now = clock.instant();
        tokens.invalidateAll(user.getId(), now);
        String raw = Tokens.random(32);
        EmailVerificationToken t = new EmailVerificationToken();
        t.setUserId(user.getId());
        t.setTokenHash(Tokens.sha256Hex(raw));
        t.setExpiresAt(now.plusSeconds(expirationSeconds));
        t.setCreatedAt(now);
        tokens.save(t);
        email.sendAsync(user.getEmail(), EmailTemplates.verifyEmail(user.getFullName(), verifyUrl + "?token=" + raw,
                t.getExpiresAt(), ZONE));
    }

    /** Liên kết gửi gần nhất đã hết hạn (hoặc chưa từng gửi). */
    @Transactional(readOnly = true)
    public boolean linkExpired(User user) {
        Optional<EmailVerificationToken> last = tokens.findFirstByUserIdOrderByCreatedAtDesc(user.getId());
        return !last.isPresent() || last.get().getExpiresAt().isBefore(clock.instant());
    }

    /** Gửi lại nếu tài khoản chưa xác thực và lần gửi trước đã cách đủ {@link #RESEND_SECONDS} giây. */
    @Transactional
    public boolean sendIfDue(User user) {
        if (user.getEmailVerifiedAt() != null || !user.isActive()) {
            return false;
        }
        Optional<EmailVerificationToken> last = tokens.findFirstByUserIdOrderByCreatedAtDesc(user.getId());
        if (last.isPresent() && last.get().getCreatedAt() != null
                && last.get().getCreatedAt().plusSeconds(RESEND_SECONDS).isAfter(clock.instant())) {
            return false;
        }
        send(user);
        return true;
    }

    /** Gửi lại theo email; luôn im lặng, không cho biết email có tồn tại hay đã xác thực chưa. */
    @Transactional
    public void resend(String rawEmail) {
        Optional<User> found = users.findByEmail(rawEmail.trim());
        if (found.isPresent()) {
            sendIfDue(found.get());
        }
    }

    @Transactional
    public Result verify(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return Result.INVALID;
        }
        Optional<EmailVerificationToken> found = tokens.findByTokenHash(Tokens.sha256Hex(rawToken.trim()));
        if (!found.isPresent()) {
            return Result.INVALID;
        }
        EmailVerificationToken t = found.get();
        Optional<User> user = users.findById(t.getUserId());
        if (!user.isPresent()) {
            return Result.INVALID;
        }
        if (user.get().getEmailVerifiedAt() != null) {
            // Bấm lại liên kết cũ sau khi đã xác thực: báo đã xong, không báo lỗi.
            return Result.ALREADY_VERIFIED;
        }
        Instant now = clock.instant();
        if (t.getUsedAt() != null || t.getExpiresAt().isBefore(now)) {
            return Result.INVALID;
        }
        t.setUsedAt(now);
        user.get().setEmailVerifiedAt(now);
        tokens.invalidateAll(t.getUserId(), now);
        return Result.VERIFIED;
    }
}
