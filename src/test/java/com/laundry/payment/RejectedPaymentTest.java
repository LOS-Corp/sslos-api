package com.laundry.payment;

import com.laundry.audit.AuditService;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import com.laundry.order.Order;
import com.laundry.order.OrderRepository;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import com.laundry.wallet.WalletService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** UAT CUW-23 / OWN-20: tiền về không ghi nhận thì khách được báo; chủ cửa hàng đánh dấu đã trả lại đúng một lần. */
class RejectedPaymentTest {

    private static final Instant NOW = Instant.parse("2026-12-16T03:00:00Z");

    private final PaymentIntentRepository intents = mock(PaymentIntentRepository.class);
    private final PaymentRepository payments = mock(PaymentRepository.class);
    private final OrderRepository orders = mock(OrderRepository.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final NotificationService notifications = mock(NotificationService.class);
    private final AuditService audit = mock(AuditService.class);
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    private PaymentService paymentService() {
        when(jdbc.queryForList(anyString(), eq(UUID.class), anyString(), anyString())).thenReturn(List.of());
        return new PaymentService(intents, payments, orders, mock(WalletService.class), mock(PaymentGateways.class),
                mock(PaymentRedirects.class), mock(ApplicationEventPublisher.class), jdbc,
                mock(PlatformTransactionManager.class), clock, notifications);
    }

    /** Đơn và phiếu đã trả xong; {@code status} là trạng thái phiếu khi tiền về. */
    private Order orderWithIntent(long code, PaymentIntent.Status status, Instant expiresAt) {
        Order order = new Order();
        order.setCode("ABC234");
        order.setCustomerId(UUID.randomUUID());
        PaymentIntent intent = new PaymentIntent();
        intent.setOrderId(order.getId());
        intent.setPurpose(PaymentIntent.Purpose.FULL);
        intent.setStatus(status);
        intent.setGatewayAmount(30000);
        intent.setExpiresAt(expiresAt);
        when(intents.idByOrderCode(code)).thenReturn(Optional.of(intent.getId()));
        when(intents.orderIdOf(intent.getId())).thenReturn(Optional.of(order.getId()));
        when(intents.lock(intent.getId())).thenReturn(Optional.of(intent));
        when(orders.lock(order.getId())).thenReturn(Optional.of(order));
        return order;
    }

    @Test
    void aSecondPaymentForAPaidOrderTellsTheCustomerHowToGetItBack() {
        PaymentService service = paymentService();
        Order order = orderWithIntent(100000201L, PaymentIntent.Status.PAID, NOW.plusSeconds(60));

        Payment p = service.onGatewayPaid(Payment.Method.SEPAY, 100000201L, 30000, "FT2635000001", "970422",
                "0123456789", "NGUYEN VAN A", null);

        assertThat(p.getStatus()).isEqualTo(Payment.Status.REJECTED);
        assertThat(p.getRejectReason()).isEqualTo(Payment.RejectReason.INTENT_CLOSED);
        assertThat(order.getPaidAmount()).isZero();
        verify(notifications).enqueue(eq(Notification.Type.PAYMENT_NOT_RECORDED), eq(order.getId()),
                eq(order.getCustomerId()), eq("Khoản 30.000 đ chưa được ghi nhận"),
                eq("Đơn ABC234: Đơn đã được thanh toán trước đó, khoản này là trả trùng. Vào Báo lỗi, chọn Yêu cầu hoàn tiền,"
                        + " kèm số biên nhận " + p.getReceiptNo() + "; cửa hàng sẽ chuyển trả."),
                isNull(), eq("payment:" + p.getReceiptNo() + ":NOT_RECORDED"));
    }

    @Test
    void lateAndWrongAmountsAlsoTellTheCustomer() {
        PaymentService service = paymentService();
        orderWithIntent(100000202L, PaymentIntent.Status.PENDING, NOW.minusSeconds(600));
        orderWithIntent(100000203L, PaymentIntent.Status.PENDING, NOW.plusSeconds(600));

        Payment late = service.onGatewayPaid(Payment.Method.SEPAY, 100000202L, 30000, "FT2635000002", null, null, null, null);
        Payment wrong = service.onGatewayPaid(Payment.Method.SEPAY, 100000203L, 25000, "FT2635000003", null, null, null, null);

        assertThat(late.getRejectReason()).isEqualTo(Payment.RejectReason.LATE);
        assertThat(wrong.getRejectReason()).isEqualTo(Payment.RejectReason.AMOUNT_MISMATCH);
        verify(notifications).enqueue(eq(Notification.Type.PAYMENT_NOT_RECORDED), any(), any(), anyString(),
                eq("Đơn ABC234: Tiền về sau khi phiếu thu hết hạn. Vào Báo lỗi, chọn Yêu cầu hoàn tiền, kèm số biên nhận "
                        + late.getReceiptNo() + "; cửa hàng sẽ chuyển trả."), isNull(), anyString());
        verify(notifications).enqueue(eq(Notification.Type.PAYMENT_NOT_RECORDED), any(), any(), anyString(),
                eq("Đơn ABC234: Số tiền không khớp phiếu thu. Vào Báo lỗi, chọn Yêu cầu hoàn tiền, kèm số biên nhận "
                        + wrong.getReceiptNo() + "; cửa hàng sẽ chuyển trả."), isNull(), anyString());
    }

    @Test
    void moneyForAnUnknownCodeIsRecordedAndOnlyTheStoreIsTold() {
        PaymentService service = paymentService();
        when(intents.idByOrderCode(999L)).thenReturn(Optional.empty());

        Payment p = service.onGatewayPaid(Payment.Method.SEPAY, 999L, 30000, "FT2635000004", null, null, null, null);

        assertThat(p.getRejectReason()).isEqualTo(Payment.RejectReason.UNKNOWN_ORDER);
        assertThat(p.getOrderId()).isNull();
        verify(payments).saveAndFlush(p);
        // Không có khách để báo; chủ cửa hàng và nhân viên vẫn phải biết để chuyển trả (P2, sự kiện 4).
        verify(notifications, never()).enqueue(any(), any(), any(), anyString(), anyString(), any(), anyString());
        verify(notifications).notifyRole(eq(Set.of(Role.OWNER, Role.STAFF)), eq(Notification.Type.PAYMENT_REJECTED_STORE),
                eq("Tiền về chưa ghi nhận 30.000 đ"), anyString(), eq("/owner/payments/rejected"),
                eq(NotificationService.HIGH), eq("payment-rejected:" + p.getId()));
    }

    private RejectedPaymentService rejected() {
        return new RejectedPaymentService(payments, jdbc, audit, clock);
    }

    private static Payment payment(Payment.Status status) {
        Payment p = new Payment();
        p.setReceiptNo("BN261216-ABCDEFGH");
        p.setAmount(30000);
        p.setStatus(status);
        p.setRejectReason(status == Payment.Status.REJECTED ? Payment.RejectReason.INTENT_CLOSED : null);
        return p;
    }

    private static UUID signInAsOwner() {
        Actor.User owner = new Actor.User(UUID.randomUUID(), "owner@sslos.test", Set.of(Role.OWNER));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(owner, null, List.of()));
        return owner.getId();
    }

