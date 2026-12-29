package com.laundry.order;

import com.laundry.audit.AuditService;
import com.laundry.common.error.BusinessException;
import com.laundry.notification.NotificationService;
import com.laundry.payment.PaymentService;
import com.laundry.store.StoreService;
import com.laundry.store.StoreSettings;
import com.laundry.user.UserRepository;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Quy tắc mã giảm giá thưởng check-out (quyết định 04/12/2026). */
class VoucherServiceTest {

    static final Instant NOW = Instant.parse("2026-12-04T03:00:00Z");

    final VoucherRepository vouchers = mock(VoucherRepository.class);
    final OrderRepository orders = mock(OrderRepository.class);
    final OrderLegRepository legs = mock(OrderLegRepository.class);
    final FoundItemRepository foundItems = mock(FoundItemRepository.class);
    final StoreService store = mock(StoreService.class);
    final PaymentService payments = mock(PaymentService.class);
    final NotificationService notifications = mock(NotificationService.class);
    final BookingSupport support = mock(BookingSupport.class);
    final PromotionRepository promotionRepo = mock(PromotionRepository.class);
    final PromotionRedemptionRepository redemptions = mock(PromotionRedemptionRepository.class);
    final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    final StoreSettings settings = new StoreSettings();
    VoucherService service;
    PromotionService promotions;

    @BeforeEach
    void setUp() {
        settings.setTimezone("Asia/Ho_Chi_Minh");
        settings.setCheckoutRewardEnabled(true);
        settings.setCheckoutRewardVnd(5000);
        settings.setVoucherValidDays(30);
        settings.setVoucherMinOrderVnd(10_000);
        when(store.settings()).thenReturn(settings);
        when(vouchers.saveAndFlush(any())).thenAnswer(new Answer<Object>() {
            @Override
            public Object answer(InvocationOnMock i) {
                return i.getArgument(0);
            }
        });
        when(orders.saveAndFlush(any())).thenAnswer(new Answer<Object>() {
            @Override
            public Object answer(InvocationOnMock i) {
                return i.getArgument(0);
            }
        });
        when(support.policy(any())).thenReturn(BusinessRulesTest.P);   // tiền giữ chỗ 20%, làm tròn 1.000
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        promotions = new PromotionService(promotionRepo, redemptions, mock(UserRepository.class), store,
                mock(AuditService.class), jdbc, new QrCodes("secret"), clock);
        service = new VoucherService(vouchers, orders, legs, foundItems, mock(UserRepository.class), store, payments,
                notifications, mock(OrderEventLog.class), support, promotions, jdbc, clock);
    }

    static Order order(Order.Channel channel, long total) {
        Order o = new Order();
        o.setCode("ABC234");
        o.setChannel(channel);
        o.setService(Order.Service.WASH);
        o.setStatus(Order.Status.HOLD);
        o.setHoldExpiresAt(NOW.plusSeconds(300));
        o.setTotalAmount(total);
        o.setDepositAmount(total);
        return o;
    }

    Voucher voucher(String code) {
        Voucher v = new Voucher();
        v.setCode(code);
        v.setAmount(5000);
        v.setSourceOrderId(UUID.randomUUID());
        v.setIssuedAt(NOW.minus(Duration.ofDays(1)));
        v.setExpiresAt(NOW.plus(Duration.ofDays(29)));
        when(vouchers.lockByCode(code)).thenReturn(Optional.of(v));
        when(vouchers.lock(v.getId())).thenReturn(Optional.of(v));
        when(vouchers.findById(v.getId())).thenReturn(Optional.of(v));
        return v;
    }

    // ---------------------------------------------------------------- dùng mã

