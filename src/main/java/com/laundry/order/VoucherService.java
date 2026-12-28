package com.laundry.order;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.laundry.common.Money;
import com.laundry.common.PageResponse;
import com.laundry.common.Phones;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import com.laundry.payment.PaymentService;
import com.laundry.security.Actor;
import com.laundry.store.StoreService;
import com.laundry.store.StoreSettings;
import com.laundry.user.User;
import com.laundry.user.UserRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * Mã giảm giá (quyết định 04/12/2026). Khách giặt / sấy xong ra kiosk quét lại QR đơn, xác nhận đã lấy hết đồ và lồng máy
 * đã sạch ({@link CheckoutService}) thì nhận một mã giảm (tham số cửa hàng, mặc định 5.000đ) cho lần sau.
 * <ul>
 *   <li>Mã không gắn người nhận: ai có mã đều dùng được một lần, hết hạn sau {@code voucher_valid_days} ngày.</li>
 *   <li>Nhập mã khi đơn tự giặt / sấy đang giữ chỗ và chưa trả đồng nào ({@link #apply}); đơn từ
 *       {@code voucher_min_order_vnd} trở lên; không dùng cho chính đơn đã sinh ra mã.</li>
 *   <li>Giảm ở cấp đơn: giá từng lượt giữ nguyên giá niêm yết (đổi máy, điều phối lại tính chênh như cũ),
 *       {@code totalAmount} trừ đi {@code discountAmount}.</li>
 *   <li>Đơn khách hủy / hết giữ chỗ / lỗi cửa hàng mà máy chưa chạy: trả mã lại ({@link #releaseOnClose}).</li>
 *   <li>Nhân viên ghi nhận đồ bỏ quên của đơn đã nhận mã: mã chưa dùng bị thu hồi ({@link #revokeForFoundItem}).</li>
 *   <li>Mã in sẵn trên hoá đơn kiosk ({@link #pendingForReceipt}): PENDING tới khi khách check-out thì có hiệu lực;
 *       đơn kết thúc mà không check-out thì mã bị thu hồi ({@link Jobs}).</li>
 *   <li>Cùng ô nhập nhận cả mã khuyến mãi chủ cửa hàng tạo ({@link PromotionService}); mỗi đơn chỉ một mã.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class VoucherService {

    /** Phần còn phải trả tối thiểu sau giảm (cổng thanh toán không nhận phiếu quá nhỏ). */
    static final long MIN_PAYABLE_VND = 2000;
    static final String CHECKOUT_PREFIX = "SACH";
    private static final char[] ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Set<Order.CancellationKind> RETURNS_VOUCHER = Set.of(
            Order.CancellationKind.CUSTOMER, Order.CancellationKind.UNPAID, Order.CancellationKind.STORE_FAULT);

    private final VoucherRepository vouchers;
    private final OrderRepository orders;
    private final OrderLegRepository legs;
    private final FoundItemRepository foundItems;
    private final UserRepository users;
    private final StoreService store;
    private final PaymentService payments;
    private final NotificationService notifications;
    private final OrderEventLog events;
    private final BookingSupport support;
    private final PromotionService promotions;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    /** Trạng thái hiển thị: ISSUED quá hạn thành EXPIRED; PENDING = in trên hoá đơn, chờ check-out. */
    public enum State { PENDING, ACTIVE, USED, REVOKED, EXPIRED }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class VoucherView {
        private final UUID id;
        private final String code;
        private final long amount;
        private final State state;
        private final Instant issuedAt;
        private final Instant expiresAt;
        private final Instant usedAt;
        private final String sourceOrderCode;
        private final String usedOrderCode;
        private final String revokeReason;
        /** USED nhưng đơn dùng mã còn chờ thanh toán (HOLD): mã đang được giữ, chưa thật sự dùng (UAT B7b). */
        private final boolean held;

        public VoucherView(UUID id, String code, long amount, State state, Instant issuedAt, Instant expiresAt, Instant usedAt, String sourceOrderCode, String usedOrderCode, String revokeReason, boolean held) {
            this.id = id;
            this.code = code;
            this.amount = amount;
            this.state = state;
            this.issuedAt = issuedAt;
            this.expiresAt = expiresAt;
            this.usedAt = usedAt;
            this.sourceOrderCode = sourceOrderCode;
            this.usedOrderCode = usedOrderCode;
            this.revokeReason = revokeReason;
            this.held = held;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class StaffVoucherView {
        private final UUID id;
        private final String code;
        private final long amount;
        private final State state;
        private final Instant issuedAt;
        private final Instant expiresAt;
        private final Instant usedAt;
        private final String sourceOrderCode;
        private final String usedOrderCode;
        private final String revokeReason;
        private final String customerName;
        private final String phoneLast4;
        private final boolean held;

        public StaffVoucherView(UUID id, String code, long amount, State state, Instant issuedAt, Instant expiresAt, Instant usedAt, String sourceOrderCode, String usedOrderCode, String revokeReason, String customerName, String phoneLast4, boolean held) {
            this.id = id;
            this.code = code;
            this.amount = amount;
            this.state = state;
            this.issuedAt = issuedAt;
            this.expiresAt = expiresAt;
            this.usedAt = usedAt;
            this.sourceOrderCode = sourceOrderCode;
            this.usedOrderCode = usedOrderCode;
            this.revokeReason = revokeReason;
            this.customerName = customerName;
            this.phoneLast4 = phoneLast4;
            this.held = held;
        }
    }

    /**
     * {@code issued}: mã đã có hiệu lực (khách check-out). {@code pending}: đang chờ check-out. {@code voided}: in trên
     * hoá đơn nhưng đơn kết thúc mà khách không check-out ở kiosk. {@code revoked}: thu hồi sau khi đã có hiệu lực.
     */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Summary {
        private final long issued;
        private final long pending;
        private final long active;
        private final long used;
        private final long revoked;
        private final long expired;
        private final long voided;
        private final long discountVnd;
        /** Mã đang giữ cho đơn chờ thanh toán; không tính vào {@code used} và {@code discountVnd} (UAT B7b). */
        private final long held;

        public Summary(long issued, long pending, long active, long used, long revoked, long expired, long voided, long discountVnd, long held) {
            this.issued = issued;
            this.pending = pending;
            this.active = active;
            this.used = used;
            this.revoked = revoked;
            this.expired = expired;
            this.voided = voided;
            this.discountVnd = discountVnd;
            this.held = held;
        }
    }

    /** Đơn đặt ngay ở kiosk sau khi nhập / bỏ mã, kèm phiếu thu mới (QR) theo số tiền mới. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class KioskPayment {
        private final Order order;
        private final com.laundry.payment.PaymentIntent intent;

        public KioskPayment(Order order, com.laundry.payment.PaymentIntent intent) {
            this.order = order;
            this.intent = intent;
        }
    }

    /**
     * Kết quả thưởng check-out: {@code voucher} null thì {@code reason} nói vì sao (null = chương trình đang tắt).
     * {@code printed}: mã này đã in trên hoá đơn của khách, vừa được kích hoạt.
     */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Reward {
        private final Voucher voucher;
        private final String reason;
        private final boolean printed;

        /** Jackson đọc JSON qua constructor này (như record trước đây). */
        @JsonCreator
        public Reward(Voucher voucher, String reason, boolean printed) {
            this.voucher = voucher;
            this.reason = reason;
            this.printed = printed;
        }

        public Reward(Voucher voucher, String reason) {
            this(voucher, reason, false);
        }
    }

    // ==================================================================================
    // Tặng mã
    // ==================================================================================

    /**
     * Khách vừa xác nhận ở kiosk đã lấy hết đồ, lồng sạch. Tặng mã khi chương trình bật, đơn tự giặt / sấy đã xong hết
     * (đơn giặt + sấy: lần xác nhận ở máy sấy), chưa nhận mã và không có đồ bỏ quên.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Reward rewardCheckout(Order o) {
        StoreSettings s = store.settings();
        if (o.getService() == Order.Service.LAUNDRY) return new Reward(null, null);
        Voucher existing = lockBySourceOrder(o.getId());
        boolean printed = existing != null && existing.getStatus() == Voucher.Status.PENDING;
        if (existing != null && existing.getStatus() == Voucher.Status.REVOKED) {
            return new Reward(null, "Đơn có đồ bỏ quên nhân viên đã cất giữ nên không nhận mã giảm giá.");
        }
        if (existing != null && !printed) return new Reward(existing, null);
        // Mã đã in trên hoá đơn vẫn được kích hoạt dù chủ cửa hàng vừa tắt chương trình (đã hứa với khách).
        if (!printed && !s.isCheckoutRewardEnabled()) return new Reward(null, null);
        if (o.getStatus() != Order.Status.COMPLETED) {
            return new Reward(null, printed
                    ? "Lấy đồ ở máy sấy xong, quét vé hoặc nhập mã đơn và 4 số cuối điện thoại ở kiosk để kích hoạt mã giảm giá in trên hoá đơn."
                    : "Lấy đồ ở máy sấy xong, quét vé hoặc nhập mã đơn và 4 số cuối điện thoại ở kiosk để nhận mã giảm giá.");
        }
        if (!foundItems.findByOrderIdOrderByFoundAt(o.getId()).isEmpty()) {
            if (printed) revoke(existing, o, "Đơn có đồ bỏ quên nhân viên đã cất giữ");
            return new Reward(null, "Đơn có đồ bỏ quên nhân viên đã cất giữ nên không nhận mã giảm giá.");
        }
        Instant now = clock.instant();
        Voucher v;
        if (printed && existing != null) {
            v = existing;
        } else {
            v = newVoucher(o, s, now);
        }
        v.setStatus(Voucher.Status.ISSUED);
        v.setActivatedAt(now);
        v.setExpiresAt(now.plus(Duration.ofDays(s.getVoucherValidDays())));
        vouchers.saveAndFlush(v);
        events.record(o.getId(), printed ? "VOUCHER_ACTIVATED" : "VOUCHER_ISSUED", o.getStatus(), o.getStatus(),
                Map.of("voucher", display(v.getCode()), "amount", v.getAmount()));
        notifications.order(o, Notification.Type.VOUCHER_ISSUED, (printed ? "Mã giảm " : "Bạn nhận mã giảm ")
                        + Money.format(v.getAmount()) + (printed ? " đã có hiệu lực" : ""),
                "Cảm ơn bạn đã lấy hết đồ và giữ lồng máy sạch. Mã " + display(v.getCode()) + " giảm "
                        + Money.format(v.getAmount()) + " cho lần giặt / sấy sau, dùng trước "
                        + day(v.getExpiresAt(), s) + ".", null);
        return new Reward(v, null, printed);
    }

    /**
     * Check-out lần cuối ở kiosk thì đơn này có được mã không, cùng điều kiện với {@link #rewardCheckout}: màn hỏi chỉ hứa khi còn
     * đúng (L4-03). Đơn đã kết thúc thì false.
     */
    @Transactional(readOnly = true)
    public boolean rewardable(Order o) {
        return rewardable(List.of(o)).contains(o.getId());
    }

    /** Như {@link #rewardable(Order)} cho nhiều đơn: mã các đơn được thưởng. */
    @Transactional(readOnly = true)
    public Set<UUID> rewardable(Collection<Order> list) {
        Set<UUID> result = new HashSet<>();
        for (Order o : list) {
            if (o.getService() != Order.Service.LAUNDRY && o.isOpen()) result.add(o.getId());
        }
        if (result.isEmpty()) return result;
        Map<UUID, Voucher> bySource = new HashMap<>();
        for (Voucher v : vouchers.findBySourceOrderIdIn(result)) bySource.put(v.getSourceOrderId(), v);
        boolean enabled = store.settings().isCheckoutRewardEnabled();
        result.removeIf(id -> {
            Voucher existing = bySource.get(id);
            return existing == null ? !enabled : existing.getStatus() == Voucher.Status.REVOKED;
        });
        if (result.isEmpty()) return result;
        for (FoundItem f : foundItems.findByOrderIdInOrderByFoundAt(new ArrayList<>(result))) result.remove(f.getOrderId());
        return result;
    }

    /**
     * Mã in trên hoá đơn kiosk: đơn tự giặt / sấy đã trả xong và còn mở (đặt ngay vừa trả, hoặc đơn app vừa check-in).
     * Tạo một mã PENDING (mỗi đơn một mã) khi chương trình đang bật; đã có mã thì trả mã đó. Null nếu không in mã.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Voucher pendingForReceipt(Order o) {
        if (o.getService() == Order.Service.LAUNDRY) return null;
        Optional<Voucher> bySource = vouchers.findBySourceOrderId(o.getId());
        if (bySource.isPresent()) {
            Voucher existing = bySource.get();
            return existing.getStatus() == Voucher.Status.REVOKED ? null : existing;
        }
        StoreSettings s = store.settings();
        if (!s.isCheckoutRewardEnabled() || !o.isOpen() || o.getStatus() == Order.Status.HOLD
                || !foundItems.findByOrderIdOrderByFoundAt(o.getId()).isEmpty()) return null;
        Voucher v = newVoucher(o, s, clock.instant());
        v.setStatus(Voucher.Status.PENDING);
        vouchers.saveAndFlush(v);
        events.record(o.getId(), "VOUCHER_PRINTED", o.getStatus(), o.getStatus(),
                Map.of("voucher", display(v.getCode()), "amount", v.getAmount()));
        return v;
    }

    private Voucher newVoucher(Order o, StoreSettings s, Instant now) {
        Voucher v = new Voucher();
        v.setCode(newCode());
        v.setAmount(s.getCheckoutRewardVnd());
        v.setSource(Voucher.Source.CHECKOUT);
        v.setSourceOrderId(o.getId());
        v.setCustomerId(o.getCustomerId());
        v.setPhone(o.getGuestPhone());
        v.setIssuedAt(now);
        return v;
    }

    private void revoke(Voucher v, Order o, String reason) {
        v.setStatus(Voucher.Status.REVOKED);
        v.setRevokedAt(clock.instant());
        v.setRevokeReason(reason);
        vouchers.saveAndFlush(v);
        events.record(o.getId(), "VOUCHER_REVOKED", o.getStatus(), o.getStatus(),
                Map.of("voucher", display(v.getCode()), "reason", reason));
    }

    /** Nhân viên ghi nhận đồ bỏ quên của đơn: mã thưởng chưa dùng của đơn bị thu hồi (khách xác nhận lồng sạch sai). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void revokeForFoundItem(Order o, String machineCode) {
        Voucher v = lockBySourceOrder(o.getId());
        if (v == null) {
            return;
        }
        if (v.getStatus() != Voucher.Status.ISSUED && v.getStatus() != Voucher.Status.PENDING) {
            return;
        }
        String reason = FOUND_REASON + machineCode
                + (v.getStatus() == Voucher.Status.ISSUED ? AFTER_CHECKOUT : "");
        revoke(v, o, reason);
    }

    private static final String FOUND_REASON = "Nhân viên lấy được đồ bỏ quên ở máy ";
    private static final String AFTER_CHECKOUT = " sau khi khách xác nhận lồng sạch";

    /**
     * Nhân viên đính chính: món đồ không phải của đơn {@code o}. Mã đã có hiệu lực mà bị thu hồi chỉ vì món đó thì trả lại
     * (đơn không còn món nào khác). Mã chưa có hiệu lực (khách chưa check-out) thì không, vì đơn đã kết thúc.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void restoreAfterOwnerChange(Order o) {
        Voucher v = lockBySourceOrder(o.getId());
        if (v == null || v.getStatus() != Voucher.Status.REVOKED || v.getRevokeReason() == null) return;
        if (!v.getRevokeReason().startsWith(FOUND_REASON) || !v.getRevokeReason().endsWith(AFTER_CHECKOUT)) return;
        if (v.getExpiresAt() == null || !v.getExpiresAt().isAfter(clock.instant())) return;
        if (!foundItems.findByOrderIdOrderByFoundAt(o.getId()).isEmpty()) return;
        v.setStatus(Voucher.Status.ISSUED);
        v.setRevokedAt(null);
        v.setRevokeReason(null);
        vouchers.saveAndFlush(v);
        events.record(o.getId(), "VOUCHER_RESTORED", o.getStatus(), o.getStatus(),
                Map.of("voucher", display(v.getCode()), "amount", v.getAmount()));
    }

    /** Mã sinh ra từ đơn {@code orderId}, đã khóa; null nếu đơn chưa có mã. */
    private Voucher lockBySourceOrder(UUID orderId) {
        Optional<Voucher> bySource = vouchers.findBySourceOrderId(orderId);
        if (!bySource.isPresent()) {
            return null;
        }
        Optional<Voucher> locked = vouchers.lock(bySource.get().getId());
        if (!locked.isPresent()) {
            return null;
        }
        return locked.get();
    }

    /** Lý do thu hồi mã in trên hoá đơn khi đơn kết thúc mà khách không check-out ở kiosk. */
    static final String NOT_CHECKED_OUT = "Đơn kết thúc mà khách không check-out ở kiosk";

    /**
     * Mã PENDING của đơn đã kết thúc (hết giờ lấy đồ, khách bấm "Đã lấy hết đồ" trên app, hủy, không đến...) mà không
     * check-out ở kiosk: thu hồi. Check-out kích hoạt mã trong cùng giao dịch hoàn tất đơn nên không bị lẫn.
     */
    @Transactional
    public int voidUnclaimed() {
        Instant now = clock.instant();
        String sql = "update vouchers v set status = 'REVOKED', revoked_at = ?, revoke_reason = ?, updated_at = ?,\n"
                + "       version = version + 1\n"
                + "where v.status = 'PENDING'\n"
                + "  and exists (select 1 from orders o where o.id = v.source_order_id\n"
                + "              and o.status not in ('HOLD', 'CONFIRMED', 'IN_PROGRESS'))\n";
        return jdbc.update(sql, java.sql.Timestamp.from(now), NOT_CHECKED_OUT, java.sql.Timestamp.from(now));
    }

    // ==================================================================================
    // Dùng mã
    // ==================================================================================

    /** Khách nhập mã cho đơn của mình (app / web) đang giữ chỗ: phiếu thu đang mở bị hủy, khách bấm trả lại. */
    @Transactional
    public Order applyForCustomer(UUID customerId, UUID orderId, String rawCode) {
        Order o = owned(customerId, orderId);
        apply(o, rawCode);
        return o;
    }

    @Transactional
    public Order removeForCustomer(UUID customerId, UUID orderId) {
        Order o = owned(customerId, orderId);
        remove(o);
        return o;
    }

    /** Kiosk: nhập mã cho đơn đặt ngay đang chờ trả, tạo lại QR thanh toán theo số tiền sau giảm. */
    @Transactional
    public KioskPayment applyAtKiosk(UUID orderId, String rawCode) {
        Order o = kioskOrder(orderId);
        apply(o, rawCode);
        return new KioskPayment(o, repay(o));
    }

    @Transactional
    public KioskPayment removeAtKiosk(UUID orderId) {
        Order o = kioskOrder(orderId);
        remove(o);
        return new KioskPayment(o, repay(o));
    }

    /**
     * Áp mã cho đơn đã khóa: đơn tự giặt / sấy đang giữ chỗ, chưa trả đồng nào, chưa có mã khác. Phiếu thu đang mở bị hủy
     * (số tiền đã đổi); người gọi tạo phiếu mới nếu cần.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void apply(Order o, String rawCode) {
        String code = normalize(rawCode);
        if (code.isEmpty()) throw invalid("Nhập mã giảm giá");
        requireEditable(o);
        if (o.getVoucherId() != null || o.getPromotionId() != null) {
            if (code.equals(normalize(codeOf(o)))) return;
            throw invalid("Đơn đã dùng một mã giảm giá; bỏ mã đó trước khi nhập mã khác");
        }
        Optional<Voucher> byCode = vouchers.lockByCode(code);
        if (!byCode.isPresent()) {
            applyPromotion(o, code);
            return;
        }
        Voucher v = byCode.get();
        StoreSettings s = store.settings();
        Instant now = clock.instant();
        switch (v.getStatus()) {
            case PENDING:
                throw invalid("Mã " + display(code) + " chưa có hiệu lực: lấy hết đồ rồi quét QR đơn ở kiosk"
                        + " và xác nhận check-out để kích hoạt");
            case USED:
                throw invalid("Mã " + display(code) + " đã được dùng");
            case REVOKED:
                throw invalid("Mã " + display(code) + " đã bị thu hồi");
            case ISSUED:
                if (v.expired(now)) {
                    throw invalid("Mã " + display(code) + " đã hết hạn từ " + day(v.getExpiresAt(), s));
                }
                break;
            default:
                break;
        }
        if (o.getId().equals(v.getSourceOrderId())) {
            throw invalid("Mã này dùng cho lần giặt / sấy sau, không dùng cho chính đơn đã nhận mã");
        }
        if (o.getTotalAmount() < s.getVoucherMinOrderVnd()) {
            throw invalid("Mã áp dụng cho đơn từ " + Money.format(s.getVoucherMinOrderVnd()));
        }
        long discount = Math.min(v.getAmount(), o.getTotalAmount() - MIN_PAYABLE_VND);
        if (discount <= 0) throw invalid("Đơn quá nhỏ để dùng mã giảm giá");
        payments.cancelPending(o.getId());
        o.setDiscountAmount(discount);
        o.setVoucherId(v.getId());
        setTotal(o, o.getTotalAmount() - discount);
        orders.saveAndFlush(o);
        v.setStatus(Voucher.Status.USED);
        v.setUsedOrderId(o.getId());
        v.setUsedAt(now);
        vouchers.saveAndFlush(v);
        events.record(o.getId(), "VOUCHER_APPLIED", o.getStatus(), o.getStatus(),
                Map.of("voucher", display(code), "discount", discount));
    }

    /** Mã không phải mã thưởng check-out: thử mã khuyến mãi của chủ cửa hàng. */
    private void applyPromotion(Order o, String code) {
        Promotion p = promotions.lockByCode(code);
        if (p == null) throw invalid("Mã giảm giá không đúng");
        long discount = Math.min(promotions.discountFor(o, p), o.getTotalAmount() - MIN_PAYABLE_VND);
        if (discount <= 0) throw invalid("Đơn quá nhỏ để dùng mã giảm giá");
        payments.cancelPending(o.getId());
        promotions.redeem(o, p, discount);
        o.setDiscountAmount(discount);
        o.setPromotionId(p.getId());
        setTotal(o, o.getTotalAmount() - discount);
        orders.saveAndFlush(o);
        events.record(o.getId(), "PROMOTION_APPLIED", o.getStatus(), o.getStatus(),
                Map.of("promotion", code, "discount", discount));
    }

    /** Bỏ mã khỏi đơn đang giữ chỗ, chưa trả: trả mã về cho người khác / lần khác dùng. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void remove(Order o) {
        if (o.getPromotionId() != null) {
            requireEditable(o);
            payments.cancelPending(o.getId());
            long discount = o.getDiscountAmount();
            String code = promotions.codeOf(o.getPromotionId());
            promotions.release(o);
            o.setPromotionId(null);
            o.setDiscountAmount(0);
            setTotal(o, o.getTotalAmount() + discount);
            orders.saveAndFlush(o);
            events.record(o.getId(), "PROMOTION_REMOVED", o.getStatus(), o.getStatus(),
                    Map.of("promotion", code == null ? "?" : code, "discount", discount));
            return;
        }
        if (o.getVoucherId() == null) return;
        requireEditable(o);
        payments.cancelPending(o.getId());
        long discount = o.getDiscountAmount();
        Optional<Voucher> locked = vouchers.lock(o.getVoucherId());
        Voucher v = locked.isPresent() ? locked.get() : null;
        if (v != null) giveBack(v, o);
        o.setVoucherId(null);
        o.setDiscountAmount(0);
        setTotal(o, o.getTotalAmount() + discount);
        orders.saveAndFlush(o);
        events.record(o.getId(), "VOUCHER_REMOVED", o.getStatus(), o.getStatus(),
                Map.of("voucher", v == null ? "?" : display(v.getCode()), "discount", discount));
    }

    /**
     * Đơn vừa đóng (hủy, hết giữ chỗ, không đến): máy chưa chạy lượt nào và đơn do khách hủy, chưa trả hoặc lỗi
     * cửa hàng thì trả mã lại cho khách. Không đến thì mã mất.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void releaseOnClose(Order o) {
        if ((o.getVoucherId() == null && o.getPromotionId() == null) || o.getCancellationKind() == null
                || !RETURNS_VOUCHER.contains(o.getCancellationKind())) return;
        for (OrderLeg l : legs.findByOrderIdOrderByLegNo(o.getId())) {
            if (l.getStartedAt() != null) {
                // Máy đã chạy: mã mất
                return;
            }
        }
        if (o.getPromotionId() != null) {
            // Mã khuyến mãi: trả lại lượt dùng
            if (promotions.release(o)) {
                events.record(o.getId(), "PROMOTION_RETURNED", o.getStatus(), o.getStatus(),
                        Map.of("promotion", String.valueOf(promotions.codeOf(o.getPromotionId()))));
            }
            return;
        }
        Optional<Voucher> locked = vouchers.lock(o.getVoucherId());
        if (!locked.isPresent()) {
            return;
        }
        Voucher v = locked.get();
        if (!giveBack(v, o)) {
            return;
        }
        events.record(o.getId(), "VOUCHER_RETURNED", o.getStatus(), o.getStatus(),
                Map.of("voucher", display(v.getCode())));
    }

    // ==================================================================================
    // Xem
    // ==================================================================================

    /** Mã khách nhận được từ các đơn của mình, mới nhất trước. */
    @Transactional(readOnly = true)
    public List<VoucherView> mine(UUID customerId) {
        List<Voucher> list = vouchers.findByCustomerIdOrderByIssuedAtDesc(customerId);
        OrderRefs codes = orderCodes(list);
        Instant now = clock.instant();
        List<VoucherView> out = new ArrayList<>();
        for (Voucher v : list) {
            out.add(view(v, codes, now));
        }
        return out;
    }

    @Transactional(readOnly = true)
    public PageResponse<StaffVoucherView> list(State state, String rawQuery, int page, int size) {
        Instant now = clock.instant();
        String q = rawQuery == null || rawQuery.isBlank() ? null : normalize(rawQuery);
        Voucher.Status status = null;
        if (state != null) {
            switch (state) {
                case PENDING:
                    status = Voucher.Status.PENDING;
                    break;
                case ACTIVE:
                case EXPIRED:
                    status = Voucher.Status.ISSUED;
                    break;
                case USED:
                    status = Voucher.Status.USED;
                    break;
                case REVOKED:
                    status = Voucher.Status.REVOKED;
                    break;
                default:
                    throw new IllegalStateException("Unexpected value: " + state);
            }
        }
        Page<Voucher> result = vouchers.search(status, state == State.ACTIVE, state == State.EXPIRED, now, q,
                PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100)));
        final OrderRefs codes = orderCodes(result.getContent());
        // Khách của các mã trong trang (không trùng, giữ thứ tự)
        Set<UUID> customerIds = new LinkedHashSet<>();
        for (Voucher v : result.getContent()) {
            if (v.getCustomerId() != null) {
                customerIds.add(v.getCustomerId());
            }
        }
        final Map<UUID, User> people = new HashMap<>();
        for (User u : users.findAllById(new ArrayList<>(customerIds))) {
            people.put(u.getId(), u);
        }
        return PageResponse.of(result, new Function<Voucher, StaffVoucherView>() {
            @Override
            public StaffVoucherView apply(Voucher v) {
                VoucherView b = view(v, codes, now);
                User u = v.getCustomerId() == null ? null : people.get(v.getCustomerId());
                String phone = u != null ? u.getPhone() : v.getPhone();
                return new StaffVoucherView(b.getId(), b.getCode(), b.getAmount(), b.getState(), b.getIssuedAt(),
                        b.getExpiresAt(), b.getUsedAt(), b.getSourceOrderCode(), b.getUsedOrderCode(),
                        b.getRevokeReason(), u != null ? u.getFullName() : "Khách vãng lai",
                        phone == null ? null : Phones.lastFour(phone), b.isHeld());
            }
        });
    }

    @Transactional(readOnly = true)
    public Summary summary() {
        String sql = "select count(*) filter (where activated_at is not null),\n"
                + "       count(*) filter (where status = 'PENDING'),\n"
                + "       count(*) filter (where status = 'ISSUED' and expires_at > now()),\n"
                + "       count(*) filter (where status = 'USED' and not " + HELD_SQL + "),\n"
                + "       count(*) filter (where status = 'REVOKED' and activated_at is not null),\n"
                + "       count(*) filter (where status = 'ISSUED' and expires_at <= now()),\n"
                + "       count(*) filter (where status = 'REVOKED' and activated_at is null),\n"
                + "       coalesce((select sum(o.discount_amount) from orders o join vouchers v on v.id = o.voucher_id\n"
                + "                 where v.used_order_id = o.id and o.status <> 'HOLD'), 0),\n"
                + "       count(*) filter (where status = 'USED' and " + HELD_SQL + ")\n"
                + "from vouchers\n";
        return jdbc.queryForObject(sql, new RowMapper<Summary>() {
            @Override
            public Summary mapRow(ResultSet rs, int rowNum) throws SQLException {
                return new Summary(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5),
                        rs.getLong(6), rs.getLong(7), rs.getLong(8), rs.getLong(9));
            }
        });
    }

    @Transactional(readOnly = true)
    public VoucherView viewOf(Voucher v) {
        return view(v, orderCodes(List.of(v)), clock.instant());
    }

    /** Mã hiển thị của đơn: mã thưởng check-out hoặc mã khuyến mãi (null nếu đơn không dùng mã). */
    @Transactional(readOnly = true)
    public String codeOf(Order o) {
        if (o.getPromotionId() != null) return promotions.codeOf(o.getPromotionId());
        UUID voucherId = o.getVoucherId();
        if (voucherId == null) {
            return null;
        }
        Optional<Voucher> found = vouchers.findById(voucherId);
        if (!found.isPresent()) {
            return null;
        }
        return display(found.get().getCode());
    }

    /** Như {@link #codeOf(Order)} cho nhiều đơn, theo mã đơn; đơn không dùng mã thì không có trong kết quả. */
    @Transactional(readOnly = true)
    public Map<UUID, String> codesOf(Collection<Order> list) {
        // Đọc gộp trước: trong cùng giao dịch, codeOf sau đó không đọc lại từng mã.
        vouchers.findAllById(list.stream().map(Order::getVoucherId).filter(Objects::nonNull).distinct().toList());
        promotions.load(list.stream().map(Order::getPromotionId).filter(Objects::nonNull).distinct().toList());
        Map<UUID, String> result = new HashMap<>();
        for (Order o : list) {
            String code = codeOf(o);
            if (code != null) result.put(o.getId(), code);
        }
        return result;
    }

    /** "SACH7K3Q9X" → "SACH-7K3Q9X". */
    public static String display(String code) {
        return code != null && code.startsWith(CHECKOUT_PREFIX) && code.length() > CHECKOUT_PREFIX.length()
                ? CHECKOUT_PREFIX + "-" + code.substring(CHECKOUT_PREFIX.length()) : code;
    }

    /** Bỏ khoảng trắng, gạch; chữ hoa. */
    static String normalize(String raw) {
        return raw == null ? "" : raw.replaceAll("[^A-Za-z0-9]", "").toUpperCase(java.util.Locale.ROOT);
    }

    // ==================================================================================

    /** Mã USED mà đơn dùng mã còn chờ thanh toán (HOLD). */
    private static final String HELD_SQL = "exists (select 1 from orders h where h.id = vouchers.used_order_id and h.status = 'HOLD')";

    private VoucherView view(Voucher v, OrderRefs codes, Instant now) {
        State state;
        switch (v.getStatus()) {
            case PENDING:
                state = State.PENDING;
                break;
            case ISSUED:
                state = v.expired(now) ? State.EXPIRED : State.ACTIVE;
                break;
            case USED:
                state = State.USED;
                break;
            case REVOKED:
                state = State.REVOKED;
                break;
            default:
                throw new IllegalStateException("Unexpected value: " + v.getStatus());
        }
        return new VoucherView(v.getId(), display(v.getCode()), v.getAmount(), state, v.getIssuedAt(), v.getExpiresAt(),
                v.getUsedAt(), codes.get(v.getSourceOrderId()), codes.get(v.getUsedOrderId()), v.getRevokeReason(),
                state == State.USED && v.getUsedOrderId() != null && codes.held.contains(v.getUsedOrderId()));
    }

    /** Mã đơn theo id, và các đơn còn chờ thanh toán (HOLD) để biết mã đang được giữ (UAT B7b). */
    private static final class OrderRefs {
        private final Map<UUID, String> codes;
        private final Set<UUID> held;

        private OrderRefs(Map<UUID, String> codes, Set<UUID> held) {
            this.codes = codes;
            this.held = held;
        }

        String get(UUID orderId) {
            return orderId == null ? null : codes.get(orderId);
        }
    }

    private OrderRefs orderCodes(Collection<Voucher> list) {
        // Đơn sinh ra mã và đơn dùng mã (không trùng, giữ thứ tự)
        Set<UUID> ids = new LinkedHashSet<>();
        for (Voucher v : list) {
            if (v.getSourceOrderId() != null) {
                ids.add(v.getSourceOrderId());
            }
            if (v.getUsedOrderId() != null) {
                ids.add(v.getUsedOrderId());
            }
        }
        if (ids.isEmpty()) {
            return new OrderRefs(Map.of(), Set.of());
        }
        Map<UUID, String> codes = new HashMap<>();
        Set<UUID> held = new HashSet<>();
        for (Order o : orders.findAllById(new ArrayList<>(ids))) {
            codes.put(o.getId(), o.getCode());
            if (o.getStatus() == Order.Status.HOLD) held.add(o.getId());
        }
        return new OrderRefs(codes, held);
    }

    /** Mã đang được đơn {@code o} dùng: về lại ISSUED. */
    private boolean giveBack(Voucher v, Order o) {
        if (v.getStatus() != Voucher.Status.USED || !o.getId().equals(v.getUsedOrderId())) return false;
        v.setUsedOrderId(null);
        v.setUsedAt(null);
        // Trong lúc mã gắn ở đơn này, nhân viên đã cất đồ bỏ quên của đơn sinh ra mã: thu hồi, không trả lại.
        if (v.getSourceOrderId() != null && !foundItems.findByOrderIdOrderByFoundAt(v.getSourceOrderId()).isEmpty()) {
            revoke(v, o, "Đơn nhận mã có đồ bỏ quên nhân viên đã cất giữ");
            return false;
        }
        v.setStatus(Voucher.Status.ISSUED);
        vouchers.saveAndFlush(v);
        return true;
    }

    /** Tổng mới; tiền giữ chỗ tính lại theo tỷ lệ của đơn (đặt ngay ở kiosk: trả 100%). */
    private void setTotal(Order o, long total) {
        o.setTotalAmount(total);
        if (o.getChannel() == Order.Channel.KIOSK) {
            o.setDepositAmount(total);
        } else {
            OrderPolicy p = support.policy(o);
            o.setDepositAmount(BookingSupport.deposit(total, p));
        }
    }

    private void requireEditable(Order o) {
        if (o.getService() == Order.Service.LAUNDRY) throw invalid("Mã giảm giá chỉ dùng cho giặt / sấy tự phục vụ");
        if (o.getStatus() != Order.Status.HOLD || o.getPaidAmount() > 0) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Chỉ nhập hoặc bỏ mã giảm giá trước khi thanh toán");
        }
        if (!o.getHoldExpiresAt().isAfter(clock.instant())) throw new BusinessException(ErrorCode.PAYMENT_EXPIRED,
                "Hết thời gian giữ chỗ");
    }

    private Order kioskOrder(UUID orderId) {
        Optional<Order> found = orders.lock(orderId);
        if (!found.isPresent()) {
            throw BusinessException.notFound("đơn");
        }
        Order o = found.get();
        if (o.getChannel() != Order.Channel.KIOSK) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn đặt trước nhập mã giảm giá trên app");
        }
        return o;
    }

    /** Đơn đặt ngay trả 100%: phiếu mới cho cả đơn, hạn như giữ chỗ. */
    private com.laundry.payment.PaymentIntent repay(Order o) {
        return payments.create(o, com.laundry.payment.PaymentIntent.Purpose.FULL, o.getTotalAmount(), false,
                o.getHoldExpiresAt());
    }

    private Order owned(UUID customerId, UUID orderId) {
        Optional<Order> found = orders.lock(orderId);
        if (!found.isPresent()) {
            throw BusinessException.notFound("đơn");
        }
        Order o = found.get();
        if (!customerId.equals(o.getCustomerId())) throw BusinessException.notFound("đơn");
        return o;
    }

    private String newCode() {
        for (int attempt = 0; attempt < 10; attempt++) {
            char[] out = new char[6];
            for (int i = 0; i < out.length; i++) out[i] = ALPHABET[RANDOM.nextInt(ALPHABET.length)];
            String code = CHECKOUT_PREFIX + new String(out);
            if (!vouchers.existsByCode(code)) return code;
        }
        throw new IllegalStateException("Không sinh được mã giảm giá");
    }

    private static String day(Instant at, StoreSettings s) {
        return DateTimeFormatter.ofPattern("dd/MM/yyyy").withZone(s.zone()).format(at);
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(ErrorCode.VALIDATION_FAILED, message);
    }

    // ==================================================================================
    // API
    // ==================================================================================

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class CodeBody {
        @NotBlank
        @Size(max = 32)
        private final String code;

        public CodeBody(String code) {
            this.code = code;
        }
    }

    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Khách · Mã giảm giá")
    public static class CustomerController {
        private final VoucherService service;
        private final OrderViews views;

        @GetMapping("/api/vouchers/mine")
        @Operation(summary = "Mã giảm giá khách nhận được (xác nhận lấy hết đồ ở kiosk), mới nhất trước")
        public List<VoucherView> mine() {
            return service.mine(Actor.userId());
        }

        @PostMapping("/api/orders/{id}/voucher")
        @Operation(summary = "Nhập mã giảm giá cho đơn đang giữ chỗ, chưa trả: phiếu thu đang mở bị hủy, trả lại theo số mới")
        public OrderViews.OrderView apply(@PathVariable UUID id, @Valid @RequestBody CodeBody body) {
            return views.view(service.applyForCustomer(Actor.userId(), id, body.getCode()), true);
        }

        @DeleteMapping("/api/orders/{id}/voucher")
        @Operation(summary = "Bỏ mã giảm giá khỏi đơn đang giữ chỗ, chưa trả")
        public OrderViews.OrderView remove(@PathVariable UUID id) {
            return views.view(service.removeForCustomer(Actor.userId(), id), true);
        }
    }

    @org.springframework.stereotype.Component
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(prefix = "app.jobs", name = "enabled",
            havingValue = "true", matchIfMissing = true)
    @RequiredArgsConstructor
    @lombok.extern.slf4j.Slf4j
    public static class Jobs {
        private final VoucherService service;

        @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 120_000, initialDelay = 45_000)
        public void voidUnclaimed() {
            try {
                int n = service.voidUnclaimed();
                if (n > 0) log.info("[JOB voucher] thu hồi {} mã in trên hoá đơn không được check-out", n);
            } catch (RuntimeException e) {
                log.warn("[JOB voucher] failed: {}", e.getMessage());
            }
        }
    }

    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Nhân viên · Mã giảm giá")
    public static class StaffController {
        private final VoucherService service;

        @GetMapping("/api/staff/vouchers")
        @Operation(summary = "Mã giảm giá đã phát, mới nhất trước; lọc theo trạng thái, tìm theo mã hoặc mã đơn")
        public PageResponse<StaffVoucherView> list(@RequestParam(required = false) State state,
                                                   @RequestParam(required = false) String q,
                                                   @RequestParam(defaultValue = "0") int page,
                                                   @RequestParam(defaultValue = "50") int size) {
            return service.list(state, q, page, size);
        }

        @GetMapping("/api/staff/vouchers/summary")
        @Operation(summary = "Số mã đã phát / còn dùng được / đã dùng / thu hồi / hết hạn và tổng tiền đã giảm")
        public Summary summary() {
            return service.summary();
        }
    }
}
