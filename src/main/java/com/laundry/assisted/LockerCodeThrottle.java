package com.laundry.assisted;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Chặn đoán mã nhập tay ở kiosk, hai bộ đếm riêng trong bộ nhớ (HT2-02, HT4-12):
 * <ul>
 *   <li>Mã mở tủ 6 số: đếm theo kiosk, vì mã không gắn với đơn nào khi gõ sai. Bị khóa thì khách vẫn quét QR hoặc nhập mã đơn
 *       và 4 số cuối điện thoại.</li>
 *   <li>Mã đơn + 4 số cuối điện thoại: đếm theo mã đơn đã gõ (ở mọi kiosk). Khách này gõ sai không chặn đơn của khách khác;
 *       mã không có thật cũng đếm như mã thật để không lộ mã nào tồn tại. Yêu cầu hoàn tiền ở kiosk nhập sai số điện thoại của
 *       đơn cũng tính vào bộ đếm này (VO-01).</li>
 * </ul>
 * Sai {@link #MAX_FAILURES} lần trong {@link #WINDOW} thì khóa {@link #LOCKOUT}; quét QR không bị chặn vì mã QR không đoán được.
 * Lần sai vừa làm khóa đã trả {@link ErrorCode#TOO_MANY_REQUESTS} như các lần sau, để kiosk báo tạm khóa ngay ở lần đó (T9-01).
 * Tra đúng thì xóa đếm. Khởi động lại ứng dụng thì mất đếm: chấp nhận được, vì kẻ đoán mã vẫn chỉ thử được vài lần mỗi lần
 * khởi động.
 */
@Component
public class LockerCodeThrottle {

    /** Số lần tra sai trong {@link #WINDOW} thì khóa. */
    public static final int MAX_FAILURES = 5;
    /** Khoảng thời gian đếm lần sai. */
    public static final Duration WINDOW = Duration.ofMinutes(10);
    /** Thời gian khóa nhập mã sau lần sai thứ {@link #MAX_FAILURES}. */
    public static final Duration LOCKOUT = Duration.ofMinutes(10);
    /** Số mã đơn nhớ cùng lúc; quá mức thì bỏ mã gõ sai lần đầu lâu nhất. */
    static final int MAX_ORDER_CODES = 2_000;

    private final Clock clock;
    private final Map<UUID, State> kiosks = new LinkedHashMap<>();
    private final Map<String, State> orderCodes = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, State> eldest) {
            return size() > MAX_ORDER_CODES;
        }
    };
    /** Mã đơn + 4 số cuối vừa sai ở màn tủ của từng kiosk; xem {@link #failedAtLocker}. */
    private final Map<UUID, String> lockerGuesses = new LinkedHashMap<>();

    public LockerCodeThrottle(Clock clock) {
        this.clock = clock;
    }

    /** Các lần sai gần đây và mốc hết khóa. */
    private static final class State {
        private final Deque<Instant> failures = new ArrayDeque<>();
        private Instant lockedUntil;
        /** Mã mở tủ sai gần nhất; xem {@link #failed}. */
        private String lastOtp;
    }

    // ---- Mã mở tủ 6 số: theo kiosk

    /** Ném {@link ErrorCode#TOO_MANY_REQUESTS} khi kiosk đang bị khóa nhập mã mở tủ. */
    public synchronized void check(UUID kioskId) {
        long minutes = kioskId == null ? 0 : lockedMinutes(kiosks.get(kioskId));
        if (minutes > 0) throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS, otpLocked(minutes));
    }

    /**
     * Ghi một lần sai mã mở tủ; trả số lần thử còn lại, 0 = kiosk vừa bị khóa. Gửi lại đúng mã vừa sai (màn tự gửi khi đủ 6 số
     * rồi khách bấm "Mở tủ") thì không tính thêm (L2-02): mã đó đã biết là sai, không giúp đoán mã.
     */
    public synchronized int failed(UUID kioskId, String otp) {
        if (kioskId == null) return MAX_FAILURES;
        State s = kiosks.computeIfAbsent(kioskId, k -> new State());
        String typed = otp.replaceAll("\\s", "");
        forgetOld(s);
        if (typed.equals(s.lastOtp) && !s.failures.isEmpty()) return MAX_FAILURES - s.failures.size();
        s.lastOtp = typed;
        return count(s);
    }

    /** Đúng mã mở tủ: xóa đếm của kiosk. */
    public synchronized void succeeded(UUID kioskId) {
        if (kioskId != null) kiosks.remove(kioskId);
    }

    /** Lỗi sai mã mở tủ, theo số lần thử còn lại {@link #failed} trả về; hết lần thử là lỗi khóa. */
    public static BusinessException wrongOtp(int left) {
        return left > 0 ? new BusinessException(ErrorCode.NOT_FOUND,
                "Mã mở tủ không đúng hoặc đã hết hạn. Còn " + left + " lần thử. Bạn cũng có thể quét QR trên vé.")
                : new BusinessException(ErrorCode.TOO_MANY_REQUESTS, otpLocked(LOCKOUT.toMinutes()));
    }

    private static String otpLocked(long minutes) {
        return "Nhập sai mã mở tủ nhiều lần, chờ " + minutes + " phút rồi thử lại. Bạn vẫn quét được QR trên vé, "
                + "hoặc nhập mã đơn và 4 số cuối điện thoại.";
    }

    // ---- Mã đơn + 4 số cuối điện thoại: theo mã đơn

    /** Khóa so sánh của một lần nhập mã đơn + 4 số cuối. */
    public static String guess(String orderCode, String phoneLast4) {
        return codeKey(orderCode) + ":" + phoneLast4;
    }

    private static String codeKey(String orderCode) {
        return orderCode.trim().toUpperCase();
    }

    /**
     * Ném {@link ErrorCode#TOO_MANY_REQUESTS} khi mã đơn đang bị khóa. Đúng lần gõ vừa sai ở màn tủ thì cho tra tiếp ở
     * /lookup: lần đó đã được đếm, và khách gõ đúng ở lần thứ năm (đơn tự giặt có đồ để quên) không bị chặn oan.
     */
    public synchronized void checkOrder(UUID kioskId, String orderCode, String phoneLast4) {
        if (kioskId == null || orderCode == null) return;
        if (guess(orderCode, phoneLast4).equals(lockerGuesses.get(kioskId))) return;
        long minutes = lockedMinutes(orderCodes.get(codeKey(orderCode)));
        if (minutes > 0) throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS, orderLocked(orderCode, minutes));
    }

    /**
     * Sai mã đơn + 4 số cuối ở màn tủ (/locker/scan). Kiosk tra tiếp cùng mã đó ở /lookup (khách tới lấy đồ để quên), nên nhớ
     * lại để {@link #failedAtCheckIn} không tính một lần gõ thành hai lần sai. Trả số lần thử còn lại của mã đơn.
     */
    public synchronized int failedAtLocker(UUID kioskId, String orderCode, String phoneLast4) {
        if (kioskId == null) return MAX_FAILURES;
        lockerGuesses.put(kioskId, guess(orderCode, phoneLast4));
        return count(orderCodes.computeIfAbsent(codeKey(orderCode), k -> new State()));
    }

    /** Sai mã đơn + 4 số cuối ở luồng tự phục vụ; đúng mã vừa bị tính ở màn tủ thì không tính lại. */
    public synchronized int failedAtCheckIn(UUID kioskId, String orderCode, String phoneLast4) {
        if (kioskId == null) return MAX_FAILURES;
        boolean counted = guess(orderCode, phoneLast4).equals(lockerGuesses.remove(kioskId));
        State s = orderCodes.computeIfAbsent(codeKey(orderCode), k -> new State());
        if (!counted) return count(s);
        return lockedMinutes(s) > 0 ? 0 : MAX_FAILURES - s.failures.size();
    }

    /** Đúng mã đơn và 4 số cuối: xóa đếm của mã đơn đó. */
    public synchronized void orderSucceeded(UUID kioskId, String orderCode) {
        if (kioskId != null) lockerGuesses.remove(kioskId);
        if (orderCode != null) orderCodes.remove(codeKey(orderCode));
    }

    /** Lỗi sai mã đơn / 4 số cuối, theo số lần thử còn lại; hết lần thử là lỗi khóa. */
    public static BusinessException wrongOrder(String orderCode, int left) {
        return left > 0 ? new BusinessException(ErrorCode.NOT_FOUND,
                "Mã đơn hoặc 4 số cuối điện thoại không đúng. Còn " + left + " lần thử. Bạn cũng có thể quét QR trên vé.")
                : new BusinessException(ErrorCode.TOO_MANY_REQUESTS, orderLocked(orderCode, LOCKOUT.toMinutes()));
    }

    private static String orderLocked(String orderCode, long minutes) {
        return codeLocked(orderCode, minutes) + ", quét QR trên vé, hoặc gọi nhân viên.";
    }

    /** Bộ đếm chung cho tra đơn và yêu cầu hoàn tiền, nên không nói riêng cái nào sai (VO-12, T7-04). */
    private static String codeLocked(String orderCode, long minutes) {
        return "Nhập sai mã đơn hoặc số điện thoại nhiều lần nên mã " + codeKey(orderCode) + " tạm khóa. Chờ " + minutes
                + " phút rồi thử lại";
    }

    // ---- Mã đơn + số điện thoại đầy đủ (yêu cầu hoàn tiền ở kiosk): chung bộ đếm theo mã đơn

    /** Ném {@link ErrorCode#TOO_MANY_REQUESTS} khi mã đơn đang bị khóa. */
    public synchronized void checkOrderPhone(String orderCode) {
        long minutes = lockedMinutes(orderCodes.get(codeKey(orderCode)));
        if (minutes > 0) throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS, orderPhoneLocked(orderCode, minutes));
    }

    /** Sai số điện thoại của đơn; trả số lần thử còn lại, 0 = mã đơn vừa bị khóa. */
    public synchronized int failedOrderPhone(String orderCode) {
        return count(orderCodes.computeIfAbsent(codeKey(orderCode), k -> new State()));
    }

    /** Lỗi sai số điện thoại của đơn, theo số lần thử còn lại; hết lần thử là lỗi khóa. */
    public static BusinessException wrongOrderPhone(String orderCode, int left) {
        return left > 0 ? new BusinessException(ErrorCode.VALIDATION_FAILED,
                "Số điện thoại không khớp với đơn này. Nhập số đã dùng khi đặt đơn, hoặc gọi nhân viên.")
                : new BusinessException(ErrorCode.TOO_MANY_REQUESTS, orderPhoneLocked(orderCode, LOCKOUT.toMinutes()));
    }

    private static String orderPhoneLocked(String orderCode, long minutes) {
        return codeLocked(orderCode, minutes) + ", hoặc gọi nhân viên.";
    }

    // ---- Chung

    /** Số phút còn khóa (làm tròn lên); 0 = không khóa. */
    private long lockedMinutes(State s) {
        Instant now = clock.instant();
        if (s == null || s.lockedUntil == null || !now.isBefore(s.lockedUntil)) return 0;
        return Math.max(1, (Duration.between(now, s.lockedUntil).toSeconds() + 59) / 60);
    }

    /** Ghi một lần sai, trả số lần thử còn lại; đủ {@link #MAX_FAILURES} lần trong {@link #WINDOW} thì khóa. */
    private int count(State s) {
        Instant now = clock.instant();
        forgetOld(s);
        s.failures.addLast(now);
        if (s.failures.size() < MAX_FAILURES) return MAX_FAILURES - s.failures.size();
        s.lockedUntil = now.plus(LOCKOUT);
        s.failures.clear();
        return 0;
    }

    private void forgetOld(State s) {
        Instant from = clock.instant().minus(WINDOW);
        while (!s.failures.isEmpty() && !s.failures.peekFirst().isAfter(from)) s.failures.pollFirst();
    }
}