    @Test
    void kioskOrderPaysTheDiscountedTotalAndTheCodeIsUsedOnce() {
        Voucher v = voucher("SACH7K3Q9X");
        Order o = order(Order.Channel.KIOSK, 30_000);
        // Khách gõ thường, có gạch / khoảng trắng: vẫn nhận.
        service.apply(o, " sach-7k3q9x ");
        assertThat(o.getTotalAmount()).isEqualTo(25_000);
        assertThat(o.getDepositAmount()).isEqualTo(25_000);
        assertThat(o.getDiscountAmount()).isEqualTo(5000);
        assertThat(o.getVoucherId()).isEqualTo(v.getId());
        assertThat(v.getStatus()).isEqualTo(Voucher.Status.USED);
        assertThat(v.getUsedOrderId()).isEqualTo(o.getId());
        verify(payments).cancelPending(o.getId());   // QR cũ theo giá cũ bị hủy

        Order other = order(Order.Channel.KIOSK, 30_000);
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                service.apply(other, "SACH7K3Q9X");
            }
        }).hasMessageContaining("đã được dùng");
    }

    @Test
    void appOrderRecomputesTheDepositFromTheDiscountedTotal() {
        voucher("SACH7K3Q9X");
        Order o = order(Order.Channel.APP, 30_000);
        o.setDepositAmount(6000);
        service.apply(o, "SACH7K3Q9X");
        assertThat(o.getTotalAmount()).isEqualTo(25_000);
        assertThat(o.getDepositAmount()).isEqualTo(5000);   // 20% của 25.000
    }

    @Test
    void refusesExpiredRevokedOwnOrderSmallOrderAndPaidOrder() {
        Voucher expired = voucher("SACHEXPIRE");
        expired.setExpiresAt(NOW.minusSeconds(1));
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                service.apply(order(Order.Channel.KIOSK, 30_000), "SACHEXPIRE");
            }
        }).hasMessageContaining("hết hạn");

        Voucher revoked = voucher("SACHREVOKE");
        revoked.setStatus(Voucher.Status.REVOKED);
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                service.apply(order(Order.Channel.KIOSK, 30_000), "SACHREVOKE");
            }
        }).hasMessageContaining("thu hồi");

        Voucher own = voucher("SACHOWNORD");
        Order source = order(Order.Channel.KIOSK, 30_000);
        own.setSourceOrderId(source.getId());
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                service.apply(source, "SACHOWNORD");
            }
        }).hasMessageContaining("lần giặt / sấy sau");

        voucher("SACHSMALL2");
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                service.apply(order(Order.Channel.KIOSK, 8000), "SACHSMALL2");
            }
        }).hasMessageContaining("10.000");

        voucher("SACHPAID22");
        Order paid = order(Order.Channel.APP, 30_000);
        paid.setPaidAmount(6000);
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                service.apply(paid, "SACHPAID22");
            }
        }).hasMessageContaining("trước khi thanh toán");

        Order laundry = order(Order.Channel.KIOSK, 30_000);
        laundry.setService(Order.Service.LAUNDRY);
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                service.apply(laundry, "SACHPAID22");
            }
        }).hasMessageContaining("tự phục vụ");

        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                service.apply(order(Order.Channel.KIOSK, 30_000), "KHONGCO");
            }
        }).isInstanceOf(BusinessException.class).hasMessageContaining("không đúng");
    }

    @Test
    void neverDiscountsBelowTheSmallestPayableAmount() {
        settings.setVoucherMinOrderVnd(0);
        voucher("SACH7K3Q9X");
        Order o = order(Order.Channel.KIOSK, 6000);
        service.apply(o, "SACH7K3Q9X");
        assertThat(o.getTotalAmount()).isEqualTo(VoucherService.MIN_PAYABLE_VND);
        assertThat(o.getDiscountAmount()).isEqualTo(4000);
    }

    @Test
    void removingTheCodeRestoresThePriceAndFreesTheCode() {
        Voucher v = voucher("SACH7K3Q9X");
        Order o = order(Order.Channel.KIOSK, 30_000);
        service.apply(o, "SACH7K3Q9X");
        service.remove(o);
        assertThat(o.getTotalAmount()).isEqualTo(30_000);
        assertThat(o.getDiscountAmount()).isZero();
        assertThat(o.getVoucherId()).isNull();
        assertThat(v.getStatus()).isEqualTo(Voucher.Status.ISSUED);
        assertThat(v.getUsedOrderId()).isNull();
    }

    // ---------------------------------------------------------------- đơn đóng

    Order closedWith(Voucher v, Order.CancellationKind kind, boolean legStarted) {
        Order o = order(Order.Channel.APP, 30_000);
        service.apply(o, v.getCode());
        o.setStatus(Order.Status.CANCELLED);
        o.setCancellationKind(kind);
        OrderLeg leg = new OrderLeg();
        if (legStarted) leg.setStartedAt(NOW);
        when(legs.findByOrderIdOrderByLegNo(o.getId())).thenReturn(List.of(leg));
        return o;
    }

    @Test
    void customerCancellationBeforeTheMachineRanGivesTheCodeBack() {
        Voucher v = voucher("SACH7K3Q9X");
        service.releaseOnClose(closedWith(v, Order.CancellationKind.CUSTOMER, false));
        assertThat(v.getStatus()).isEqualTo(Voucher.Status.ISSUED);
    }

    @Test
    void noShowOrAMachineThatAlreadyRanKeepsTheCodeUsed() {
        Voucher noShow = voucher("SACHNOSHOW");
        service.releaseOnClose(closedWith(noShow, Order.CancellationKind.NO_SHOW, false));
        assertThat(noShow.getStatus()).isEqualTo(Voucher.Status.USED);

        Voucher ran = voucher("SACHRAN222");
        service.releaseOnClose(closedWith(ran, Order.CancellationKind.STORE_FAULT, true));
        assertThat(ran.getStatus()).isEqualTo(Voucher.Status.USED);
    }

    // ---------------------------------------------------------------- tặng mã

    Order completed() {
        Order o = order(Order.Channel.KIOSK, 30_000);
        o.setStatus(Order.Status.COMPLETED);
        o.setGuestPhone("+84901234567");
        when(vouchers.findBySourceOrderId(o.getId())).thenReturn(Optional.empty());
        when(foundItems.findByOrderIdOrderByFoundAt(o.getId())).thenReturn(List.of());
        return o;
    }

    @Test
    void checkoutOfACompletedOrderIssuesOneCodeAndTellsTheCustomer() {
        Order o = completed();
        VoucherService.Reward r = service.rewardCheckout(o);
        Voucher v = r.getVoucher();
        assertThat(v).isNotNull();
        assertThat(v.getCode()).startsWith("SACH").hasSize(10);
        assertThat(VoucherService.display(v.getCode())).startsWith("SACH-");
        assertThat(v.getAmount()).isEqualTo(5000);
        assertThat(v.getExpiresAt()).isEqualTo(NOW.plus(Duration.ofDays(30)));
        assertThat(v.getSourceOrderId()).isEqualTo(o.getId());
        assertThat(v.getPhone()).isEqualTo("+84901234567");
        verify(notifications).order(eq(o), eq(com.laundry.notification.Notification.Type.VOUCHER_ISSUED), anyString(),
                anyString(), eq(null));

        when(vouchers.findBySourceOrderId(o.getId())).thenReturn(Optional.of(v));
        when(vouchers.lock(v.getId())).thenReturn(Optional.of(v));
        assertThat(service.rewardCheckout(o).getVoucher()).isSameAs(v);   // không phát mã thứ hai
        assertThat(v.getActivatedAt()).isEqualTo(NOW);
    }

    @Test
    void noCodeWhenTheProgramIsOffTheOrderIsNotDoneOrStaffFoundItems() {
        Order o = completed();
        settings.setCheckoutRewardEnabled(false);
        assertThat(service.rewardCheckout(o)).isEqualTo(new VoucherService.Reward(null, null));
        settings.setCheckoutRewardEnabled(true);

        // Giặt + sấy: xác nhận ở máy giặt (đơn chưa xong) chưa có mã.
        o.setStatus(Order.Status.IN_PROGRESS);
        assertThat(service.rewardCheckout(o).getReason()).contains("máy sấy").contains("nhập mã đơn và 4 số cuối");
        o.setStatus(Order.Status.COMPLETED);

        when(foundItems.findByOrderIdOrderByFoundAt(o.getId())).thenReturn(List.of(new FoundItem()));
        assertThat(service.rewardCheckout(o).getReason()).contains("đồ bỏ quên");
        verify(vouchers, never()).saveAndFlush(any());
    }

    @Test
    void foundItemAfterCheckoutRevokesAnUnusedCodeOnly() {
        Order o = completed();
        Voucher v = voucher("SACH7K3Q9X");
        v.setSourceOrderId(o.getId());
        when(vouchers.findBySourceOrderId(o.getId())).thenReturn(Optional.of(v));
        service.revokeForFoundItem(o, "WM001");
        assertThat(v.getStatus()).isEqualTo(Voucher.Status.REVOKED);
        assertThat(v.getRevokeReason()).contains("WM001");

        Voucher used = voucher("SACHUSED22");
        used.setStatus(Voucher.Status.USED);
        used.setSourceOrderId(o.getId());
        when(vouchers.findBySourceOrderId(o.getId())).thenReturn(Optional.of(used));
        service.revokeForFoundItem(o, "WM001");
        assertThat(used.getStatus()).isEqualTo(Voucher.Status.USED);
    }

    // ---------------------------------------------------------------- mã in trên hoá đơn

    Order paidOpen() {
        Order o = order(Order.Channel.KIOSK, 30_000);
        o.setStatus(Order.Status.CONFIRMED);
        o.setPaidAmount(30_000);
        o.setGuestPhone("+84901234567");
        when(vouchers.findBySourceOrderId(o.getId())).thenReturn(Optional.empty());
        when(foundItems.findByOrderIdOrderByFoundAt(o.getId())).thenReturn(List.of());
        return o;
    }

    @Test
    void receiptPrintsAPendingCodeThatCannotBeUsedBeforeCheckout() {
        Order o = paidOpen();
        Voucher v = service.pendingForReceipt(o);
        assertThat(v.getStatus()).isEqualTo(Voucher.Status.PENDING);
        assertThat(v.getExpiresAt()).isNull();
        assertThat(v.getActivatedAt()).isNull();
        assertThat(service.viewOf(v).getState()).isEqualTo(VoucherService.State.PENDING);

        // In lại: cùng một mã.
        when(vouchers.findBySourceOrderId(o.getId())).thenReturn(Optional.of(v));
        assertThat(service.pendingForReceipt(o)).isSameAs(v);

        when(vouchers.lockByCode(v.getCode())).thenReturn(Optional.of(v));
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                service.apply(order(Order.Channel.KIOSK, 30_000), v.getCode());
            }
        }).hasMessageContaining("chưa có hiệu lực");
    }

    @Test
    void checkoutActivatesThePrintedCodeEvenIfTheProgramWasTurnedOff() {
        Order o = paidOpen();
        Voucher v = service.pendingForReceipt(o);
        when(vouchers.findBySourceOrderId(o.getId())).thenReturn(Optional.of(v));
        when(vouchers.lock(v.getId())).thenReturn(Optional.of(v));
        settings.setCheckoutRewardEnabled(false);

        // Giặt + sấy: xác nhận ở máy giặt chưa kích hoạt.
        o.setStatus(Order.Status.IN_PROGRESS);
        assertThat(service.rewardCheckout(o).getReason()).contains("in trên hoá đơn");
        assertThat(v.getStatus()).isEqualTo(Voucher.Status.PENDING);

        o.setStatus(Order.Status.COMPLETED);
        VoucherService.Reward r = service.rewardCheckout(o);
        assertThat(r.getVoucher()).isSameAs(v);
        assertThat(r.isPrinted()).isTrue();
        assertThat(v.getStatus()).isEqualTo(Voucher.Status.ISSUED);
        assertThat(v.getActivatedAt()).isEqualTo(NOW);
        assertThat(v.getExpiresAt()).isEqualTo(NOW.plus(Duration.ofDays(30)));   // hạn tính từ lúc check-out

        // Quét lại lần nữa: không kích hoạt / phát thêm.
        VoucherService.Reward again = service.rewardCheckout(o);
        assertThat(again.getVoucher()).isSameAs(v);
        assertThat(again.isPrinted()).isFalse();
    }

    @Test
    void noPrintedCodeWhenTheProgramIsOffOrTheOrderIsNotPaidYet() {
        Order o = paidOpen();
        settings.setCheckoutRewardEnabled(false);
        assertThat(service.pendingForReceipt(o)).isNull();
        settings.setCheckoutRewardEnabled(true);
        o.setStatus(Order.Status.HOLD);
        assertThat(service.pendingForReceipt(o)).isNull();
        verify(vouchers, never()).saveAndFlush(any());
    }

    @Test
    void foundItemRevokesAPrintedCodeToo() {
        Order o = paidOpen();
        Voucher v = service.pendingForReceipt(o);
        when(vouchers.findBySourceOrderId(o.getId())).thenReturn(Optional.of(v));
        when(vouchers.lock(v.getId())).thenReturn(Optional.of(v));
        service.revokeForFoundItem(o, "WM001");
        assertThat(v.getStatus()).isEqualTo(Voucher.Status.REVOKED);
        assertThat(v.getRevokeReason()).contains("WM001").doesNotContain("xác nhận lồng sạch");
        assertThat(service.pendingForReceipt(o)).isNull();   // in lại: không còn mã
    }

    // ---------------------------------------------------------------- mã khuyến mãi (chủ cửa hàng tạo)

    Promotion promotion(String code) {
        Promotion p = new Promotion();
        p.setCode(code);
        p.setName("Khai trương");
        p.setDiscountType(Promotion.DiscountType.PERCENT);
        p.setPercent(20);
        p.setStartsAt(NOW.minus(Duration.ofDays(1)));
        p.setEndsAt(NOW.plus(Duration.ofDays(6)));
        p.setMaxUses(100);
        p.setPerCustomerLimit(1);
        when(promotionRepo.lockByCode(code)).thenReturn(Optional.of(p));
        when(promotionRepo.findById(p.getId())).thenReturn(Optional.of(p));
        return p;
    }

    static Order walkIn(long total) {
        Order o = order(Order.Channel.KIOSK, total);
        o.setGuestPhone("+84901234567");
        return o;
    }

    @Test
    void promotionCodeGivesAPercentOffAndTakesOneUse() {
        Promotion p = promotion("KHAITRUONG");
        Order o = walkIn(30_000);
        service.apply(o, "khai truong");
        assertThat(o.getDiscountAmount()).isEqualTo(6000);   // 20% của 30.000
        assertThat(o.getTotalAmount()).isEqualTo(24_000);
        assertThat(o.getPromotionId()).isEqualTo(p.getId());
        assertThat(o.getVoucherId()).isNull();
        assertThat(service.codeOf(o)).isEqualTo("KHAITRUONG");
        verify(redemptions).saveAndFlush(any(PromotionRedemption.class));
        verify(payments).cancelPending(o.getId());
    }

    @Test
    void percentRoundsDownToHundredsAndRespectsTheCap() {
        Promotion p = promotion("GIAM15");
        p.setPercent(15);
        assertThat(PromotionService.rawDiscount(p, 25_500)).isEqualTo(3800);   // 3.825 → 3.800
        p.setMaxDiscountVnd(3000L);
        assertThat(PromotionService.rawDiscount(p, 25_500)).isEqualTo(3000);
        p.setDiscountType(Promotion.DiscountType.AMOUNT);
        p.setPercent(null);
        p.setMaxDiscountVnd(null);
        p.setAmountVnd(10_000L);
        assertThat(PromotionService.rawDiscount(p, 25_500)).isEqualTo(10_000);
    }

    @Test
    void amountPromotionNeverGoesBelowTheSmallestPayableAmount() {
        Promotion p = promotion("TANG20K");
        p.setDiscountType(Promotion.DiscountType.AMOUNT);
        p.setPercent(null);
        p.setAmountVnd(20_000L);
        Order o = walkIn(15_000);
        service.apply(o, "TANG20K");
        assertThat(o.getTotalAmount()).isEqualTo(VoucherService.MIN_PAYABLE_VND);
        assertThat(o.getDiscountAmount()).isEqualTo(15_000 - VoucherService.MIN_PAYABLE_VND);
    }

    @Test
    void refusesPausedNotStartedEndedExhaustedUsedBySameCustomerAndSmallOrders() {
        final Promotion p = promotion("KHAITRUONG");
        p.setActive(false);
        assertRefused("KHAITRUONG", "tạm dừng");
        p.setActive(true);
        p.setStartsAt(NOW.plus(Duration.ofDays(1)));
        assertRefused("KHAITRUONG", "có hiệu lực từ");
        p.setStartsAt(NOW.minus(Duration.ofDays(9)));
        p.setEndsAt(NOW);
        assertRefused("KHAITRUONG", "hết hạn");
        p.setActive(false); // HT7-12: vừa tạm dừng vừa hết hạn thì báo hết hạn
        assertRefused("KHAITRUONG", "hết hạn");
        p.setActive(true);
        p.setEndsAt(NOW.plus(Duration.ofDays(1)));
        when(redemptions.countByPromotionId(p.getId())).thenReturn(100L);
        assertRefused("KHAITRUONG", "hết lượt");
        when(redemptions.countByPromotionId(p.getId())).thenReturn(3L);
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(), any(), any(), any())).thenReturn(1L);
        assertRefused("KHAITRUONG", "đã dùng mã");
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(), any(), any(), any())).thenReturn(0L);
        p.setMinOrderVnd(50_000);
        assertRefused("KHAITRUONG", "đơn từ 50.000");
        assertRefused("KHONGCO", "không đúng");
    }

    private void assertRefused(final String code, String message) {
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                service.apply(walkIn(30_000), code);
            }
        }).isInstanceOf(BusinessException.class).hasMessageContaining(message);
    }

    @Test
    void removingOrACustomerCancellationGivesThePromotionUseBack() {
        promotion("KHAITRUONG");
        PromotionRedemption r = new PromotionRedemption();
        Order o = walkIn(30_000);
        service.apply(o, "KHAITRUONG");
        when(redemptions.findByOrderId(o.getId())).thenReturn(Optional.of(r));
        service.remove(o);
        assertThat(o.getTotalAmount()).isEqualTo(30_000);
        assertThat(o.getDiscountAmount()).isZero();
        assertThat(o.getPromotionId()).isNull();
        verify(redemptions).delete(r);

        Order cancelled = walkIn(30_000);
        service.apply(cancelled, "KHAITRUONG");
        cancelled.setCancellationKind(Order.CancellationKind.CUSTOMER);
        when(redemptions.findByOrderId(cancelled.getId())).thenReturn(Optional.of(r));
        service.releaseOnClose(cancelled);
        verify(redemptions, org.mockito.Mockito.times(2)).delete(r);
    }

    @Test
    void anOrderKeepsOneCodeOnly() {
        promotion("KHAITRUONG");
        voucher("SACH7K3Q9X");
        final Order o = walkIn(30_000);
        service.apply(o, "KHAITRUONG");
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                service.apply(o, "SACH7K3Q9X");
            }
        }).hasMessageContaining("đã dùng một mã");
        service.apply(o, "KHAITRUONG");   // nhập lại đúng mã đang dùng: không đổi gì
        assertThat(o.getDiscountAmount()).isEqualTo(6000);
    }

    @Test
    void promotionIsAcceptedAtTheLastUseTheExactMinimumAndTheStartInstant() {
        Promotion p = promotion("KHAITRUONG");
        Order o = order(Order.Channel.KIOSK, 30_000);
        o.setGuestPhone("+84901234567");
        when(redemptions.countByPromotionId(p.getId())).thenReturn(99L);
        assertThat(promotions.discountFor(o, p)).isEqualTo(6_000);
        p.setMinOrderVnd(30_000);
        assertThat(promotions.discountFor(o, p)).isEqualTo(6_000);
        p.setStartsAt(NOW);
        assertThat(promotions.discountFor(o, p)).isEqualTo(6_000);
        p.setMinOrderVnd(30_001);
        assertThatThrownBy(() -> promotions.discountFor(o, p)).hasMessageContaining("đơn từ 30.001");
    }
}
