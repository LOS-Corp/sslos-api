package com.laundry.order;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** HT3-03: "Không sấy nữa" khi máy giặt đã chạy mà máy sấy chưa chạy. */
class SkipDryerFlowTest extends OrderFlowTestBase {

    @Autowired
    OrderViews views;
    @Autowired
    TrackController track;
    @Autowired
    QrCodes qr;

    @Autowired
    CheckInService checkIn;
    @Autowired
    CheckoutService checkout;
    @Autowired
    VoucherService vouchers;

    private Order o;
    private OrderLeg wash;
    private OrderLeg dry;

    private void combo(OrderLeg.Status washing) {
        o = order(Order.Service.WASH_DRY, in(-40));
        o.setTotalAmount(60_000);
        o.setPaidAmount(60_000);
        wash = leg(o, 1, w1, washing, -30, 25);
        if (washing != OrderLeg.Status.SCHEDULED) wash.setStartedAt(in(-30));
        dry = leg(o, 2, d1, OrderLeg.Status.SCHEDULED, 0, 65);
        orders.flush();
        legs.flush();
    }

    /** Trang tra đơn cần hạn bấm START để nói "quét lại vé trước HH:MM" (HT3-06); máy sấy đã chạy thì thôi. */
    @Test
    void theTrackingPageKnowsTheDryerStartDeadline() {
        washDone();
        TrackController.TrackLeg shown = track.get(o.getId(), qr.trackToken(o.getId())).getLegs().get(1);
        assertThat(shown.getStartDeadlineAt()).isNotNull().isEqualTo(dry.getStartDeadlineAt());
        dry.setStatus(OrderLeg.Status.RUNNING);
        legs.flush();
        assertThat(track.get(o.getId(), qr.trackToken(o.getId())).getLegs().get(1).getStartDeadlineAt()).isNull();
    }

    private void washDone() {
        combo(OrderLeg.Status.RUNNING);
        runs.finish(wash);
        legs.flush();
    }

    private void skip() {
        switches.skipDryer(o.getId(), 2, who);
        orders.flush();
        legs.flush();
    }

    private void refused(String message) {
        OrderLeg.Status before = dry.getStatus();
        assertThatThrownBy(this::skip).isInstanceOf(BusinessException.class).hasMessageContaining(message)
                .satisfies(e -> assertThat(((BusinessException) e).code()).isEqualTo(ErrorCode.ORDER_STATE));
        assertThat(dry.getStatus()).isEqualTo(before);
        assertThat(events("DRYER_SKIPPED")).isZero();
    }

    private long events(String type) {
        return jdbc.queryForObject("select count(*) from order_events where order_id = ? and event_type = ?", Long.class, o.getId(), type);
    }

    private String notice(String title) {
        return jdbc.queryForObject("select payload->>'body' from notifications where order_id = ? and channel = 'IN_APP'"
                + " and payload->>'title' = ?", String.class, o.getId(), title);
    }

    @Test
    void skippingWhileWashingFreesTheDryerAndTheOrderGoesOnAsWashOnly() {
        combo(OrderLeg.Status.RUNNING);
        skip();
        assertThat(dry.getStatus()).isEqualTo(OrderLeg.Status.CANCELLED);
        assertThat(support.reservation(dry).isActive()).isFalse();
        assertThat(o.getStatus()).isEqualTo(Order.Status.IN_PROGRESS);
        assertThat(o.getTotalAmount()).isEqualTo(60_000);
        assertThat(violation(o)).isFalse();
        assertThat(events("DRYER_SKIPPED")).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from issue_reports where order_id = ?", Long.class, o.getId())).isZero();
        assertThat(notice("Đơn " + o.getCode() + ": đã bỏ lượt sấy")).contains("G1D1 đã nhả").contains("G1W1 xong thì bạn lấy đồ về")
                .contains(CancellationRules.MONEY_HELP);
        OrderViews.OrderView v = views.view(o, false);
        assertThat(v.getLegs().get(1).isSkipped()).isTrue();
        assertThat(v.getLegs().get(1).getPriceAmount()).isEqualTo(30_000);
        assertThat(v.getLegs().get(0).getMinutesAfterEnd()).isEqualTo(POLICY.getUnloadMinutes());

        runs.finish(wash);
        legs.flush();
        assertThat(notice("Máy đã xong")).contains("phút lấy đồ").doesNotContain("máy sấy");
        runs.unloadedByCustomer(o.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.COMPLETED);
    }

