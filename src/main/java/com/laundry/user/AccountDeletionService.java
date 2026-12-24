package com.laundry.user;

import com.laundry.audit.AuditService;
import com.laundry.common.AfterCommit;
import com.laundry.common.Money;
import com.laundry.common.Tokens;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.notification.EmailContent;
import com.laundry.notification.EmailSender;
import com.laundry.notification.EmailTemplates;
import com.laundry.order.BookingService;
import com.laundry.order.BookingSupport;
import com.laundry.security.Role;
import com.laundry.user.AccountDeletionStore.OrderRef;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * TK-21: khách tự xóa tài khoản. Dòng users giữ lại dưới tên vô danh ({@link User#anonymize}) vì đơn, thanh toán, ví và nhật
 * ký còn trỏ tới; email và số điện thoại được nhả ra để đăng ký thành tài khoản mới. Còn việc dở với cửa hàng thì chưa xóa
 * được ({@link Reason}). Lịch sử đăng nhập và nhật ký thao tác bất biến nên không đụng tới.
 */
@Service
@RequiredArgsConstructor
public class AccountDeletionService {

    /** Vì sao chưa xóa được. Hai mục cuối: không cho xóa rồi đăng ký lại để thoát lệnh khóa / phạt vi phạm. */
    public enum Reason {
        OPEN_ORDER, FOUND_ITEM, LOCKER_ITEM, REFUND_PENDING, WALLET_BALANCE, WITHDRAWAL_PENDING, OPEN_TICKET, BOOKING_BANNED,
        VIOLATION_PENALTY
    }

    private static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("HH:mm dd/MM/yyyy").withZone(ZONE);

    private final UserRepository users;
    private final UserService userService;
    private final AccountDeletionStore store;
    private final BookingService booking;
    private final BookingSupport schedule;
    private final PasswordEncoder passwordEncoder;
    private final AuditService audit;
    private final EmailSender email;
    private final Clock clock;

    /** Một việc còn dở; {@code orderId}, {@code orderCode} chỉ có khi việc đó thuộc một đơn. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Blocker {
        private final Reason code;
        private final String message;
        private final UUID orderId;
        private final String orderCode;

        public Blocker(Reason code, String message, UUID orderId, String orderCode) {
            this.code = code;
            this.message = message;
            this.orderId = orderId;
            this.orderCode = orderCode;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Check {
        private final boolean allowed;
        private final List<Blocker> blockers;

        public Check(List<Blocker> blockers) {
            this.allowed = blockers.isEmpty();
            this.blockers = blockers;
        }
    }

    @Transactional(readOnly = true)
    public Check check(UUID userId) {
        return new Check(blockers(customer(userId)));
    }

    @Transactional
    public void delete(UUID userId, String password) {
        User u = customer(userId);
        if (!passwordEncoder.matches(password, u.getPasswordHash())) throw new BusinessException(ErrorCode.WRONG_PASSWORD);
        // Khóa lịch rồi khóa tài khoản trước khi kiểm: đơn đang đặt, khoản đang cộng ví cùng lúc hoặc được thấy ở đây, hoặc chờ
        // xóa xong và bị từ chối (BookingService, LaundryService, IssueCompensationService).
        schedule.lockSchedule();
        users.lockRow(userId);
        List<Blocker> blockers = blockers(u);
        if (!blockers.isEmpty()) {
            throw new BusinessException(ErrorCode.ACCOUNT_DELETE_BLOCKED, ErrorCode.ACCOUNT_DELETE_BLOCKED.message(),
                    Map.of("blockers", blockers));
        }

        Instant now = clock.instant();
        String address = u.getEmail();
        EmailContent goodbye = EmailTemplates.accountDeleted(u.getFullName(), now, ZONE);
        userService.endSessions(u);
        u.anonymize(now, unusedPhone(), passwordEncoder.encode(Tokens.random(32)));
        users.saveAndFlush(u);
        store.erase(userId);
        audit.user("USER_DELETED", "user", userId.toString(), "Khách tự xóa tài khoản", null, null);
        AfterCommit.run(new Runnable() {
            @Override
            public void run() {
                email.sendAsync(address, goodbye);
            }
        });
    }

    private User customer(UUID userId) {
        User u = userService.get(userId);
        if (u.isDeleted()) throw new BusinessException(ErrorCode.ACCOUNT_DELETED);
        if (!u.roleSet().equals(EnumSet.of(Role.CUSTOMER))) {
            throw new BusinessException(ErrorCode.FORBIDDEN,
                    "Chỉ tài khoản khách tự xóa được. Tài khoản của cửa hàng do Quản trị viên quản lý.");
        }
        return u;
    }

    private List<Blocker> blockers(User u) {
        UUID id = u.getId();
        List<Blocker> out = new ArrayList<>();
        for (OrderRef o : store.openOrders(id)) out.add(of(Reason.OPEN_ORDER, openOrderMessage(o), o));
        for (OrderRef o : store.foundItemOrders(id)) {
            out.add(of(Reason.FOUND_ITEM, "Cửa hàng đang giữ đồ bạn để quên ở đơn " + o.getCode() + ".", o));
        }
        for (OrderRef o : store.closedOrdersInLocker(id)) {
            out.add(of(Reason.LOCKER_ITEM, "Đồ của đơn " + o.getCode() + " còn trong tủ.", o));
        }
        for (OrderRef o : store.unreturnedPaymentOrders(id)) {
            out.add(of(Reason.REFUND_PENDING, "Đơn " + o.getCode() + " còn "
                    + Money.format(store.unreturnedAmount(o.getId())) + " không được ghi nhận, cửa hàng chưa trả lại bạn. "
                    + "Cửa hàng sẽ chuyển trả khi bạn gửi yêu cầu.", o));
        }
        long pending = store.pendingWithdrawals(id);
        long[] wallet = store.wallet(id);
        if (wallet[0] != 0) {
            out.add(of(Reason.WALLET_BALANCE, "Ví còn " + Money.format(wallet[0]) + ". Rút toàn bộ số dư về ngân hàng hoặc dùng hết trước.", null));
        } else if (wallet[1] != 0 && pending == 0) {
            out.add(of(Reason.WALLET_BALANCE, "Ví còn " + Money.format(wallet[1]) + " đang giữ.", null));
        }
        if (pending > 0) {
            out.add(of(Reason.WITHDRAWAL_PENDING, "Yêu cầu rút " + Money.format(pending) + " chưa xong.", null));
        }
        long tickets = store.openTickets(id);
        if (tickets > 0) {
            out.add(of(Reason.OPEN_TICKET, "Còn " + tickets + " yêu cầu hỗ trợ chưa được trả lời xong.", null));
        }
        if (u.bookingBanned(clock.instant())) {
            out.add(of(Reason.BOOKING_BANNED, "Tài khoản đang bị khóa đặt lịch tới " + WHEN.format(u.getBookingBannedUntil()) + ".", null));
        }
        BookingService.BookingTerms terms = booking.terms(id);
        if (terms.isPrepayFull()) {
            out.add(of(Reason.VIOLATION_PENALTY, "Tài khoản phải trả đủ tiền khi đặt tới " + WHEN.format(terms.getPrepayFullUntil())
                    + ", do nhiều lần không đến. Hết thời gian này mới xóa được.", null));
        }
        return out;
    }

    private static String openOrderMessage(OrderRef o) {
        if ("HOLD".equals(o.getStatus())) return "Đơn " + o.getCode() + " đang chờ thanh toán.";
        if ("LAUNDRY".equals(o.getService())) return "Đơn giặt hộ " + o.getCode() + " chưa xong hoặc bạn chưa lấy đồ.";
        return "Đơn " + o.getCode() + ("CONFIRMED".equals(o.getStatus()) ? " sắp tới, chưa dùng." : " chưa xong.");
    }

    private static Blocker of(Reason code, String message, OrderRef o) {
        return new Blocker(code, message, o == null ? null : o.getId(), o == null ? null : o.getCode());
    }

    /**
     * Số giữ chỗ cho cột phone (NOT NULL, duy nhất, đúng dạng quốc tế). +999 chưa cấp cho nước nào nên không trùng số thật; số
     * này không hiện ở đâu ({@link User#getPhone()}).
     */
    private String unusedPhone() {
        String phone;
        do {
            phone = "+999" + ThreadLocalRandom.current().nextLong(10_000_000_000L, 100_000_000_000L);
        } while (users.existsByPhone(phone));
        return phone;
    }
}
