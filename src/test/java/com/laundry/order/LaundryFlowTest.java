package com.laundry.order;

import com.laundry.assisted.LaundryControllers;
import com.laundry.assisted.LaundryJob;
import com.laundry.assisted.LaundryJobRepository;
import com.laundry.assisted.LaundryPriceItem;
import com.laundry.assisted.LaundryService;
import com.laundry.assisted.LockerAllocator;
import com.laundry.assisted.LockerAssignment;
import com.laundry.assisted.LockerAssignmentRepository;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceCommandService;
import com.laundry.device.link.DeviceNotConnectedException;
import com.laundry.payment.PaymentIntent;
import com.laundry.payment.PaymentIntentRepository;
import com.laundry.payment.PaymentService;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** Giặt hộ trên PostgreSQL thật: ngăn đã mở, hủy trước khi giặt, chuyển kho, giá lúc đặt, tủ mất kết nối (UAT G8, G9, G14, G34–G38, G40, G71). */
class LaundryFlowTest extends OrderFlowTestBase {

    @Autowired
    LaundryService laundry;
    @Autowired
    LaundryJobRepository jobs;
    @Autowired
    com.laundry.assisted.LaundryMachineRunRepository machineRuns;
    @Autowired
    LockerAssignmentRepository assignments;
    @Autowired
    LockerAllocator allocator;
    @Autowired
    LaundryControllers.CustomerLaundryController customerApi;
    @Autowired
    LaundryControllers.StaffLaundryController staffApi;
    @Autowired
    PaymentService payments;
    @Autowired
    PaymentIntentRepository intents;
    @Autowired
    OrderViews views;
    @Autowired
    com.laundry.assisted.KioskPayWatch payWatch;
    @Autowired
    CheckInService checkIn;
    @Autowired
    QrCodes qr;
    @Autowired
    TrackController track;
    @Autowired
    EntityManager em;
    @Autowired
    com.laundry.issue.RefundTickets refunds;

    final UUID kiosk = UUID.randomUUID();
    UUID lockerId;