    @Test
    void skippingAnOpenedDryerRevokesItAndKeepsTimeToTakeTheClothes() {
        washDone();
        assertThat(dry.getStatus()).isEqualTo(OrderLeg.Status.ACTIVATED);
        com.laundry.device.DeviceCommand sent = new com.laundry.device.DeviceCommand();
        sent.setDeviceId("ESP-D1");
        when(devices.lastAuthorization(dry.getId())).thenReturn(sent);
        when(devices.machineTarget(d1.getId())).thenReturn(new com.laundry.device.DeviceCommandService.Target("ESP-D1", "G1D1"));
        // Máy sấy được hẹn lâu hơn hạn lấy đồ của máy giặt: bỏ sấy không rút ngắn hạn đang có.
        dry.setStartDeadlineAt(in(30));
        runs.holdWasherForTransfer(o.getId());
        java.time.Instant before = support.unloadDeadline(o, wash, support.legs(o.getId()));
        assertThat(before).isEqualTo(in(30));

        skip();
        verify(devices).trySend(any(), argThat(s -> "REVOKE_START".equals(s.getType())));
        assertThat(support.unloadDeadline(o, wash, support.legs(o.getId()))).isEqualTo(before);
        assertThat(support.nextCustomerAt(o, wash, support.legs(o.getId()))).isNull();
        assertThat(support.reservation(dry).isActive()).isFalse();
        assertThat(notice("Đơn " + o.getCode() + ": đã bỏ lượt sấy")).contains("Lấy đồ ở máy giặt G1W1 trước");
    }

    @Test
    void skippingAfterTheClothesLeftTheWasherCompletesTheOrder() {
        washDone();
        runs.unloadedByCustomer(o.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.IN_PROGRESS);
        skip();
        assertThat(o.getStatus()).isEqualTo(Order.Status.COMPLETED);
        assertThat(o.getCancellationKind()).isNull();
    }

    @org.junit.jupiter.api.AfterEach
    void signOut() {
        org.springframework.security.core.context.SecurityContextHolder.clearContext();
    }

