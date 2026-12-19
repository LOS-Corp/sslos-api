package com.laundry.auth;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Hạ-1 (H3b): chặn đoán mật khẩu theo tài khoản. Sai mật khẩu {@link #MAX_FAILURES} lần trong {@link #WINDOW} thì từ lần
 * sai thứ năm tài khoản bị khóa đăng nhập đúng {@link #LOCKOUT}, kể cả khi nhập đúng mật khẩu.
 * <p>
 * Không khóa theo IP: backend production chạy sau Cloudflare Tunnel nên địa chỉ nhìn thấy là địa chỉ của tunnel, khóa theo
 * IP sẽ khóa mọi người cùng lúc. Đánh đổi: ai biết email có thể cố tình nhập sai để khóa tài khoản đó 15 phút; chủ tài
 * khoản vẫn đặt lại mật khẩu qua email được (đặt lại mật khẩu và làm mới phiên không bị khóa).
 * <p>
 * Chỉ đếm lần sai mật khẩu ({@code WRONG_PASSWORD}); lần bị chặn trong lúc khóa ghi {@code TOO_MANY_ATTEMPTS} và không
 * được đếm, nên thử tiếp trong lúc khóa không kéo dài khóa. Đặt lại mật khẩu qua email (hoặc đổi mật khẩu) mở khóa ngay:
 * chỉ đếm lần sai sau {@code users.password_changed_at} (V50), vì mở được liên kết trong hộp thư chứng tỏ là chủ tài khoản.
 */
public final class LoginThrottle {

    public static final int MAX_FAILURES = 5;
    public static final Duration WINDOW = Duration.ofMinutes(15);
    public static final Duration LOCKOUT = Duration.ofMinutes(15);
    /** Lần sai cũ hơn khoảng này không còn ảnh hưởng tới khóa hiện tại. */
    public static final Duration LOOKBACK = WINDOW.plus(LOCKOUT);

    public static final String LOCKED_MESSAGE =
            "Bạn đã nhập sai quá nhiều lần. Tài khoản tạm khóa đăng nhập 15 phút, vui lòng thử lại sau.";

    private LoginThrottle() {
    }

    /** Mốc bắt đầu đếm lần sai: {@link #LOOKBACK} trước {@code now}, hoặc muộn hơn nếu vừa đặt lại / đổi mật khẩu. */
    public static Instant since(Instant now, Instant passwordChangedAt) {
        Instant start = now.minus(LOOKBACK);
        return passwordChangedAt != null && passwordChangedAt.isAfter(start) ? passwordChangedAt : start;
    }

    /**
     * Thời điểm hết khóa nếu tài khoản đang bị khóa lúc {@code now}. {@code failures}: các lần sai mật khẩu trong
     * {@link #LOOKBACK} gần nhất, thứ tự bất kỳ.
     */
    public static Optional<Instant> lockedUntil(List<Instant> failures, Instant now) {
        List<Instant> sorted = new ArrayList<>(failures);
        sorted.sort(null);
        Instant until = null;
        for (int i = MAX_FAILURES - 1; i < sorted.size(); i++) {
            Instant fifth = sorted.get(i);
            Instant first = sorted.get(i - MAX_FAILURES + 1);
            if (Duration.between(first, fifth).compareTo(WINDOW) > 0) continue;
            Instant end = fifth.plus(LOCKOUT);
            if (now.isBefore(end) && (until == null || end.isAfter(until))) until = end;
        }
        return Optional.ofNullable(until);
    }
}