    @BeforeEach
    void lockerPricesAndStaff() {
        jdbc.update("update lockers set admin_status = 'MAINTENANCE'");
        jdbc.update("update store_settings set laundry_service_enabled = true, laundry_storage_fee_per_day = 10000,"
                + " laundry_free_storage_hours = 24, laundry_min_weight_kg = 3, laundry_express_fee_vnd = 0");
        jdbc.update("update laundry_price_items set active = false, base = false");
        jdbc.update("insert into laundry_price_items (id, code, name, category, unit_price, base) values (?, 'T-KG', 'Đồ thường', 'PER_KG', 20000, true)",
                kg);
        lockerId = UUID.randomUUID();
        jdbc.update("insert into lockers (id, code, name) values (?, 'T9', 'Tủ test')", lockerId);
        for (int no = 1; no <= 2; no++) {
            jdbc.update("insert into locker_compartments (locker_id, compartment_no) values (?, ?)", lockerId, no);
        }
        jdbc.update("insert into devices (id, device_type, public_key, key_fingerprint, link_state, locker_id)"
                + " values ('ESP-0000000000F2', 'LOCKER', 'k', 'TEST', 'BOUND', ?)", lockerId);
        when(devices.isLockerOnline(lockerId)).thenReturn(true);
        when(devices.lockerTarget(any())).thenReturn(new DeviceCommandService.Target("ESP-0000000000F2", "T9"));
        jdbc.update("insert into kiosks (id, code, name) values (?, 'K9', 'Kiosk test')", kiosk);
        Actor.User staff = new Actor.User(customer, "nv@test.local", Set.of(Role.STAFF));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(staff, null, List.of()));
    }

    final UUID kg = UUID.randomUUID();

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    /** Đơn app đã trả mức tối thiểu 60.000 đ, vé gửi đồ còn hiệu lực. */
    private Order paidOrder() {
        Order o = laundry.create(customer, false, false, null);
        PaymentIntent i = laundry.pay(customer, o.getId(), false);
        payments.onGatewayPaid(i.getPayosOrderCode(), i.getGatewayAmount(), "FT-" + i.getPayosOrderCode(), null, null, null, null);
        assertThat(o.getStatus()).isEqualTo(Order.Status.CONFIRMED);
        return o;
    }

    private LaundryJob job(Order o) {
        return jobs.findById(o.getId()).get();
    }

    private LockerAssignment ticket(Order o, LockerAssignment.Purpose purpose) {
        for (LockerAssignment a : assignments.findByOrderIdOrderByCreatedAt(o.getId())) if (a.getPurpose() == purpose) return a;
        throw new AssertionError("không có vé " + purpose);
    }

    private LaundryService.LockerScan scan(Order o, LockerAssignment.Purpose purpose) {
        return laundry.scan(kiosk, qr.lockerTicketToken(ticket(o, purpose).getId()), null, null);
    }

    private void received(Order o) {
        laundry.confirmDroppedOff(o.getId(), "Tủ không ghi nhận");
        laundry.receive(o.getId());
    }

    private LaundryJob quote(Order o, String weight) {
        return laundry.quote(o.getId(), new BigDecimal(weight), List.of(new LaundryService.QuoteItem(kg, new BigDecimal(weight))), null, null);
    }

    /** Đơn đã giặt, đồ nằm ở ngăn trả, quá hạn lưu miễn phí {@code overdueHours} giờ. */
    private Order ready(String weight, int overdueHours) {
        Order o = paidOrder();
        received(o);
        quote(o, weight);
        LaundryJob j = job(o);
        LockerAssignment a = new LockerAssignment();
        a.setOrderId(o.getId());
        a.setPurpose(LockerAssignment.Purpose.PICK_UP);
        a.setCompartmentId(ticket(o, LockerAssignment.Purpose.DROP_OFF).getCompartmentId());
        a.setTicketTokenHash(QrCodes.hash(qr.lockerTicketToken(a.getId())));
        Instant from = ticket(o, LockerAssignment.Purpose.DROP_OFF).getEndsAt().plusSeconds(2);
        a.setStartsAt(from);
        a.setValidFrom(in(-1));
        assignments.saveAndFlush(a);
        j.setStage(LaundryJob.Stage.READY);
        j.setReadyAt(now);
        j.setFreeStorageUntil(in(-60 * overdueHours));
        jobs.saveAndFlush(j);
        return o;
    }

    /** L4-05: xong sấy qua bước gấp thì máy sấy được nhả ngay, không giữ hết khung lấy đồ. */
    @Test
    void movingOnFromDryingFreesTheMachines() {
        Order o = paidOrder();
        received(o);
        quote(o, "4");
        java.util.List<UUID> held = new java.util.ArrayList<>();
        for (Object[] x : new Object[][]{{LaundryJob.Step.WASHING, w1, -60}, {LaundryJob.Step.DRYING, d1, -30}}) {
            com.laundry.machine.Machine m = (com.laundry.machine.Machine) x[1];
            com.laundry.assisted.LaundryMachineRun r = new com.laundry.assisted.LaundryMachineRun();
            r.setOrderId(o.getId());
            r.setStep((LaundryJob.Step) x[0]);
            r.setMachineId(m.getId());
            r.setReservationId(support.reserve(m.getId(), in((Integer) x[2]), in(20)).getId());
            r.setAuthorizationId(UUID.randomUUID());
            r.setCycleMinutes(30);
            r.setAuthorizedUntil(now);
            r.setStatus(com.laundry.assisted.LaundryMachineRun.Status.DONE);
            machineRuns.saveAndFlush(r);
            held.add(r.getReservationId());
        }
        LaundryJob j = job(o);
        j.setStage(LaundryJob.Stage.PROCESSING);
        j.setProcessingStep(LaundryJob.Step.DRYING);
        jobs.saveAndFlush(j);
        assertThat(reservations.findById(held.get(1)).get().isActive()).isTrue();
        laundry.progress(o.getId(), LaundryJob.Step.FOLDING);
        for (UUID id : held) assertThat(reservations.findById(id).get().isActive()).isFalse();
    }

    /** L5-16: xong giặt qua bước sấy thì máy giặt được nhả ngay; máy sấy của đơn không bị đụng tới. */
    @Test
    void movingOnFromWashingFreesTheWasher() {
        Order o = paidOrder();
        received(o);
        quote(o, "4");
        com.laundry.assisted.LaundryMachineRun r = new com.laundry.assisted.LaundryMachineRun();
        r.setOrderId(o.getId());
        r.setStep(LaundryJob.Step.WASHING);
        r.setMachineId(w1.getId());
        r.setReservationId(support.reserve(w1.getId(), in(-60), in(10)).getId());
        r.setAuthorizationId(UUID.randomUUID());
        r.setCycleMinutes(30);
        r.setAuthorizedUntil(now);
        r.setStatus(com.laundry.assisted.LaundryMachineRun.Status.DONE);
        machineRuns.saveAndFlush(r);
        LaundryJob j = job(o);
        j.setStage(LaundryJob.Stage.PROCESSING);
        j.setProcessingStep(LaundryJob.Step.WASHING);
        jobs.saveAndFlush(j);
        assertThat(reservations.findById(r.getReservationId()).get().isActive()).isTrue();
        laundry.progress(o.getId(), LaundryJob.Step.DRYING);
        assertThat(job(o).getProcessingStep()).isEqualTo(LaundryJob.Step.DRYING);
        assertThat(reservations.findById(r.getReservationId()).get().isActive()).isFalse();
    }

    private static void assertState(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String text) {
        assertThatThrownBy(call).isInstanceOf(BusinessException.class).hasMessageContaining(text)
                .satisfies(e -> assertThat(((BusinessException) e).code()).isEqualTo(ErrorCode.ORDER_STATE));
    }

    @Test
    void anOpenedCompartmentIsNeverGivenAwayWithoutAStaffCheck() {
        Order o = paidOrder();
        assertThat(scan(o, LockerAssignment.Purpose.DROP_OFF).getOutcome()).isEqualTo(LaundryService.LockerOutcome.OPENED);
        LaundryJob j = job(o);
        j.setDropOffDeadlineAt(in(-5));
        jobs.saveAndFlush(j);

        laundry.dropOffExpired(o.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.CONFIRMED);
        assertThat(ticket(o, LockerAssignment.Purpose.DROP_OFF).isActive()).isTrue();
        assertState(() -> booking.cancelByCustomer(customer, o.getId()), "Ngăn tủ đã mở");
        assertState(() -> booking.cancelByStaff(o.getId(), false, "Khách đổi ý"), "xác nhận đã trả hết đồ");

        booking.cancelByStaff(o.getId(), false, "Ngăn trống, khách đổi ý", true);
        assertThat(o.getStatus()).isEqualTo(Order.Status.CANCELLED);
        assertThat(ticket(o, LockerAssignment.Purpose.DROP_OFF).isActive()).isFalse();
    }

    @Test
    void anUntouchedCompartmentStillExpiresAndCanBeCancelledByTheCustomer() {
        Order late = paidOrder();
        LaundryJob j = job(late);
        j.setDropOffDeadlineAt(in(-5));
        jobs.saveAndFlush(j);
        laundry.dropOffExpired(late.getId());
        assertThat(late.getStatus()).isEqualTo(Order.Status.NO_SHOW);

        Order o = paidOrder();
        booking.cancelByCustomer(customer, o.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.CANCELLED);
    }

    @Test
    void clothesThatCannotBeWashedAreReturnedAndTheOrderCloses() {
        Order o = paidOrder();
        received(o);
        quote(o, "4");
        assertState(() -> booking.cancelByStaff(o.getId(), true, "Đồ không giặt được"), "xác nhận đã trả hết đồ");
        booking.cancelByStaff(o.getId(), true, "Đồ không giặt được", true);
        assertThat(o.getStatus()).isEqualTo(Order.Status.CANCELLED);
        assertThat(o.getCancellationKind()).isEqualTo(Order.CancellationKind.STORE_FAULT);
        assertThat(violation(o)).isFalse();
    }

    /** Khách kiosk đưa mã đơn hoặc vé tủ của đơn đã hủy vì lỗi cửa hàng: thấy mã phiếu và điền được tài khoản nhận tiền. */
    @Test
    void aClosedKioskOrderTellsTheGuestAboutTheRefund() {
        Order o = paidOrder();
        o.setChannel(Order.Channel.KIOSK);
        o.setCustomerId(null);
        o.setKioskId(kiosk);
        o.setGuestPhone("+84901234567");
        orders.saveAndFlush(o);
        String ticket = qr.lockerTicketToken(ticket(o, LockerAssignment.Purpose.DROP_OFF).getId());
        booking.cancelByStaff(o.getId(), true, "Máy giặt hỏng");

        com.laundry.issue.RefundTickets.RefundView refund = refunds.view(o.getId());
        assertThat(refund.isPayoutEditable()).isTrue();
        for (LaundryService.LockerScan r : List.of(laundry.scan(kiosk, null, o.getCode(), "4567"), laundry.scan(kiosk, ticket, null, null))) {
            assertThat(r.getOutcome()).isEqualTo(LaundryService.LockerOutcome.USED);
            assertThat(r.getMessage()).startsWith("Đơn " + o.getCode() + " đã bị huỷ")
                    .contains("mã phiếu " + refund.getRequest().getReference());
        }
    }

    @Test
    void anOrderBeingWashedCannotBeCancelled() {
        Order o = paidOrder();
        received(o);
        quote(o, "4");
        LaundryJob j = job(o);
        j.setStage(LaundryJob.Stage.PROCESSING);
        jobs.saveAndFlush(j);
        assertState(() -> booking.cancelByStaff(o.getId(), true, "Đồ không giặt được", true), "bước giặt");
    }

    @Test
    void theOrderKeepsThePricesOfTheBooking() {
        Order o = paidOrder();
        received(o);
        jdbc.update("update laundry_price_items set unit_price = 50000, name = 'Giá mới' where id = ?", kg);
        jdbc.update("update store_settings set laundry_storage_fee_per_day = 99000");
        em.clear();
        UUID added = UUID.randomUUID();
        jdbc.update("insert into laundry_price_items (id, code, name, category, unit_price) values (?, 'T-NEW', 'Mục mới', 'SPECIAL_ITEM', 5000)", added);
        List<LaundryPriceItem> prices = laundry.pricesOf(o.getId());
        assertThat(prices).hasSize(1);
        assertThat(prices.get(0).getUnitPrice()).isEqualTo(20_000);
        assertThat(quote(o, "4").getQuotedAmount()).isEqualTo(80_000);
        assertThatThrownBy(() -> laundry.quote(o.getId(), null, List.of(new LaundryService.QuoteItem(added, BigDecimal.ONE)), null, null))
                .hasMessageContaining("bảng giá lúc đặt");
        assertThat(job(o).getStorageFeePerDay()).isEqualTo(10_000);
    }

    @Test
    void correctingAQuoteCancelsTheOldBillAndKeepsTheLineOrder() {
        Order o = paidOrder();
        received(o);
        quote(o, "7");
        PaymentIntent old = laundry.pay(customer, o.getId(), false);
        assertThat(old.getAmount()).isEqualTo(80_000);
        assertThat(laundry.pay(customer, o.getId(), false).getId()).as("dùng lại phiếu còn hạn").isEqualTo(old.getId());

        laundry.quote(o.getId(), new BigDecimal("4"), List.of(new LaundryService.QuoteItem(kg, new BigDecimal("1")),
                new LaundryService.QuoteItem(kg, new BigDecimal("3"))), List.of("Áo da"), null);
        assertThat(intents.findById(old.getId()).get().getStatus()).isEqualTo(PaymentIntent.Status.CANCELLED);
        assertThat(jdbc.queryForList("select quantity::int from laundry_job_items where order_id = ? order by created_at, id",
                Integer.class, o.getId())).containsExactly(1, 3, 1);
        assertThat(laundry.pay(customer, o.getId(), false).getAmount()).isEqualTo(20_000);
    }

    @Test
    void unclaimedClothesFreeTheLockerAndStopTheFee() {
        Order early = ready("4", -5);
        assertState(() -> laundry.markUnclaimed(early.getId(), "Khách không tới"), "lưu miễn phí");

        Order o = ready("4", 30);
        laundry.markUnclaimed(o.getId(), "Khách không tới");
        LaundryJob j = job(o);
        assertThat(j.getStage()).isEqualTo(LaundryJob.Stage.UNCLAIMED);
        assertThat(j.getStorageFeeAmount()).isEqualTo(20_000);
        assertThat(ticket(o, LockerAssignment.Purpose.PICK_UP).isActive()).isFalse();
        assertThat(o.getStatus()).isEqualTo(Order.Status.IN_PROGRESS);

        j.setFreeStorageUntil(in(-60 * 24 * 10));
        jobs.saveAndFlush(j);
        laundry.chargeStorage(o.getId());
        assertThat(j.getStorageFeeAmount()).as("phí đã dừng").isEqualTo(20_000);
        LaundryService.LockerScan owing = scan(o, LockerAssignment.Purpose.PICK_UP);
        assertThat(owing.getOutcome()).isEqualTo(LaundryService.LockerOutcome.PAYMENT_REQUIRED);
        assertThat(owing.getPayment().getAmount()).isEqualTo(40_000);

        TrackController.TrackView followed = track.get(o.getId(), qr.trackToken(o.getId()));
        // Đơn ở kiosk không gắn tài khoản: trang theo dõi phải biết để nói đúng cách liên hệ (HT5-10).
        assertThat(followed.isGuest()).isEqualTo(o.getCustomerId() == null);
        assertThat(followed.getLaundry().getStorageFeeAmount()).isEqualTo(20_000);
        assertThat(followed.getQuotedAmount()).isEqualTo(80_000);
        assertThat(followed.getRemainingAmount()).isEqualTo(40_000);
        assertState(() -> laundry.confirmPickedUp(o.getId(), "Giao tại quầy"), "chưa trả đủ");
        PaymentIntent i = laundry.pay(customer, o.getId(), false);
        assertThat(i.getAmount()).isEqualTo(40_000);
        payments.onGatewayPaid(i.getPayosOrderCode(), 40_000, "FT-" + i.getPayosOrderCode(), null, null, null, null);
        assertThat(scan(o, LockerAssignment.Purpose.PICK_UP).getMessage()).isEqualTo("Đồ đã chuyển ra kho, mời gặp nhân viên");
        laundry.confirmPickedUp(o.getId(), "Giao tại quầy");
        assertThat(o.getStatus()).isEqualTo(Order.Status.COMPLETED);
    }

    private long opened(Order o) {
        orders.flush();
        return jdbc.queryForObject("select count(*) from order_events where order_id = ? and event_type = 'LOCKER_OPENED'", Long.class, o.getId());
    }

    /** Khách quét vé nhận đồ ở kiosk khi còn nợ; phiếu thu mang mã kiosk như khi kiosk gọi API. */
    private PaymentIntent billAtKiosk(Order o) {
        PaymentIntent i = scan(o, LockerAssignment.Purpose.PICK_UP).getPayment();
        i.setKioskId(kiosk);
        intents.saveAndFlush(i);
        return i;
    }

    private void money(PaymentIntent i) {
        payments.onGatewayPaid(i.getPayosOrderCode(), i.getGatewayAmount(), "FT-" + i.getPayosOrderCode(), null, null, null, null);
    }

    /** HT4-21: khách bấm "Để sau" ở kiosk rồi trả trên điện thoại (web khách hiện lại chính phiếu kiosk đang chờ). */
    @Test
    void payingLaterOnThePhoneDoesNotOpenTheLocker() {
        Order o = ready("4", -5);
        long before = opened(o);
        PaymentIntent atKiosk = billAtKiosk(o);
        laundry.leftPayScreen(kiosk, atKiosk.getId());
        PaymentIntent shown = views.view(o, true).getPendingPayment() == null ? laundry.pay(customer, o.getId(), false)
                : intents.findById(views.view(o, true).getPendingPayment().getId()).get();
        money(shown);
        assertThat(o.fullyPaid()).isTrue();
        assertThat(opened(o)).isEqualTo(before);
    }

    /** Còn đứng ở kiosk thì tiền về là ngăn mở như trước; kiosk khác hoặc phiếu của app thì không hủy được. */
    @Test
    void payingAtTheKioskStillOpensTheLocker() {
        Order o = ready("4", -5);
        PaymentIntent atKiosk = billAtKiosk(o);
        laundry.leftPayScreen(UUID.randomUUID(), atKiosk.getId());
        assertThat(atKiosk.getStatus()).isEqualTo(PaymentIntent.Status.PENDING);
        long before = opened(o);
        money(atKiosk);
        assertThat(opened(o)).isEqualTo(before + 1);
    }

    /** Kiosk tắt màn mà không kịp báo: không còn ai chờ thì ngăn cũng không tự mở. */
    @Test
    void aKioskThatStoppedAskingNoLongerOpensTheLocker() {
        Order o = ready("4", -5);
        PaymentIntent atKiosk = billAtKiosk(o);
        payWatch.left(o.getId());
        long before = opened(o);
        money(atKiosk);
        assertThat(o.fullyPaid()).isTrue();
        assertThat(opened(o)).isEqualTo(before);
    }

    /** HT4-23: khách bỏ đi khỏi màn trả tiền thì nhân viên chuyển đồ ra kho được ngay. */
    @Test
    void leavingThePayScreenLetsStaffMoveTheClothes() {
        Order o = ready("4", 30);
        PaymentIntent atKiosk = billAtKiosk(o);
        laundry.leftPayScreen(kiosk, atKiosk.getId());
        laundry.markUnclaimed(o.getId(), "Khách không tới");
        assertThat(job(o).getStage()).isEqualTo(LaundryJob.Stage.UNCLAIMED);
    }

    /** HT4-23: khách còn nợ vẫn mở được ngăn để lấy đồ ra kho; đơn không đổi bước. */
    @Test
    void staffOpenTheCompartmentToMoveOverdueClothes() {
        Order early = ready("4", -5);
        assertState(() -> laundry.openForStorage(early.getId()), "lưu miễn phí");

        Order o = ready("4", 30);
        assertThat(o.fullyPaid()).isFalse();
        long before = opened(o);
        assertThat(staffApi.openForStorage(o.getId()).getCompartment())
                .isEqualTo(allocator.place(ticket(o, LockerAssignment.Purpose.PICK_UP).getCompartmentId()).label());
        assertThat(opened(o)).isEqualTo(before + 1);
        assertThat(job(o).getStage()).isEqualTo(LaundryJob.Stage.READY);
    }

    @Test
    void theStorageFeeWaitsWhileTheCustomerIsPaying() {
        Order o = ready("4", 30);
        PaymentIntent i = laundry.pay(customer, o.getId(), false);
        laundry.chargeStorage(o.getId());
        assertThat(job(o).getStorageFeeAmount()).isZero();
        i.setExpiresAt(Instant.now().minusSeconds(1));
        intents.flush();
        laundry.chargeStorage(o.getId());
        assertThat(job(o).getStorageFeeAmount()).isEqualTo(20_000);
    }

    @Test
    void aKioskOrderIsNotAttachedToTheAccountWithTheSamePhone() {
        String phone = users.findById(customer).get().getPhone();
        LaundryService.KioskBooking b = laundry.createAtKiosk(kiosk, phone, false, false, null);
        assertThat(b.getOrder().getCustomerId()).isNull();
        assertThat(b.getOrder().getGuestPhone()).isEqualTo(phone);
    }

    @Test
    void noMoneyIsTakenWhileTheLockerIsOffline() {
        when(devices.isLockerOnline(lockerId)).thenReturn(false);
        assertThatThrownBy(() -> laundry.createAtKiosk(kiosk, "0901234567", false, false, null))
                .hasMessage("Tủ đang mất kết nối, mời gặp nhân viên");
        assertThat(allocator.freeCount()).isZero();
        assertThat(allocator.anyLockerOnline()).isFalse();
        assertThatThrownBy(() -> laundry.create(customer, false, false, null)).isInstanceOf(BusinessException.class);
    }

    /** Tủ thứ hai với {@code compartments} ngăn, đang kết nối. */
    private UUID secondLocker(int compartments) {
        UUID id = UUID.randomUUID();
        jdbc.update("insert into lockers (id, code, name) values (?, 'T99', 'Tủ test 2')", id);
        for (int no = 1; no <= compartments; no++) {
            jdbc.update("insert into locker_compartments (locker_id, compartment_no) values (?, ?)", id, no);
        }
        jdbc.update("insert into devices (id, device_type, public_key, key_fingerprint, link_state, locker_id)"
                + " values ('ESP-0000000000F3', 'LOCKER', 'k', 'TEST', 'BOUND', ?)", id);
        when(devices.isLockerOnline(id)).thenReturn(true);
        return id;
    }

    private String compartment(Order o) {
        return allocator.place(ticket(o, LockerAssignment.Purpose.DROP_OFF).getCompartmentId()).label();
    }

    private void deadlinePassed(Order o) {
        LaundryJob j = job(o);
        j.setDropOffDeadlineAt(in(-5));
        jobs.saveAndFlush(j);
        laundry.dropOffExpired(o.getId());
    }

    private List<String> attention(Order o) {
        List<String> messages = new java.util.ArrayList<>();
        for (LaundryControllers.StaffLaundryController.AttentionItem i : staffApi.attention()) {
            if (i.getOrderId().equals(o.getId())) messages.add(i.getProblem());
        }
        return messages;
    }

    private List<UUID> listed(String q, LaundryJob.Stage... stages) {
        return staffApi.list(List.of(stages), q, 0, 100).getItems().stream()
                .map(v -> v.getOrder().getId()).toList();
    }

    /** VC-18, VN-03: tìm đơn giặt hộ theo mã đơn, số điện thoại tài khoản hoặc số khách nhập ở kiosk. */
    @Test
    void staffFindALaundryJobByCodeOrPhone() {
        jdbc.update("update users set phone = '+84905550417' where id = ?", customer);
        em.clear();
        Order app = paidOrder();
        Order walkIn = paidOrder();
        walkIn.setChannel(Order.Channel.KIOSK);
        walkIn.setCustomerId(null);
        walkIn.setGuestPhone("+84906660428");
        orders.saveAndFlush(walkIn);

        assertThat(listed(app.getCode().toLowerCase())).containsExactly(app.getId());
        assertThat(listed("0905 550 417")).containsExactly(app.getId());
        assertThat(listed("0417")).contains(app.getId()).doesNotContain(walkIn.getId());
        assertThat(listed("0428")).contains(walkIn.getId()).doesNotContain(app.getId());
        assertThat(listed("6660")).as("4 chữ số chỉ khớp đuôi số").doesNotContain(walkIn.getId());
        assertThat(listed("417")).doesNotContain(app.getId());
        assertThat(listed(app.getCode(), job(app).getStage())).containsExactly(app.getId());
        assertThat(listed(app.getCode(), LaundryJob.Stage.READY)).isEmpty();
        assertThat(listed(" ")).contains(app.getId(), walkIn.getId());
    }

    /** VC-18: việc cần xử lý có tên và số điện thoại để nhân viên gọi khách. */
    @Test
    void attentionItemsCarryTheCustomer() {
        jdbc.update("update users set phone = '+84905550417', full_name = 'Lan Giặt Hộ' where id = ?", customer);
        em.clear();
        Order o = paidOrder();
        LaundryJob j = job(o);
        j.setStage(LaundryJob.Stage.PROCESSING);
        j.setDueAt(in(-30));
        jobs.saveAndFlush(j);
        assertThat(staffApi.attention()).filteredOn(i -> i.getOrderId().equals(o.getId())).singleElement().satisfies(i -> {
            assertThat(i.getCode()).isEqualTo(o.getCode());
            assertThat(i.getCustomer().getName()).isEqualTo("Lan Giặt Hộ");
            assertThat(i.getCustomer().getPhone()).isEqualTo("+84905550417");
        });
    }

    @Test
    void aPreBookedDropOffIsRefused() {
        assertThatThrownBy(() -> customerApi.create(new LaundryControllers.CustomerLaundryController.CreateBody(in(120), false, false, null)))
                .hasMessageContaining("không còn nhận hẹn giờ")
                .satisfies(e -> assertThat(((BusinessException) e).code()).isEqualTo(ErrorCode.VALIDATION_FAILED));
        assertThat(allocator.freeCount()).isEqualTo(2);

        Order o = laundry.create(customer, false, false, null);
        assertThat(job(o).getDropOffDeadlineAt()).isEqualTo(o.getScheduledStartAt().plusSeconds(
                60L * jdbc.queryForObject("select laundry_drop_off_window_minutes from store_settings", Integer.class)));
    }

    @Test
    void onlyCompartmentsThatOpenNowCanBeBooked() {
        when(devices.isLockerOnline(lockerId)).thenReturn(false);
        UUID second = secondLocker(1);
        assertThat(allocator.freeCount()).isEqualTo(1);
        Order o = paidOrder();
        assertThat(compartment(o)).isEqualTo("T99-1");

        assertThat(allocator.freeCount()).isZero();
        assertThat(allocator.anyLockerOnline()).isTrue();
        assertThatThrownBy(() -> laundry.create(customer, false, false, null))
                .as("tủ khác mất kết nối, tủ đang kết nối đã đầy").hasMessageContaining("hết ngăn trống");

        received(o);
        assertThat(allocator.freeCount()).as("nhân viên lấy đồ ra thì ngăn nhả").isEqualTo(1);
        assertThat(compartment(paidOrder())).as("khách sau đặt được đúng ngăn đó").isEqualTo("T99-1");
        when(devices.isLockerOnline(second)).thenReturn(false);
    }

    @Test
    void theTicketMovesToAnotherLockerWhenItsOwnGoesOffline() {
        Order o = paidOrder();
        assertThat(compartment(o)).isEqualTo("T9-1");
        String token = qr.lockerTicketToken(ticket(o, LockerAssignment.Purpose.DROP_OFF).getId());
        when(devices.isLockerOnline(lockerId)).thenReturn(false);
        secondLocker(1);

        LaundryService.LockerScan s = laundry.scan(kiosk, token, null, null);
        assertThat(s.getOutcome()).isEqualTo(LaundryService.LockerOutcome.OPENED);
        assertThat(s.getCompartment()).isEqualTo("T99-1");
        assertThat(s.getMessage()).contains("T99-1");
        assertThat(compartment(o)).isEqualTo("T99-1");
        assertThat(allocator.freeCount()).isZero();
        assertThat(jdbc.queryForObject("select count(*) from order_events where order_id = ? and event_type = 'LOCKER_COMPARTMENT_CHANGED'",
                Integer.class, o.getId())).isEqualTo(1);

        // Đã mở ngăn (có thể đã có đồ): không chuyển phiếu đi nữa dù tủ rớt.
        when(devices.isLockerOnline(any())).thenReturn(false);
        when(devices.isLockerOnline(lockerId)).thenReturn(true);
        laundry.scan(kiosk, token, null, null);
        assertThat(compartment(o)).isEqualTo("T99-1");
    }

    /** KT-11: ngăn nhân viên vừa ngừng dùng không cấp cho đơn mới; vé đã cấp mà chưa mở ngăn thì tự đổi khi quét. */
    @Test
    void aBrokenCompartmentIsNotGivenAndItsUnopenedTicketMoves() {
        Order o = paidOrder();
        assertThat(compartment(o)).isEqualTo("T9-1");
        jdbc.update("update locker_compartments set admin_status = 'OUT_OF_SERVICE' where locker_id = ? and compartment_no = 1", lockerId);

        LaundryService.LockerScan s = scan(o, LockerAssignment.Purpose.DROP_OFF);
        assertThat(s.getOutcome()).isEqualTo(LaundryService.LockerOutcome.OPENED);
        assertThat(s.getCompartment()).isEqualTo("T9-2");
        assertThat(allocator.freeCount()).as("ngăn 1 trống nhưng đang ngừng dùng").isZero();
        assertThatThrownBy(() -> laundry.create(customer, false, false, null)).hasMessageContaining("hết ngăn trống");
    }

    /** KT-11: tủ bảo trì mà không còn ngăn nào để đổi thì không mở ngăn hỏng, mời gặp nhân viên. */
    @Test
    void aTicketInALockerUnderMaintenanceIsNotOpenedWhenNothingIsFree() {
        Order o = paidOrder();
        jdbc.update("update lockers set admin_status = 'MAINTENANCE' where id = ?", lockerId);
        LaundryService.LockerScan s = scan(o, LockerAssignment.Purpose.DROP_OFF);
        assertThat(s.getOutcome()).isEqualTo(LaundryService.LockerOutcome.LOCKER_PROBLEM);
        assertThat(s.getMessage()).contains("T9-1 đang ngừng dùng");
        assertThat(ticket(o, LockerAssignment.Purpose.DROP_OFF).getOpenCount()).isZero();
    }

    @Test
    void aCustomerStoppedByALockerFaultIsNotANoShow() {
        Order o = paidOrder();
        when(devices.isLockerOnline(lockerId)).thenReturn(false);
        when(devices.send(any(), any())).thenThrow(new DeviceNotConnectedException("Tủ đang mất kết nối"));
        assertThat(attention(o)).isEmpty();
        for (int i = 0; i < 2; i++) {
            assertThat(scan(o, LockerAssignment.Purpose.DROP_OFF).getOutcome()).isEqualTo(LaundryService.LockerOutcome.LOCKER_PROBLEM);
        }
        assertThat(jdbc.queryForObject("select count(*) from order_events where order_id = ? and event_type = 'LOCKER_OPEN_FAILED'",
                Integer.class, o.getId())).as("thử lại nhiều lần chỉ ghi một lần").isEqualTo(1);
        assertThat(attention(o)).singleElement().asString().contains("tủ không mở được");

        deadlinePassed(o);
        assertThat(o.getStatus()).isEqualTo(Order.Status.CONFIRMED);
        assertThat(ticket(o, LockerAssignment.Purpose.DROP_OFF).isActive()).isTrue();

        booking.cancelByStaff(o.getId(), true, "Tủ mất kết nối", false);
        assertThat(o.getStatus()).isEqualTo(Order.Status.CANCELLED);
        assertThat(ticket(o, LockerAssignment.Purpose.DROP_OFF).isActive()).isFalse();
        assertThat(attention(o)).isEmpty();
    }

    // ---------------------------------------------------------------- khách tự mở ngăn trên app / web

    private void signInAsCustomer() {
        Actor.User me = new Actor.User(customer, "khach@test.local", Set.of(Role.CUSTOMER));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(me, null, List.of()));
    }

    /** Lần mở gần nhất đã qua {@code seconds} giây. */
    private void openedAgo(Order o, LockerAssignment.Purpose purpose, int seconds) {
        LockerAssignment a = ticket(o, purpose);
        a.setLastOpenedAt(a.getLastOpenedAt().minusSeconds(seconds));
        assignments.saveAndFlush(a);
    }

    private static void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, ErrorCode code) {
        assertThatThrownBy(call).isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).code()).isEqualTo(code));
    }

    private static LaundryControllers.CustomerLaundryController.LockerConfirmBody done(LockerAssignment.Purpose purpose) {
        return new LaundryControllers.CustomerLaundryController.LockerConfirmBody(purpose);
    }

    @Test
    void theOwnerOpensTheDropOffCompartmentAndConfirmsWithoutTheKiosk() {
        Order o = paidOrder();
        signInAsCustomer();
        assertState(() -> customerApi.confirmLocker(o.getId(), done(LockerAssignment.Purpose.DROP_OFF)), "chưa được mở gần đây");

        LaundryControllers.CustomerLaundryController.LockerOpenView v = customerApi.openLocker(o.getId());
        assertThat(v.getOutcome()).isEqualTo(LaundryService.LockerOutcome.OPENED);
        assertThat(v.getCompartment()).isEqualTo("T9-1");
        assertThat(v.getPurpose()).isEqualTo(LockerAssignment.Purpose.DROP_OFF);
        assertThat(jdbc.queryForObject("select actor_type || ' ' || actor_id || ' ' || (data->>'via') from order_events where order_id = ? and event_type = 'LOCKER_OPENED'",
                String.class, o.getId())).as("lịch sử ghi ai đã mở").isEqualTo("USER " + customer + " APP");

        // Bấm đúp không gửi lệnh thứ hai; chờ một chút thì mở lại được.
        assertCode(() -> customerApi.openLocker(o.getId()), ErrorCode.TOO_MANY_REQUESTS);
        assertThat(ticket(o, LockerAssignment.Purpose.DROP_OFF).getOpenCount()).isEqualTo(1);
        openedAgo(o, LockerAssignment.Purpose.DROP_OFF, 10);
        customerApi.openLocker(o.getId());
        assertThat(ticket(o, LockerAssignment.Purpose.DROP_OFF).getOpenCount()).isEqualTo(2);

        customerApi.confirmLocker(o.getId(), done(LockerAssignment.Purpose.DROP_OFF));
        assertThat(job(o).getStage()).isEqualTo(LaundryJob.Stage.DROPPED_OFF);
        customerApi.confirmLocker(o.getId(), done(LockerAssignment.Purpose.DROP_OFF));
        assertThat(job(o).getStage()).isEqualTo(LaundryJob.Stage.DROPPED_OFF);
    }

    /** TG-10: giặt hộ trên app cũng chỉ một đơn chờ thanh toán; đơn gửi tại kiosk không bị chặn. */
    @Test
    void aSecondUnpaidLaundryHoldIsRefusedOnTheAppOnly() {
        Order first = laundry.create(customer, false, false, null);
        assertCode(() -> laundry.create(customer, false, false, null), ErrorCode.HOLD_PENDING);
        booking.cancelByCustomer(customer, first.getId());
        assertThat(laundry.create(customer, false, false, null).getStatus()).isEqualTo(Order.Status.HOLD);
        assertThat(laundry.createAtKiosk(kiosk, "0901234567", false, false, null).getOrder().getStatus()).isEqualTo(Order.Status.HOLD);
    }

    @Test
    void onlyTheOwnerOpensTheCompartment() {
        Order o = paidOrder();
        UUID stranger = UUID.randomUUID();
        assertCode(() -> laundry.openByCustomer(stranger, o.getId()), ErrorCode.NOT_FOUND);
        assertCode(() -> laundry.confirmByCustomer(stranger, o.getId(), LockerAssignment.Purpose.DROP_OFF), ErrorCode.NOT_FOUND);
        assertThat(ticket(o, LockerAssignment.Purpose.DROP_OFF).getOpenCount()).isZero();

        Order unpaid = laundry.create(customer, false, false, null);
        assertState(() -> laundry.openByCustomer(customer, unpaid.getId()), "chưa thanh toán");
    }

    @Test
    void theAppFollowsTheSameLimitsAsTheKiosk() {
        Order late = paidOrder();
        LockerAssignment a = ticket(late, LockerAssignment.Purpose.DROP_OFF);
        a.setValidFrom(in(-60));
        a.setValidUntil(in(-5));
        assignments.saveAndFlush(a);
        assertThat(laundry.openByCustomer(customer, late.getId()).getOutcome()).isEqualTo(LaundryService.LockerOutcome.EXPIRED);

        Order washing = paidOrder();
        received(washing);
        assertState(() -> laundry.openByCustomer(customer, washing.getId()), "đang ở cửa hàng");

        when(devices.send(any(), any())).thenThrow(new DeviceNotConnectedException("Tủ đang mất kết nối"));
        Order offline = paidOrder();
        assertThat(laundry.openByCustomer(customer, offline.getId()).getOutcome()).isEqualTo(LaundryService.LockerOutcome.LOCKER_PROBLEM);
        assertState(() -> laundry.confirmByCustomer(customer, offline.getId(), LockerAssignment.Purpose.DROP_OFF), "chưa được mở gần đây");
    }

    @Test
    void theOwnerPaysBeforeTakingTheCleanClothes() {
        Order o = ready("4", -10);
        LaundryService.LockerScan unpaid = laundry.openByCustomer(customer, o.getId());
        assertThat(unpaid.getOutcome()).isEqualTo(LaundryService.LockerOutcome.PAYMENT_REQUIRED);
        assertThat(unpaid.getPayment()).as("khách trả ở trang đơn, không tự tạo phiếu thu").isNull();
        assertThat(ticket(o, LockerAssignment.Purpose.PICK_UP).getOpenCount()).isZero();

        o.setPaidAmount(o.getTotalAmount());
        orders.saveAndFlush(o);
        assertThat(laundry.openByCustomer(customer, o.getId()).getOutcome()).isEqualTo(LaundryService.LockerOutcome.OPENED);
        laundry.confirmByCustomer(customer, o.getId(), LockerAssignment.Purpose.PICK_UP);
        assertThat(o.getStatus()).isEqualTo(Order.Status.COMPLETED);
        assertThat(ticket(o, LockerAssignment.Purpose.PICK_UP).isActive()).isFalse();
        // Bấm lại sau khi đã ghi nhận: không báo lỗi.
        assertThat(laundry.confirmByCustomer(customer, o.getId(), LockerAssignment.Purpose.PICK_UP).getStatus())
                .isEqualTo(Order.Status.COMPLETED);
    }

    /** Nhân viên vừa mở ngăn để cất đồ: khách chưa tới thì chưa xác nhận đã lấy được. */
    @Test
    void theStaffOpeningToPutTheClothesInDoesNotCountAsTheCustomers() {
        Order o = ready("4", -10);
        o.setPaidAmount(o.getTotalAmount());
        orders.saveAndFlush(o);
        LockerAssignment a = ticket(o, LockerAssignment.Purpose.PICK_UP);
        a.setOpenCount(1);
        a.setLastOpenedAt(in(-2));
        a.setLastClosedAt(in(-1));
        assignments.saveAndFlush(a);
        assertState(() -> laundry.confirmByCustomer(customer, o.getId(), LockerAssignment.Purpose.PICK_UP), "chưa được mở gần đây");
        assertThat(ticket(o, LockerAssignment.Purpose.PICK_UP).isActive()).isTrue();
    }

    @Test
    void aWorkingDoorSensorKeepsTheCompartmentUntilTheDoorWasOpened() {
        Order o = ready("4", -10);
        o.setPaidAmount(o.getTotalAmount());
        orders.saveAndFlush(o);
        LockerAssignment a = ticket(o, LockerAssignment.Purpose.PICK_UP);
        // Nhân viên cất đồ: công tắc cửa đã báo mở rồi đóng.
        a.setLastClosedAt(in(-30));
        assignments.saveAndFlush(a);
        laundry.openByCustomer(customer, o.getId());
        assertState(() -> laundry.confirmByCustomer(customer, o.getId(), LockerAssignment.Purpose.PICK_UP), "đóng chặt cửa");
        assertThat(ticket(o, LockerAssignment.Purpose.PICK_UP).isActive()).isTrue();
        // Ở kiosk khách đang đứng trước tủ: vẫn tin lời khách như trước.
        laundry.confirmAtKiosk(o.getId(), LockerAssignment.Purpose.PICK_UP);
        assertThat(o.getStatus()).isEqualTo(Order.Status.COMPLETED);
    }

    @Test
    void remindingAGuestTellsStaffToCall() {
        Order o = ready("4", 30);
        o.setChannel(Order.Channel.KIOSK);
        o.setKioskId(kiosk);
        o.setCustomerId(null);
        o.setGuestPhone("+84901234567");
        orders.saveAndFlush(o);
        assertState(() -> laundry.remindPickUp(o.getId()), "hãy gọi +84901234567");
    }

    // ---------------------------------------------------------------- test mù vòng 2, lô 3

    @Autowired
    com.laundry.locker.LockerAdminController lockerApi;

    @Autowired
    OrderEventLog eventLog;

    private List<String> told(Order o, String type) {
        em.flush();
        return jdbc.queryForList("select distinct payload->>'title' from notifications where type = ? and dedupe_key like ?",
                String.class, type, "%" + o.getId() + "%");
    }

    /** HT4-10: lúc đặt chỉ báo sắp có đồ, lúc đồ vào tủ mới báo nhân viên ra lấy. */
    @Test
    void staffAreToldWhenTheClothesAreInTheLocker() {
        jdbc.update("insert into user_roles (user_id, role) values (?, 'STAFF') on conflict do nothing", anotherCustomer());
        Order o = paidOrder();
        assertThat(told(o, "LAUNDRY_ORDER_NEW")).containsExactly("Khách đã đặt giặt hộ " + o.getCode() + ", chưa gửi đồ");
        assertThat(told(o, "LAUNDRY_IN_LOCKER_STORE")).isEmpty();
        laundry.confirmDroppedOff(o.getId(), "Tủ không ghi nhận");
        assertThat(told(o, "LAUNDRY_IN_LOCKER_STORE")).hasSize(1).first().asString()
                .startsWith("Khách đã gửi đồ đơn " + o.getCode() + " vào ngăn T9-");
    }

    /** VN-01: bấm tin mở đúng đơn giặt hộ. */
    @Test
    void theStaffNoticesOpenTheirOwnLaundryOrder() {
        jdbc.update("insert into user_roles (user_id, role) values (?, 'STAFF') on conflict do nothing", anotherCustomer());
        Order o = paidOrder();
        laundry.confirmDroppedOff(o.getId(), "Tủ không ghi nhận");
        em.flush();
        assertThat(jdbc.queryForList("select distinct payload->>'link' from notifications where dedupe_key like ?"
                + " and type in ('LAUNDRY_ORDER_NEW', 'LAUNDRY_IN_LOCKER_STORE')", String.class, "%" + o.getId() + "%"))
                .containsExactly("/service-jobs?order=" + o.getId());
    }

    /** HT4-14: mã 6 số ai cầm cũng mở được, nên chủ đơn được báo khi đồ rời tủ. */
    @Test
    void theOwnerIsToldWhenTheClothesLeaveTheLocker() {
        Order o = ready("4", -10);
        o.setPaidAmount(o.getTotalAmount());
        orders.saveAndFlush(o);
        assertThat(told(o, "LAUNDRY_PICKED_UP")).isEmpty();
        laundry.confirmPickedUp(o.getId(), "Tủ không báo đóng cửa");
        assertThat(told(o, "LAUNDRY_PICKED_UP")).containsExactly("Đồ đã được lấy khỏi tủ");
    }

    @Test
    void clothesHandedOverFromTheStoreroomNeedNoLockerNotice() {
        Order o = ready("4", 30);
        laundry.markUnclaimed(o.getId(), "Quá hạn, đã cất vào kho");
        o.setPaidAmount(o.getTotalAmount());
        orders.saveAndFlush(o);
        laundry.confirmPickedUp(o.getId(), "Khách nhận tại quầy");
        assertThat(told(o, "LAUNDRY_PICKED_UP")).isEmpty();
    }

    /** HT4-08: không chặn, nhưng diễn biến ghi ai làm thay ai; khách không thấy dòng này. */
    @Test
    void workingOnAColleaguesOrderIsWrittenDown() {
        Order o = paidOrder();
        laundry.confirmDroppedOff(o.getId(), "Tủ không ghi nhận");
        staffApi.accept(o.getId());
        staffApi.receive(o.getId());
        assertThat(standIns(o)).isZero();

        Actor.User colleague = new Actor.User(anotherCustomer(), "nv2@test.local", Set.of(Role.STAFF));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(colleague, null, List.of()));
        LaundryControllers.StaffLaundryController.QuoteBody body = new LaundryControllers.StaffLaundryController.QuoteBody(
                new BigDecimal("4"), List.of(new LaundryControllers.StaffLaundryController.QuoteItemBody(kg, new BigDecimal("4"))),
                null, null, null);
        staffApi.quote(o.getId(), body);
        staffApi.quote(o.getId(), body);
        assertThat(standIns(o)).isEqualTo(1);
        assertThat(job(o).getAcceptedBy()).isEqualTo(customer);
        assertThat(eventLog.history(o.getId(), true).toString()).contains("LAUNDRY_STAND_IN");
        assertThat(eventLog.history(o.getId(), false).toString()).doesNotContain("LAUNDRY_STAND_IN");
    }

    private int standIns(Order o) {
        em.flush();
        return jdbc.queryForObject("select count(*) from order_events where order_id = ? and event_type = 'LAUNDRY_STAND_IN'"
                + " and data->>'handler' is not null", Integer.class, o.getId());
    }

    /** HT4-09: màn Tủ đồ cho biết ngăn đang giữ đồ của đơn nào. */
    @Test
    void theLockerListNamesTheOrderInEachCompartment() {
        Order o = paidOrder();
        em.flush();
        assertThat(held(false)).containsExactly(o.getCode() + " DROP_OFF AWAITING_DROP_OFF");
        assertThat(held(true)).isEmpty();
        laundry.confirmDroppedOff(o.getId(), "Tủ không ghi nhận");
        em.flush();
        assertThat(held(true)).containsExactly(o.getCode() + " DROP_OFF DROPPED_OFF");
        laundry.receive(o.getId());
        em.flush();
        assertThat(held(false)).isEmpty();
    }

    private List<String> held(boolean withItems) {
        List<String> result = new java.util.ArrayList<>();
        for (com.laundry.locker.LockerAdminController.LockerView l : lockerApi.list()) {
            if (!l.getId().equals(lockerId)) continue;
            for (com.laundry.locker.LockerAdminController.CompartmentView c : l.getCompartments()) {
                if (c.getHolding() == null || (withItems && !c.getHolding().isHasItems())) continue;
                result.add(c.getHolding().getOrderCode() + " " + c.getHolding().getPurpose() + " " + c.getHolding().getStage());
            }
        }
        return result;
    }

    /** HT4-02: quét lại đơn chưa giặt xong thì kiosk nhận mã theo dõi để vẽ QR. */
    @Test
    void scanningAnUnfinishedOrderReturnsTheTrackingCode() {
        Order o = paidOrder();
        o.setChannel(Order.Channel.KIOSK);
        o.setKioskId(kiosk);
        o.setCustomerId(null);
        o.setGuestPhone("+84901234567");
        orders.saveAndFlush(o);
        received(o);
        LaundryService.LockerScan r = laundry.scan(kiosk, null, o.getCode(), "4567");
        assertThat(r.getOutcome()).isEqualTo(LaundryService.LockerOutcome.NOT_READY);
        assertThat(views.kiosk(r.getOrder()).getTrackToken()).isNotBlank();
    }

    /** Lô 10 (F1): dòng danh sách gọn của nhân viên phải cho đúng giá trị mà màn chi tiết của cùng đơn trả. */
    @Test
    void aStaffListRowSaysTheSameAsTheDetail() {
        moreCompartments();
        Order waiting = paidOrder();
        Order accepted = paidOrder();
        received(accepted);
        Order guest = paidOrder();
        guest.setChannel(Order.Channel.KIOSK);
        guest.setKioskId(kiosk);
        guest.setCustomerId(null);
        guest.setGuestPhone("+84901234567");
        orders.saveAndFlush(guest);
        Order cancelled = paidOrder();
        booking.cancelByCustomer(customer, cancelled.getId());
        Order returned = ready("7", 1);

        String phone = users.findById(customer).get().getPhone();
        java.util.Map<UUID, Object> seen = new java.util.HashMap<>();
        for (String q : List.of(phone, guest.getCode())) {
            em.flush();
            em.clear();
            for (var row : staffApi.list(null, q, 0, 30).getItems()) {
                var detail = staffApi.get(row.getOrder().getId());
                seen.put(row.getOrder().getId(), row);
                assertThat(row.getOrder().getCode()).isEqualTo(detail.getOrder().getCode());
                assertThat(row.getOrder().getStatus()).isEqualTo(detail.getOrder().getStatus());
                assertThat(row.getOrder().getCustomer()).isEqualTo(detail.getOrder().getCustomer());
                assertThat(row.getOrder().getPaidAmount()).isEqualTo(detail.getOrder().getPaidAmount());
                assertThat(row.getOrder().getTotalAmount()).isEqualTo(detail.getOrder().getTotalAmount());
                assertThat(row.getLaundry().getStage()).isEqualTo(detail.getLaundry().getStage());
                assertThat(row.getLaundry().getAcceptedByName()).isEqualTo(detail.getLaundry().getAcceptedByName());
                assertThat(row.getLaundry().getDroppedOffAt()).isEqualTo(detail.getLaundry().getDroppedOffAt());
                assertThat(row.getLaundry().getDueAt()).isEqualTo(detail.getLaundry().getDueAt());
                assertThat(row.getLaundry().getTickets().stream()
                        .map(t -> t.isActive() + " " + t.getPurpose() + " " + t.getCompartment()).toList())
                        .isEqualTo(detail.getLaundry().getTickets().stream()
                                .map(t -> t.isActive() + " " + t.getPurpose() + " " + t.getCompartment()).toList());
            }
        }
        assertThat(seen).containsOnlyKeys(waiting.getId(), accepted.getId(), guest.getId(), cancelled.getId(), returned.getId());
        // Dữ liệu trên thật sự có đủ các trường hợp cần so.
        var returnedRow = staffApi.get(returned.getId());
        assertThat(returnedRow.getLaundry().getTickets()).hasSize(2);
        assertThat(returnedRow.getLaundry().getAcceptedByName()).isEqualTo("Khách G1");
        assertThat(returnedRow.getOrder().getPaidAmount()).isEqualTo(60_000);
        assertThat(staffApi.get(guest.getId()).getOrder().getCustomer().isRegistered()).isFalse();
    }

    /** Lô 10 (F1): số câu SQL của một lần đọc danh sách không tăng theo số đơn. */
    @Test
    void theStaffListReadsAPageWithAFixedNumberOfQueries() {
        moreCompartments();
        String phone = users.findById(customer).get().getPhone();
        for (int i = 0; i < 2; i++) received(paidOrder());
        int two = queriesOfList(phone, 2);
        assertThat(two).as("số câu SQL của một trang").isLessThanOrEqualTo(8);
        for (int i = 0; i < 4; i++) received(paidOrder());
        assertThat(queriesOfList(phone, 6)).as("6 đơn so với 2 đơn (%d câu)", two).isEqualTo(two);
    }

    private void moreCompartments() {
        for (int no = 3; no <= 8; no++) {
            jdbc.update("insert into locker_compartments (locker_id, compartment_no) values (?, ?)", lockerId, no);
        }
    }

    private int queriesOfList(String q, int rows) {
        em.flush();
        em.clear();
        return sqlOf(() -> assertThat(staffApi.list(null, q, 0, rows).getItems()).hasSize(rows)).size();
    }

    @Test
    void theSelfServiceScannerRecognisesLaundryTickets() {
        Order o = paidOrder();
        String ticketToken = qr.lockerTicketToken(ticket(o, LockerAssignment.Purpose.DROP_OFF).getId());
        for (String token : new String[] {qr.orderToken(o.getId()), ticketToken}) {
            assertThatThrownBy(() -> checkIn.find(kiosk, token, null, null))
                    .satisfies(e -> assertThat(((BusinessException) e).code()).isEqualTo(ErrorCode.LAUNDRY_ORDER));
        }
        assertThatThrownBy(() -> checkIn.find(kiosk, "khong-co", null, null))
                .satisfies(e -> assertThat(((BusinessException) e).code()).isEqualTo(ErrorCode.NOT_FOUND));
    }
}
