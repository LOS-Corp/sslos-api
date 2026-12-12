package com.laundry.order;

import com.laundry.assisted.LaundryJob;
import com.laundry.assisted.LaundryJobRepository;
import com.laundry.assisted.LaundryPriceItem;
import com.laundry.assisted.LaundryService;
import com.laundry.assisted.LockerAssignment;
import com.laundry.assisted.LockerAssignmentRepository;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceCommandService;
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
    LockerAssignmentRepository assignments;
    @Autowired
    PaymentService payments;
    @Autowired
    PaymentIntentRepository intents;
    @Autowired
    CheckInService checkIn;
    @Autowired
    QrCodes qr;
    @Autowired
    TrackController track;
    @Autowired
    EntityManager em;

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
        Order o = laundry.create(customer, null, false, false, null);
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
        assertThatThrownBy(() -> laundry.create(customer, null, false, false, null)).isInstanceOf(BusinessException.class);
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

    @Test
    void theSelfServiceScannerRecognisesLaundryTickets() {
        Order o = paidOrder();
        String ticketToken = qr.lockerTicketToken(ticket(o, LockerAssignment.Purpose.DROP_OFF).getId());
        for (String token : new String[] {qr.orderToken(o.getId()), ticketToken}) {
            assertThatThrownBy(() -> checkIn.find(token, null, null))
                    .satisfies(e -> assertThat(((BusinessException) e).code()).isEqualTo(ErrorCode.LAUNDRY_ORDER));
        }
        assertThatThrownBy(() -> checkIn.find("khong-co", null, null))
                .satisfies(e -> assertThat(((BusinessException) e).code()).isEqualTo(ErrorCode.NOT_FOUND));
    }
}
