package com.laundry.order;

import com.laundry.common.Phones;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.user.User;
import com.laundry.user.UserRepository;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.Optional;
import java.util.UUID;

/**
 * Khách không có tài khoản (hoặc không đăng nhập) tra cứu đơn bằng mã đơn + số điện thoại đã nhập lúc đặt: đổi ra id và mã
 * trang theo dõi, như quét QR trên kiosk. Bắt cả số đầy đủ (không chỉ 4 số cuối như ở kiosk) vì trang này mở trên Internet;
 * sai quá {@link #MAX_FAILURES} lần trong {@link #WINDOW_MINUTES} phút từ một địa chỉ thì tạm chặn, để khỏi dò mã đơn.
 * Mọi trường hợp sai (không có mã, sai số) trả cùng một lỗi, không lộ mã đơn nào tồn tại.
 */
@Service
public class TrackLookup {

    static final int MAX_FAILURES = 10;
    static final int WINDOW_MINUTES = 15;

    private final OrderRepository orders;
    private final UserRepository users;
    private final QrCodes qr;
    private final AttemptLimiter limiter;

    public TrackLookup(OrderRepository orders, UserRepository users, QrCodes qr, Clock clock) {
        this.orders = orders;
        this.users = users;
        this.qr = qr;
        this.limiter = new AttemptLimiter(clock, MAX_FAILURES, WINDOW_MINUTES * 60_000L);
    }

    /** id đơn và mã trang theo dõi; trang /track/{id}/{token} của web khách. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Link {
        private final UUID id;
        private final String token;

        public Link(UUID id, String token) {
            this.id = id;
            this.token = token;
        }
    }

    @Transactional(readOnly = true)
    public Link find(String code, String rawPhone, String address) {
        if (limiter.blocked(address)) {
            throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS,
                    "Nhập sai quá nhiều lần. Vui lòng thử lại sau " + WINDOW_MINUTES + " phút.");
        }
        // Số sai định dạng là lỗi gõ, không phải dò: báo ngay, không tính lần sai.
        String phone = Phones.normalizeForLookup(rawPhone);
        String normalizedCode = code == null ? "" : code.trim().toUpperCase();
        Optional<Order> found = normalizedCode.isEmpty() ? Optional.<Order>empty() : orders.findByCode(normalizedCode);
        if (found.isPresent() && matches(found.get(), accountPhone(found.get()), phone)) {
            Order o = found.get();
            return new Link(o.getId(), qr.trackToken(o.getId()));
        }
        limiter.fail(address);
        throw BusinessException.notFound("đơn có mã và số điện thoại này");
    }

    /**
     * Người đang mở trang theo dõi phải nhập đúng số điện thoại của đơn mới đổi được nơi nhận tiền: có link (ảnh chụp, lịch sử
     * trình duyệt) là chưa đủ. Chung bộ đếm lần sai với {@link #find}.
     */
    void requirePhone(Order o, String rawPhone, String address) {
        if (limiter.blocked(address)) {
            throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS,
                    "Nhập sai quá nhiều lần. Vui lòng thử lại sau " + WINDOW_MINUTES + " phút.");
        }
        if (o.getGuestPhone() == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "Đơn này không có số điện thoại. Điền tài khoản nhận tiền ở kiosk hoặc gặp nhân viên.");
        }
        if (matches(o, null, Phones.normalizeForLookup(rawPhone))) return;
        limiter.fail(address);
        throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Số điện thoại không khớp với đơn");
    }

    /** Số khách nhập ở kiosk, hoặc số của tài khoản đặt đơn. */
    static boolean matches(Order o, String accountPhone, String phone) {
        if (phone == null) {
            return false;
        }
        return phone.equals(o.getGuestPhone()) || phone.equals(accountPhone);
    }

    private String accountPhone(Order o) {
        if (o.getCustomerId() == null) {
            return null;
        }
        Optional<User> user = users.findById(o.getCustomerId());
        return user.isPresent() ? user.get().getPhone() : null;
    }
}
