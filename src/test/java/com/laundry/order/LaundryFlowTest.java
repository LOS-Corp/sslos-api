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
