package com.laundry.order;

import com.laundry.common.Tokens;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Mã QR của đơn / biên nhận / vé locker: HMAC(bí mật, loại|id), không chứa thông tin cá nhân (§7.4).
 * App tính lại được bất cứ lúc nào để hiện QR; DB chỉ lưu SHA-256 của mã để kiosk tra.
 */
@Component
public class QrCodes {

    private final String secret;

    public QrCodes(@Value("${app.qr.secret:${app.jwt.secret}}") String secret) {
        this.secret = secret;
    }

    public String orderToken(UUID orderId) {
        return "O" + Tokens.hmacSha256Hex(secret, "order|" + orderId).substring(0, 31);
    }

    /**
     * Mã của trang theo dõi đơn (khách vãng lai quét QR trên kiosk, không cần tài khoản): chỉ xem và báo "đã lấy đồ",
     * khác mã check-in nên lộ đường dẫn cũng không dùng máy được.
     */
    public String trackToken(UUID orderId) {
        return "T" + Tokens.hmacSha256Hex(secret, "track|" + orderId).substring(0, 31);
    }

    public boolean validTrackToken(UUID orderId, String token) {
        return token != null && java.security.MessageDigest.isEqual(trackToken(orderId).getBytes(
                java.nio.charset.StandardCharsets.UTF_8), token.trim().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public String lockerTicketToken(UUID assignmentId) {
        return "L" + Tokens.hmacSha256Hex(secret, "locker|" + assignmentId).substring(0, 31);
    }

    /** Số lần thử biến thể mã mở tủ khi trùng với một vé đang hiệu lực (xác suất mỗi lần cỡ 1/10^6). */
    public static final int LOCKER_OTP_VARIANTS = 10;
    private static final int LOCKER_OTP_SPACE = 1_000_000;

    /**
     * Mã mở tủ 6 số của vé gửi / nhận đồ: suy ra từ bí mật và id vé nên app tính lại được để hiện, DB chỉ lưu
     * {@link #lockerOtpHash}. {@code variant} > 0 chỉ dùng khi mã biến thể 0 trùng một vé đang hiệu lực khác.
     * Luôn đúng 6 chữ số, cho phép số 0 đầu.
     */
    public String lockerOtp(UUID assignmentId, int variant) {
        String data = "locker-otp|" + assignmentId + (variant == 0 ? "" : "|" + variant);
        long n = Long.parseLong(Tokens.hmacSha256Hex(secret, data).substring(0, 8), 16);
        return String.format("%06d", n % LOCKER_OTP_SPACE);
    }

    /** Dạng lưu của mã mở tủ: HMAC có khóa, vì băm trơn 6 chữ số thì ai đọc được DB cũng dò ra mã. */
    public String lockerOtpHash(String otp) {
        return Tokens.hmacSha256Hex(secret, "locker-otp-hash|" + otp.trim());
    }

    /** Mã rõ của vé từ {@code otpHash} đã lưu (dò các biến thể); null khi vé không có mã. */
    public String lockerOtpOf(UUID assignmentId, String otpHash) {
        if (otpHash == null) return null;
        for (int v = 0; v < LOCKER_OTP_VARIANTS; v++) {
            String otp = lockerOtp(assignmentId, v);
            if (Tokens.constantTimeEquals(lockerOtpHash(otp), otpHash)) return otp;
        }
        return null;
    }

    /** "123456" → "123 456" cho dễ đọc trong tin báo. */
    public static String groupOtp(String otp) {
        return otp == null || otp.length() != 6 ? otp : otp.substring(0, 3) + " " + otp.substring(3);
    }

    /**
     * Dấu một chiều thay cho số điện thoại ở lượt dùng mã khuyến mãi khi khách xóa tài khoản: đăng ký lại bằng số cũ vẫn bị
     * đếm đủ lượt. Có khóa vì số điện thoại ít khả năng, băm trơn thì ai đọc được DB cũng dò ra số. Trộn mã khuyến mãi nên
     * dấu của cùng một số ở hai mã khác nhau không ghép lại được. Đổi bí mật thì các dấu cũ hết khớp.
     */
    public String phoneMark(UUID promotionId, String phone) {
        return "#" + Tokens.hmacSha256Hex(secret, "promotion-phone|" + promotionId + "|" + phone).substring(0, 15);
    }

    public static String hash(String token) {
        return Tokens.sha256Hex(token.trim());
    }
}