    @Test
    void ownerMarksARejectedPaymentAsReturnedWithANote() {
        UUID owner = signInAsOwner();
        Payment p = payment(Payment.Status.REJECTED);
        when(payments.lock(p.getId())).thenReturn(Optional.of(p));

        rejected().settle(p.getId(), "  Đã chuyển VCB FT123  ");

        assertThat(p.getSettledAt()).isEqualTo(NOW);
        assertThat(p.getSettledBy()).isEqualTo(owner);
        assertThat(p.getSettledNote()).isEqualTo("Đã chuyển VCB FT123");
        verify(audit).user(eq("PAYMENT_SETTLED"), eq("payment_receipt"), eq(p.getId().toString()),
                eq("Đã chuyển VCB FT123"), isNull(), any());
    }

    @Test
    void settlingTwiceIsAConflict() {
        signInAsOwner();
        Payment p = payment(Payment.Status.REJECTED);
        p.setSettledAt(NOW.minusSeconds(3600));
        when(payments.lock(p.getId())).thenReturn(Optional.of(p));

        assertThatThrownBy(() -> rejected().settle(p.getId(), "Trả lần hai"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.CONFLICT));
        verify(payments, never()).saveAndFlush(any());
        verifyNoInteractions(audit);
    }

    @Test
    void aCapturedPaymentCannotBeSettled() {
        signInAsOwner();
        Payment p = payment(Payment.Status.CAPTURED);
        when(payments.lock(p.getId())).thenReturn(Optional.of(p));

        assertThatThrownBy(() -> rejected().settle(p.getId(), "Nhầm khoản"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.CONFLICT));
        assertThat(p.getSettledAt()).isNull();
    }

    @Test
    void aNoteIsRequired() {
        signInAsOwner();
        assertThatThrownBy(() -> rejected().settle(UUID.randomUUID(), " x "))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.REASON_REQUIRED));
        verifyNoInteractions(payments);
    }

    @Test
    void showsOnlyTheLastFourDigitsOfThePayerAccount() {
        assertThat(RejectedPaymentService.maskAccount("0123456789")).isEqualTo("••••6789");
        assertThat(RejectedPaymentService.maskAccount("123")).isEqualTo("123");
        assertThat(RejectedPaymentService.maskAccount(null)).isNull();
    }

    @Test
    void readsTheSettleBodyFromJson() {
        RejectedPaymentController.SettleBody body = tools.jackson.databind.json.JsonMapper.builder().build()
                .readValue("{\"note\":\"Đã chuyển VCB\"}", RejectedPaymentController.SettleBody.class);
        assertThat(body.getNote()).isEqualTo("Đã chuyển VCB");
    }

    @Test
    void readsTheSettledFilter() {
        assertThat(RejectedPaymentController.parse("false")).isEqualTo(RejectedPaymentService.Settled.PENDING);
        assertThat(RejectedPaymentController.parse("true")).isEqualTo(RejectedPaymentService.Settled.SETTLED);
        assertThat(RejectedPaymentController.parse("all")).isEqualTo(RejectedPaymentService.Settled.ALL);
    }
}