    private void atKiosk() {
        jdbc.update("update store_settings set checkout_reward_enabled = true, checkout_reward_vnd = 5000");
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        new com.laundry.security.Actor.Kiosk(java.util.UUID.randomUUID(), "K1"), null, java.util.List.of()));
    }

    private CheckoutService.Result skipped() {
        CheckoutService.Result r = checkout.skipDryer(o.getId(), 2, who);
        orders.flush();
        legs.flush();
        return r;
    }

    /** L4-02: đã check-out máy giặt ở kiosk, bỏ sấy thì đơn xong: mã đến ngay lúc đó, chỉ một mã. */
    @Test
    void skippingAfterTheWasherCheckoutGivesThePromisedCode() {
        atKiosk();
        washDone();
        assertThat(views.view(o, false).isCheckoutRewardable()).isTrue();
        assertThat(checkout.checkout(o.getId(), true, true).getVoucher()).isNull();
        CheckoutService.Result r = skipped();
        assertThat(o.getStatus()).isEqualTo(Order.Status.COMPLETED);
        assertThat(r.getVoucher()).isNotNull();
        assertThat(r.getVoucher().getAmount()).isEqualTo(5000);
        assertThat(r.getVoucher().getStatus()).isEqualTo(Voucher.Status.ISSUED);
        assertThat(jdbc.queryForObject("select count(*) from vouchers where source_order_id = ?", Long.class, o.getId())).isEqualTo(1);
        assertThat(views.view(o, false).isCheckoutRewardable()).isFalse();
    }

    /** L4-02: bỏ sấy trước, mã đến ở lần check-out máy giặt sau đó. */
    @Test
    void skippingBeforeTheWasherCheckoutLeavesTheCodeForThatCheckout() {
        atKiosk();
        washDone();
        CheckoutService.Result r = skipped();
        assertThat(o.getStatus()).isEqualTo(Order.Status.IN_PROGRESS);
        assertThat(r.getVoucher()).isNull();
        assertThat(r.getNoRewardReason()).isNull();
        assertThat(checkout.checkout(o.getId(), true, true).getVoucher()).isNotNull();
    }

    /** Lấy đồ mà chỉ bấm trên điện thoại thì không có mã, như check-out thường. */
    @Test
    void skippingAfterAPhoneConfirmationGivesNoCode() {
        jdbc.update("update store_settings set checkout_reward_enabled = true");
        washDone();
        runs.unloadedByCustomer(o.getId());
        CheckoutService.Result r = skipped();
        assertThat(o.getStatus()).isEqualTo(Order.Status.COMPLETED);
        assertThat(r.getVoucher()).isNull();
    }

    @Test
    void aSkipThatFinishesTheOrderFollowsTheRewardProgram() {
        atKiosk();
        jdbc.update("update store_settings set checkout_reward_enabled = false");
        washDone();
        assertThat(views.view(o, false).isCheckoutRewardable()).isFalse();
        checkout.checkout(o.getId(), true, true);
        assertThat(skipped().getVoucher()).isNull();
    }

    /** L4-06: không bấm START kịp thì mọi màn nói đúng nguyên nhân và tiền lượt sấy. */
    @Test
    void aDryerLostToLatenessSaysWhyEverywhere() {
        washDone();
        for (int i = 0; i < 2; i++) { // lần đầu được giữ thêm
            dry.setActivationExpiresAt(java.time.Instant.now().minusSeconds(20));
            legs.saveAndFlush(dry);
            runs.expireActivation(dry.getId());
        }
        legs.flush();
        assertThat(dry.getStatus()).isEqualTo(OrderLeg.Status.CANCELLED);
        String note = "Lượt sấy đã bị hủy vì máy sấy G1D1 chưa được bấm START trước hạn. Tiền lượt sấy 30.000 đ không tự hoàn;"
                + " cần xem xét, bạn gửi yêu cầu hoàn tiền kèm mã đơn.";
        assertThat(views.view(o, false).getLegs().get(1).getCancelNote()).isEqualTo(note);
        assertThat(views.view(o, false).getLegs().get(0).getCancelNote()).isNull();
        assertThat(track.get(o.getId(), qr.trackToken(o.getId())).getLegs().get(1).getCancelNote()).isEqualTo(note);

        runs.unloadedByCustomer(o.getId());
        orders.flush();
        assertThat(o.getStatus()).isEqualTo(Order.Status.COMPLETED);
        String phone = users.findById(customer).get().getPhone();
        assertThatThrownBy(() -> checkIn.scan(null, null, o.getCode(), phone.substring(phone.length() - 4)))
                .hasMessageContaining(note);
    }

    @Test
    void aSkippedDryerOrAStoreFaultIsNotBlamedOnLateness() {
        washDone();
        booking.cancelDryerForStoreFault(o, dry, "Máy sấy hỏng");
        assertThat(views.view(o, false).getLegs().get(1).getCancelNote()).contains("không phải lỗi của bạn").contains("yêu cầu hoàn");
        combo2();
        skip();
        assertThat(views.view(o, false).getLegs().get(1).getCancelNote()).isNull();
    }

    private void combo2() {
        o = order(Order.Service.WASH_DRY, in(-40));
        wash = leg(o, 1, w2, OrderLeg.Status.RUNNING, -30, 25);
        wash.setStartedAt(in(-30));
        dry = leg(o, 2, machine("G1D2", com.laundry.machine.Machine.Type.DRYER, 40), OrderLeg.Status.SCHEDULED, 0, 65);
        orders.flush();
        legs.flush();
    }

    @Test
    void aDryerThatJustStartedOrAlreadyEndedIsLeftAlone() {
        washDone();
        dry.setStatus(OrderLeg.Status.RUNNING);
        dry.setStartedAt(now);
        legs.flush();
        refused("đã chạy nên không bỏ lượt sấy được nữa");
        dry.setStatus(OrderLeg.Status.CANCELLED);
        legs.flush();
        refused("Lượt sấy này đã kết thúc");
        assertThat(dry.skipped()).isFalse();
    }

    @Test
    void theWasherMustHaveRun() {
        combo(OrderLeg.Status.SCHEDULED);
        refused("Máy giặt chưa chạy");
        wash.setStatus(OrderLeg.Status.INTERRUPTED);
        wash.setStartedAt(in(-10));
        legs.flush();
        refused("Lượt giặt đang gặp sự cố");
    }

    @Test
    void onlyTheOwnerAndOnlyTheDryingLeg() {
        combo(OrderLeg.Status.RUNNING);
        assertThatThrownBy(() -> switches.skipDryer(o.getId(), 1, who)).hasMessageContaining("Chỉ bỏ được lượt sấy");
        assertThatThrownBy(() -> switches.skipDryer(o.getId(), 2, new MachineSwitchService.Requester(anotherCustomer(), null)))
                .satisfies(e -> assertThat(((BusinessException) e).code()).isEqualTo(ErrorCode.NOT_FOUND));
    }
}
