package com.laundry.payment;

import com.laundry.common.AfterCommit;
import com.laundry.common.Money;
import com.laundry.common.Tokens;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import com.laundry.order.Order;
import com.laundry.order.OrderRepository;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import com.laundry.wallet.WalletService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Thu tiền (§14).
 * <ul>
 *   <li>Phiếu thu có số tiền cố định và hạn; ví trừ trước (ghi nhận ngay), phần thiếu chuyển khoản qua QR của cổng
 *       đang dùng (payOS hoặc SePay, {@link PaymentGateways}).</li>
 *   <li>Tiền chuyển khoản về đúng hạn, đúng số mới ghi nhận; về muộn / sai số / phiếu đã đóng: không ghi nhận, không tự
 *       hoàn; khách được báo để yêu cầu cửa hàng chuyển trả (V34, V42).</li>
 *   <li>Mỗi khoản chỉ thu một lần: webhook lặp bị chặn ở payment_webhook_events và UNIQUE(method, reference).</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PaymentService {

    /** Tiền về trễ vài giây so với hạn QR (độ trễ ngân hàng) vẫn nhận. */
    public static final long LATE_TOLERANCE_SECONDS = 30;
    /** Phiếu cùng mục đích, cùng số tiền còn ít nhất bấy nhiêu thì dùng lại thay vì tạo mã mới. */
    private static final long REUSE_MIN_SECONDS = 60;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyMMdd").withZone(ZoneId.of("Asia/Ho_Chi_Minh"));

    private final PaymentIntentRepository intents;
    private final PaymentRepository payments;
    private final OrderRepository orders;
    private final WalletService wallets;
    private final PaymentGateways gateways;
    private final PaymentRedirects redirects;
    private final ApplicationEventPublisher events;
    private final JdbcTemplate jdbc;
    private final org.springframework.transaction.PlatformTransactionManager transactions;
    private final Clock clock;
    private final NotificationService notifications;

    /**
     * Tạo phiếu thu cho đơn (đã khóa). Ví đủ thì trả xong ngay ({@link PaymentEvents.IntentPaid} phát luôn).
     * Phiếu đang mở cùng mục đích bị thay thế; giống hệt và còn hạn thì dùng lại, vì khách có thể vừa chuyển khoản theo mã
     * đó (UAT G20). Link ở cổng được tạo sau khi commit, lúc không còn giữ khóa lịch (UAT G21).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentIntent create(Order order, PaymentIntent.Purpose purpose, long amount, boolean useWallet,
                                Instant expiresAt) {
        if (amount <= 0) throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Không có khoản nào cần trả");
        Instant now = clock.instant();
        if (!expiresAt.isAfter(now)) throw new BusinessException(ErrorCode.PAYMENT_EXPIRED);
        // Ví chỉ dùng khi đủ trả toàn bộ: không trừ một phần ví rồi bỏ dở phần chuyển khoản (không có hoàn tiền để trả lại).
        boolean byWallet = useWallet && order.getCustomerId() != null && wallets.exists(order.getCustomerId())
                && wallets.get(order.getCustomerId()).getBalance() >= amount;
        if (purpose != PaymentIntent.Purpose.DRYER_EXTENSION) {
            PaymentIntent same = byWallet ? null : reusable(order.getId(), purpose, amount, now, kioskId());
            if (same != null) {
                if (kioskId() != null) same.setKioskId(kioskId());
                return same;
            }
            for (PaymentIntent i : intents.pending(order.getId())) {
                boolean samePurpose = i.getPurpose() == purpose
                        || isOrderPayment(i.getPurpose()) && isOrderPayment(purpose)
                        || isLaundryPayment(i.getPurpose()) && isLaundryPayment(purpose);
                if (samePurpose) {
                    cancelInternal(i);
                }
            }
            intents.flush();
        }
        PaymentIntent intent = new PaymentIntent();
        intent.setOrderId(order.getId());
        intent.setPurpose(purpose);
        intent.setAmount(amount);
        intent.setExpiresAt(expiresAt);
        Actor a = Actor.current();
        if (a != null) {
            if (a instanceof Actor.User) {
                Actor.User u = (Actor.User) a;
                intent.setCreatedBy(u.getId());
            }
            if (a instanceof Actor.Kiosk) {
                Actor.Kiosk k = (Actor.Kiosk) a;
                intent.setKioskId(k.getId());
            }
        }
        long fromWallet = byWallet ? amount : 0;
        intent.setWalletAmount(fromWallet);
        intent.setGatewayAmount(amount - fromWallet);
        intents.saveAndFlush(intent);
        if (fromWallet > 0) {
            Payment p = newPayment(order.getId(), intent.getId(), Payment.Method.WALLET, fromWallet, now);
            p.setStatus(Payment.Status.CAPTURED);
            payments.saveAndFlush(p);
            wallets.debitPayment(order.getCustomerId(), fromWallet, p.getId(), "Đơn " + order.getCode());
            order.setPaidAmount(order.getPaidAmount() + fromWallet);
        }
        if (intent.getGatewayAmount() == 0) {
            markPaid(intent, now);
            return intent;
        }
        Long code = jdbc.queryForObject("select nextval('payos_order_code_seq')", Long.class);
        final PaymentIntent.Gateway gateway = gateways.active();
        intent.setPayosOrderCode(code);
        intent.setGateway(gateway);
        final String description = "SSLOS " + order.getCode();
        if (gateways.simulated(gateway)) {
            applyLink(intent, gateways.create(gateway, code, intent.getGatewayAmount(), description, expiresAt,
                    redirects.forIntent(intent)));
            return intent;
        }
        intents.flush();
        AfterCommit.run(new Runnable() {
            @Override
            public void run() {
                openLink(intent, description);
            }
        });
        return intent;
    }

    private static UUID kioskId() {
        Actor a = Actor.current();
        return a instanceof Actor.Kiosk ? ((Actor.Kiosk) a).getId() : null;
    }

    /**
     * Phiếu đang chờ giống hệt (đã có link) còn đủ thời gian để trả; null nếu không có. Trả phiếu mở ở kiosk thì ngăn tủ /
     * máy mở ngay cho người đang đứng đó, nên khách trả trong ứng dụng không được dùng lại phiếu của kiosk.
     */
    private PaymentIntent reusable(UUID orderId, PaymentIntent.Purpose purpose, long amount, Instant now, UUID kioskId) {
        for (PaymentIntent i : intents.pending(orderId)) {
            if (i.getPurpose() == purpose && i.getAmount() == amount && i.getWalletAmount() == 0 && i.getCheckoutUrl() != null
                    && (i.getKioskId() == null || kioskId != null)
                    && i.getExpiresAt().isAfter(now.plusSeconds(REUSE_MIN_SECONDS))) {
                return i;
            }
        }
        return null;
    }

    private static void applyLink(PaymentIntent intent, PaymentGateways.Created link) {
        intent.setGateway(link.getGateway());
        intent.setCheckoutUrl(link.getCheckoutUrl());
        intent.setQrCode(link.getQrCode());
        intent.setPayosPaymentLinkId(link.getPaymentLinkId());
    }

    /**
     * Gọi cổng tạo link cho phiếu vừa commit. Cổng lỗi thì đóng phiếu như hết hạn (nhả phần đang giữ chờ) và báo lỗi cho
     * khách. Phiếu bị hủy trong lúc chờ cổng thì hủy luôn link.
     */
    private void openLink(final PaymentIntent intent, String description) {
        final Long code = intent.getPayosOrderCode();
        final PaymentGateways.Created link;
        try {
            link = gateways.create(intent.getGateway(), code, intent.getGatewayAmount(), description, intent.getExpiresAt(),
                    redirects.forIntent(intent));
        } catch (RuntimeException e) {
            inNewTransaction(() -> expire(intent.getId()));
            throw e;
        }
        final int[] updated = new int[1];
        inNewTransaction(() -> updated[0] = jdbc.update("update payment_intents set gateway = ?, checkout_url = ?, qr_code = ?, "
                        + "payos_payment_link_id = ? where id = ? and status = 'PENDING' and payos_order_code = ?",
                link.getGateway().name(), link.getCheckoutUrl(), link.getQrCode(), link.getPaymentLinkId(), intent.getId(), code));
        if (updated[0] == 0) {
            gateways.cancel(link.getGateway(), code, "Phiếu đã đóng");
        }
        applyLink(intent, link);
    }

    /** Giao dịch vừa commit vẫn gắn với luồng này nên việc ghi tiếp phải mở giao dịch mới. */
    private void inNewTransaction(Runnable work) {
        org.springframework.transaction.support.TransactionTemplate t =
                new org.springframework.transaction.support.TransactionTemplate(transactions);
        t.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        t.executeWithoutResult(status -> work.run());
    }

    /** Tiền payOS về (webhook). */
    @Transactional
    public Payment onGatewayPaid(long orderCode, long amount, String reference, String payerBin,
                                           String payerAccount, String payerName, Long webhookEventId) {
        return onGatewayPaid(Payment.Method.PAYOS, orderCode, amount, reference, payerBin, payerAccount, payerName,
                webhookEventId);
    }

    /**
     * Tiền chuyển khoản về cho phiếu có mã {@code orderCode} (webhook / API đối soát / giả lập), qua cổng {@code method}.
     * {@code reference} là mã giao dịch của cổng: cùng mã chỉ ghi một lần. Trả về payment đã ghi (CAPTURED hoặc REJECTED).
     */
    @Transactional
    public Payment onGatewayPaid(Payment.Method method, long orderCode, long amount, String reference,
                                 String payerBin, String payerAccount, String payerName, Long webhookEventId) {
        if (amount <= 0 || reference == null || reference.isBlank()) {
            return null;
        }
        List<UUID> seen = jdbc.queryForList("select id from payments where method = ? and provider_reference = ?",
                UUID.class, method.name(), reference);
        if (!seen.isEmpty()) {
            return null;   // cùng giao dịch ngân hàng: đã xử lý
        }
        Instant now = clock.instant();
        // Khóa theo đúng thứ tự chung (lịch, đơn, phiếu) để không kẹt với lúc hủy đơn / hết giữ chỗ (UAT G18).
        Optional<UUID> foundId = intents.idByOrderCode(orderCode);
        Order order = null;
        Optional<PaymentIntent> found = Optional.empty();
        UUID intentOrderId = null;
        UUID intentId = null;
        if (foundId.isPresent()) {
            intentId = foundId.get();
            intentOrderId = intents.orderIdOf(intentId).get();
            jdbc.queryForObject(com.laundry.order.BookingSupport.LOCK_SCHEDULE, Object.class);
            order = orders.lock(intentOrderId).get();
            found = intents.lock(intentId);
        }
        Payment p = newPayment(intentOrderId, intentId, method, amount, now);
        p.setProviderReference(reference);
        p.setPayerBankBin(payerBin);
        p.setPayerAccountNumber(payerAccount);
        p.setPayerAccountName(payerName);
        p.setWebhookEventId(webhookEventId);
        if (!found.isPresent()) {
            return reject(p, Payment.RejectReason.UNKNOWN_ORDER, order);
        }
        PaymentIntent intent = found.get();
        if (intent.getStatus() == PaymentIntent.Status.PAID) {
            return reject(p, Payment.RejectReason.INTENT_CLOSED, order);
        }
        if (intent.getStatus() != PaymentIntent.Status.PENDING
                || now.isAfter(intent.getExpiresAt().plusSeconds(LATE_TOLERANCE_SECONDS))) {
            return reject(p, Payment.RejectReason.LATE, order);
        }
        if (amount != intent.getGatewayAmount()) {
            return reject(p, Payment.RejectReason.AMOUNT_MISMATCH, order);
        }
        if (intent.getPayosOrderCode() != null && intent.getPayosOrderCode() != orderCode) {
            // Khách trả theo mã cũ sau khi đổi cổng: vẫn là tiền của phiếu này; đóng link mới để không trả hai lần.
            final PaymentIntent.Gateway current = intent.getGateway();
            final Long currentCode = intent.getPayosOrderCode();
            AfterCommit.run(() -> gateways.cancel(current, currentCode, "Đã trả theo mã trước"));
        }
        p.setStatus(Payment.Status.CAPTURED);
        payments.saveAndFlush(p);
        order.setPaidAmount(order.getPaidAmount() + amount);
        markPaid(intent, now);
        return p;
    }

    /**
     * Khách đổi cổng thanh toán của phiếu đang chờ (payOS ↔ SePay): phiếu giữ nguyên số tiền, phần ví đã trừ và hạn;
     * phần chuyển khoản được tạo lại ở cổng mới với mã mới, link ở cổng cũ bị hủy. Mã cũ được lưu lại: khách lỡ chuyển khoản
     * theo mã đó thì tiền vẫn vào đúng phiếu (UAT G20).
     */
    @Transactional
    public PaymentIntent switchGateway(UUID intentId, PaymentIntent.Gateway gateway) {
        return relink(intentId, gateway, false, "Khách đổi cổng thanh toán");
    }

    /**
     * Khách bấm Huỷ trên trang SePay / payOS rồi chọn "Thanh toán lại" ở kiosk (UAT B8c): link cũ ở cổng đã bị huỷ nên tạo
     * link mới cùng cổng, cùng số tiền và hạn; link cũ bị huỷ ở cổng.
     */
    @Transactional
    public PaymentIntent renewLink(UUID intentId) {
        Optional<PaymentIntent> found = intents.findById(intentId);
        if (!found.isPresent()) throw BusinessException.notFound("phiếu thu");
        return relink(intentId, found.get().getGateway(), true, "Khách thanh toán lại sau khi huỷ trên cổng");
    }

    private PaymentIntent relink(UUID intentId, PaymentIntent.Gateway gateway, boolean force, final String reason) {
        if (gateway == null || !gateways.available().contains(gateway)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Cổng thanh toán này chưa được bật");
        }
        Optional<PaymentIntent> found = intents.findById(intentId);
        if (!found.isPresent()) {
            throw BusinessException.notFound("phiếu thu");
        }
        PaymentIntent i = found.get();
        if (i.getStatus() != PaymentIntent.Status.PENDING) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Phiếu thanh toán không còn chờ trả");
        }
        if (i.getGatewayAmount() == 0 || (!force && gateway == i.getGateway())) return i;
        if (!clock.instant().isBefore(i.getExpiresAt())) throw new BusinessException(ErrorCode.PAYMENT_EXPIRED);
        final PaymentIntent.Gateway oldGateway = i.getGateway();
        final Long oldCode = i.getPayosOrderCode();
        String orderCode = "";
        Optional<Order> order = orders.findById(i.getOrderId());
        if (order.isPresent() && order.get().getCode() != null) {
            orderCode = order.get().getCode();
        }
        Long code = jdbc.queryForObject("select nextval('payos_order_code_seq')", Long.class);
        PaymentGateways.Created link = gateways.create(gateway, code, i.getGatewayAmount(), "SSLOS " + orderCode, i.getExpiresAt(),
                redirects.forIntent(i));
        // Gọi cổng xong mới khóa phiếu: tiền về trong lúc chờ cổng không phải đợi (UAT G21). Phiếu đã đổi thì bỏ link mới.
        boolean unchanged = false;
        try {
            unchanged = intents.lockUnchanged(intentId, oldCode).isPresent();
        } finally {
            if (!unchanged) gateways.cancel(link.getGateway(), code, "Phiếu đã đổi");
        }
        if (!unchanged) throw new BusinessException(ErrorCode.ORDER_STATE, "Phiếu thanh toán vừa thay đổi, mời tải lại");
        if (oldCode != null) {
            jdbc.update("insert into payment_intent_old_codes (order_code, payment_intent_id, gateway) values (?, ?, ?)",
                    oldCode, i.getId(), oldGateway == null ? null : oldGateway.name());
        }
        i.setPayosOrderCode(code);
        applyLink(i, link);
        AfterCommit.run(new Runnable() {
            @Override
            public void run() {
                gateways.cancel(oldGateway, oldCode, reason);
            }
        });
        return i;
    }

    /** Phiếu quá hạn: EXPIRED, hủy link payOS (SePay không có link), báo module đơn. */
    @Transactional
    public void expire(UUID intentId) {
        Optional<UUID> orderId = intents.orderIdOf(intentId);
        if (!orderId.isPresent()) {
            return;
        }
        orders.lock(orderId.get());   // đơn trước, phiếu sau: cùng thứ tự với lúc hủy đơn
        Optional<PaymentIntent> locked = intents.lock(intentId);
        if (!locked.isPresent()) {
            return;
        }
        final PaymentIntent i = locked.get();
        if (i.getStatus() != PaymentIntent.Status.PENDING) {
            return;
        }
        i.setStatus(PaymentIntent.Status.EXPIRED);
        AfterCommit.run(new Runnable() {
            @Override
            public void run() {
                gateways.cancel(i, "Hết hạn");
            }
        });
        events.publishEvent(new PaymentEvents.IntentExpired(i.getId(), i.getOrderId(), i.getPurpose()));
    }

    /** Hủy các phiếu đang mở của đơn (đơn bị hủy / nhả chỗ). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void cancelPending(UUID orderId) {
        for (PaymentIntent i : intents.pending(orderId)) {
            cancelInternal(i);
        }
    }

    /** Hủy các phiếu đang mở của đơn cho một khoản (máy sấy dừng thì phiếu mua thêm phút hết hiệu lực); khoản khác giữ nguyên. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void cancelPending(UUID orderId, PaymentIntent.Purpose purpose) {
        for (PaymentIntent i : intents.pending(orderId)) {
            if (i.getPurpose() == purpose) cancelInternal(i);
        }
    }

    /** Khách đang có phiếu còn hạn để trả. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean hasOpenIntent(UUID orderId) {
        for (PaymentIntent i : intents.pending(orderId)) {
            if (i.getExpiresAt().isAfter(clock.instant())) return true;
        }
        return false;
    }

    /** Nợ của đơn vừa đổi: phiếu trả nốt theo số cũ không còn đúng. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void cancelOrderPayments(UUID orderId) {
        for (PaymentIntent i : intents.pending(orderId)) {
            if (isOrderPayment(i.getPurpose())) cancelInternal(i);
        }
    }

    /** Hủy riêng một phiếu đang mở (đã khóa đơn). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void cancelIntent(UUID intentId) {
        intents.lock(intentId).ifPresent(this::cancelInternal);
    }

    public List<UUID> expiredIntents() {
        // Tiền về trễ ít giây vẫn nhận nên chưa đóng phiếu ngay (UAT G17).
        return intents.expired(clock.instant().minusSeconds(LATE_TOLERANCE_SECONDS));
    }

    /** Phiếu thu của nhiều đơn, mỗi đơn cũ trước. */
    public List<PaymentIntent> intentsOf(java.util.Collection<UUID> orderIds) {
        return intents.findByOrderIdInOrderByCreatedAt(orderIds);
    }

    /** Khoản thu của nhiều đơn, mỗi đơn cũ trước. */
    public List<Payment> paymentsOf(java.util.Collection<UUID> orderIds) {
        return payments.findByOrderIdInOrderByReceivedAt(orderIds);
    }

    public PaymentIntent intent(UUID id) {
        Optional<PaymentIntent> found = intents.findById(id);
        if (!found.isPresent()) {
            throw BusinessException.notFound("phiếu thu");
        }
        return found.get();
    }

    /** Tổng đã trừ ví cho một phiếu (để hoàn khi phiếu bị bỏ dở). */
    public long walletCaptured(UUID orderId, UUID intentId) {
        long total = 0;
        for (Payment p : payments.capturedFor(orderId, intentId)) {
            if (p.getMethod() == Payment.Method.WALLET) {
                total += p.getAmount();
            }
        }
        return total;
    }

    private void markPaid(PaymentIntent intent, Instant now) {
        intent.setStatus(PaymentIntent.Status.PAID);
        intent.setPaidAt(now);
        events.publishEvent(new PaymentEvents.IntentPaid(intent.getId(), intent.getOrderId(), intent.getPurpose()));
    }

    /**
     * Tiền về nhưng không ghi nhận cho đơn (muộn / sai số tiền / không rõ phiếu): ghi lại để chủ cửa hàng đối soát. Không
     * hoàn tự động; khách gửi báo lỗi loại Hoàn tiền, chủ cửa hàng tự chuyển khoản trả rồi đánh dấu đã trả lại (V42).
     * Đơn có tài khoản khách thì khách được báo (trong app + email) kèm số biên nhận để yêu cầu trả lại (UAT CUW-23).
     */
    private Payment reject(Payment p, Payment.RejectReason why, Order order) {
        p.setStatus(Payment.Status.REJECTED);
        p.setRejectReason(why);
        payments.saveAndFlush(p);
        log.warn("Payment {} rejected ({}): {} đ ref {}", p.getReceiptNo(), why, p.getAmount(), p.getProviderReference());
        if (order != null && p.getOrderId() != null) {
            notifications.enqueue(Notification.Type.PAYMENT_NOT_RECORDED, order.getId(), order.getCustomerId(),
                    "Khoản " + Money.format(p.getAmount()) + " chưa được ghi nhận",
                    "Đơn " + order.getCode() + ": " + rejectText(why) + ". Vào Báo lỗi, chọn Yêu cầu hoàn tiền, kèm số biên nhận "
                            + p.getReceiptNo() + "; cửa hàng sẽ chuyển trả.",
                    null, "payment:" + p.getReceiptNo() + ":NOT_RECORDED");
        }
        // Chủ cửa hàng phải chuyển trả kể cả khi không rõ đơn (UNKNOWN_ORDER): báo cả chủ lẫn nhân viên (OWN-20).
        notifications.notifyRole(Set.of(Role.OWNER, Role.STAFF), Notification.Type.PAYMENT_REJECTED_STORE,
                "Tiền về chưa ghi nhận " + Money.format(p.getAmount()),
                (order != null ? "Đơn " + order.getCode() + ": " : "Không rõ đơn: ") + rejectText(why)
                        + ". Biên nhận " + p.getReceiptNo() + ", cần chuyển trả khách.",
                "/owner/payments/rejected", NotificationService.HIGH, "payment-rejected:" + p.getId());
        return p;
    }

    /** Lý do dễ hiểu cho khách; web khách dùng cùng câu chữ (features/orders/rejectReason.ts). */
    static String rejectText(Payment.RejectReason why) {
        switch (why) {
            case INTENT_CLOSED:
                return "Đơn đã được thanh toán trước đó, khoản này là trả trùng";
            case LATE:
                return "Tiền về sau khi phiếu thu hết hạn";
            case AMOUNT_MISMATCH:
                return "Số tiền không khớp phiếu thu";
            default:
                return "Không tìm thấy phiếu thu của khoản này";
        }
    }

    private void cancelInternal(final PaymentIntent i) {
        if (i.getStatus() != PaymentIntent.Status.PENDING) return;
        i.setStatus(PaymentIntent.Status.CANCELLED);
        AfterCommit.run(new Runnable() {
            @Override
            public void run() {
                gateways.cancel(i, "Thay bằng phiếu mới");
            }
        });
    }

    private Payment newPayment(UUID orderId, UUID intentId, Payment.Method method, long amount, Instant now) {
        Payment p = new Payment();
        p.setReceiptNo("BN" + DAY.format(now) + "-" + Tokens.orderCode() + Tokens.orderCode().substring(0, 2));
        p.setOrderId(orderId);
        p.setPaymentIntentId(intentId);
        p.setMethod(method);
        p.setAmount(amount);
        p.setReceivedAt(now);
        return p;
    }

    private static boolean isLaundryPayment(PaymentIntent.Purpose p) {
        return p == PaymentIntent.Purpose.LAUNDRY_MINIMUM || p == PaymentIntent.Purpose.LAUNDRY_BALANCE
                || p == PaymentIntent.Purpose.STORAGE_FEE;
    }

    private static boolean isOrderPayment(PaymentIntent.Purpose p) {
        return p == PaymentIntent.Purpose.DEPOSIT || p == PaymentIntent.Purpose.FULL || p == PaymentIntent.Purpose.BALANCE;
    }
}
