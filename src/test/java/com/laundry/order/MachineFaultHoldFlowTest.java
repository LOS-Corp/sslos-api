package com.laundry.order;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.BoardFaultListener;
import com.laundry.device.DeviceEvents;
import com.laundry.issue.IssueReport;
import com.laundry.issue.IssueReportRepository;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineAvailabilityChanged;
import com.laundry.machine.MachineReservation;
import com.laundry.machine.MachineService;
import com.laundry.payment.Payment;
import com.laundry.payment.PaymentRepository;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * L4-07: bo của máy tự báo lỗi thì đơn đặt trước còn xa giờ được giữ, tới {@link FaultHold#MINUTES} phút trước giờ mà máy chưa hoạt động
 * lại và không có máy thay mới hủy và gửi yêu cầu hoàn tiền. Người khóa máy bằng tay thì vẫn xử lý ngay.
 */
class MachineFaultHoldFlowTest extends OrderFlowTestBase {

    @Autowired
    BoardFaultListener board;
    @Autowired
    MachineService machineService;
    @Autowired
    IssueReportRepository issues;
    @Autowired
    PaymentRepository payments;
    @Autowired
    OrderViews views;
    @Autowired
    TrackController track;
    @Autowired
    QrCodes qr;
    @Autowired
    com.laundry.notification.NotificationService notifications;

    @BeforeEach
    void onlyOneWasher() {
        stop(w2);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new Actor.User(customer, "T", Set.of(Role.OWNER)), null, List.of()));
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    private void stop(Machine m) {
        m.setAdminStatus(Machine.AdminStatus.MAINTENANCE);
        m.setStatusReason("Test");
        machines.saveAndFlush(m);
    }

    private void start(Machine m) {
        m.setAdminStatus(Machine.AdminStatus.ACTIVE);
        m.setDeploymentStatus(Machine.DeploymentStatus.ACTIVE);
        machines.saveAndFlush(m);
    }

    /** Đơn app đã trả đủ, bắt đầu sau {@code minutes} phút, chưa đến. */
    private Order booked(Order.Service service, int minutes) {
        long total = service == Order.Service.WASH_DRY ? 60_000 : 30_000;
        Order o = order(service, in(minutes + 10));
        o.setStatus(Order.Status.CONFIRMED);
        o.setCheckedInAt(null);
        o.setScheduledStartAt(in(minutes));
        o.setCheckinOpensAt(in(minutes));
        o.setTotalAmount(total);
        UUID intent = UUID.randomUUID();
        jdbc.update("insert into payment_intents (id, order_id, purpose, amount, wallet_amount, status, expires_at, paid_at)"
                + " values (?, ?, 'FULL', ?, ?, 'PAID', now(), now())", intent, o.getId(), total, total);
        Payment p = new Payment();
        p.setPaymentIntentId(intent);
        p.setReceiptNo("T" + UUID.randomUUID().toString().substring(0, 12));
        p.setOrderId(o.getId());
        p.setMethod(Payment.Method.WALLET);
        p.setAmount(total);
        p.setStatus(Payment.Status.CAPTURED);
        p.setReceivedAt(now);
        payments.saveAndFlush(p);
        o.setPaidAmount(total);
        return orders.saveAndFlush(o);
    }

    private Order wash(int minutes) {
        Order o = booked(Order.Service.WASH, minutes);
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, minutes, minutes + 63);
        return o;
    }

    /** Giặt + sấy: máy sấy {@code d1} bắt đầu sau máy giặt 43 phút. */
    private Order washDry(int minutes) {
        Order o = booked(Order.Service.WASH_DRY, minutes);
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, minutes, minutes + 63);
        leg(o, 2, d1, OrderLeg.Status.SCHEDULED, minutes + 43, minutes + 108);
        return o;
    }

    private void fault(Machine m) {
        board.onSnapshot(new DeviceEvents.Snapshot("ESP-TEST", m.getId(), null, "status",
                JsonMapper.builder().build().readTree("{\"status\":\"ERROR\",\"error\":\"DOOR_OPEN\"}")));
        flush();
        assertThat(m.getAdminStatus()).isEqualTo(Machine.AdminStatus.ERROR);
    }

    private void backInService(Machine m) {
        start(m);
        reassignment.onMachineUnavailable(new MachineAvailabilityChanged(m.getId(), true, "Máy " + m.getCode() + " vào hoạt động"));
        flush();
    }

    /** Như một lượt của tác vụ định kỳ. */
    private void job() {
        flush();
        for (UUID id : legs.onStoppedMachineBefore(in(FaultHold.MINUTES))) reassignment.faultHoldDue(id);
        flush();
    }

    /** Thời gian trôi tới lúc lượt {@code no} còn {@code minutes} phút nữa là bắt đầu. */
    private void startsIn(Order o, int no, int minutes) {
        MachineReservation r = support.reservation(leg(o, no));
        long length = java.time.Duration.between(r.getStartsAt(), r.getEndsAt()).toMinutes();
        r.setStartsAt(in(minutes));
        r.setEndsAt(in(minutes + (int) length));
        reservations.saveAndFlush(r);
    }

    private OrderLeg leg(Order o, int no) {
        return legs.findByOrderIdOrderByLegNo(o.getId()).get(no - 1);
    }

    private void flush() {
        orders.flush();
        legs.flush();
        machines.flush();
        issues.flush();
    }

    private List<IssueReport> tickets(Order o) {
        flush();
        return issues.findByOrderIdAndCategoryOrderByCreatedAtDesc(o.getId(), IssueReport.Category.REFUND);
    }

    private List<String> notices(Order o, String title) {
        return jdbc.queryForList("select payload->>'body' from notifications where order_id = ? and channel = 'IN_APP'"
                + " and payload->>'title' = ?", String.class, o.getId(), title);
    }

    private long eventCount(Order o, String type) {
        return jdbc.queryForObject("select count(*) from order_events where order_id = ? and event_type = ?", Long.class, o.getId(), type);
    }

    private static final String HELD = "Máy G1W1 đang gặp sự cố";

    private String at(int minutes) {
        return CheckInService.when(in(minutes), Instant.now());
    }

    private void assertKept(Order o) {
        assertThat(o.getStatus()).isEqualTo(Order.Status.CONFIRMED);
        assertThat(tickets(o)).isEmpty();
    }

    private void assertStoreFault(Order o, long refund) {
        assertThat(o.getStatus()).isEqualTo(Order.Status.CANCELLED);
        assertThat(o.getCancellationKind()).isEqualTo(Order.CancellationKind.STORE_FAULT);
        assertThat(violation(o)).isFalse();
        assertThat(tickets(o)).singleElement().satisfies(r -> assertThat(r.getSuggestedAmount()).isEqualTo(refund));
    }

    // ---- Máy báo lỗi

    @Test
    void aFarBookingIsHeldAndTheCustomerIsToldOnce() {
        Order o = wash(120);
        fault(w1);
        assertKept(o);
        assertThat(eventCount(o, FaultHold.HELD)).isEqualTo(1);
        assertThat(notices(o, HELD)).containsExactly("Đơn " + o.getCode() + " vẫn được giữ, cửa hàng đang kiểm tra máy. Nếu tới " + at(90)
                + " (30 phút trước giờ bắt đầu) máy chưa hoạt động lại và không có máy khác trống, đơn được hủy, không tính vi phạm, và hệ"
                + " thống tự gửi yêu cầu hoàn tiền cho cửa hàng.");

        String note = "Máy G1W1 đang gặp sự cố, cửa hàng đang kiểm tra. Đơn vẫn được giữ. Nếu tới " + at(90)
                + " máy chưa hoạt động lại, đơn sẽ được đổi máy, hoặc hủy và gửi yêu cầu hoàn tiền cho cửa hàng.";
        assertThat(views.view(o, false).getLegs().get(0).getFaultHoldUntil()).isEqualTo(in(90));
        assertThat(views.view(o, false).getLegs().get(0).getFaultHoldNote()).isEqualTo(note);
        assertThat(track.get(o.getId(), qr.trackToken(o.getId())).getLegs().get(0).getFaultHoldUntil()).isEqualTo(in(90));
        assertThat(track.get(o.getId(), qr.trackToken(o.getId())).getLegs().get(0).getFaultHoldNote()).isEqualTo(note);

        // Bo lặp lại trạng thái lỗi, tác vụ chạy trước mốc: không đổi gì.
        fault(w1);
        job();
        assertKept(o);
        assertThat(notices(o, HELD)).hasSize(1);
        assertThat(eventCount(o, FaultHold.HELD)).isEqualTo(1);
    }

    @Test
    void theStaffNoticeCountsTheHeldBookings() {
        wash(120);
        Order later = booked(Order.Service.WASH, 300);
        leg(later, 1, w1, OrderLeg.Status.SCHEDULED, 300, 363);
        fault(w1);
        assertThat(reassignment.faultHoldSummary(w1.getId())).isEqualTo(" Còn 2 đơn đặt trước đang được giữ. Sửa máy, chạy self-test và"
                + " đưa vào hoạt động trước " + at(90) + " để giữ đơn gần nhất.");
        assertThat(reassignment.lockImpact(w1.getId())).extracting(ReassignmentService.LockImpact::getFaultHoldUntil)
                .containsExactly(in(90), in(270));
        backInService(w1);
        assertThat(reassignment.faultHoldSummary(w1.getId())).isEmpty();
    }

    @Test
    void aMachineBackInTimeKeepsTheBookingAndTellsTheCustomer() {
        Order o = wash(120);
        fault(w1);
        // Chuyển về "đang dùng" mà chưa self-test: máy vẫn chưa nhận khách.
        w1.setAdminStatus(Machine.AdminStatus.ACTIVE);
        machines.saveAndFlush(w1);
        reassignment.onMachineUnavailable(new MachineAvailabilityChanged(w1.getId(), true, "x"));
        assertThat(notices(o, "Máy G1W1 đã hoạt động lại")).isEmpty();
        assertThat(support.faultHoldUntil(leg(o, 1))).isEqualTo(in(90));

        backInService(w1);
        backInService(w1);
        assertThat(notices(o, "Máy G1W1 đã hoạt động lại")).containsExactly("Máy G1W1 đã hoạt động lại, đơn " + o.getCode()
                + " giữ nguyên giờ đã đặt.");
        assertThat(views.view(o, false).getLegs().get(0).getFaultHoldUntil()).isNull();
        startsIn(o, 1, 20);
        job();
        assertKept(o);
        assertThat(leg(o, 1).getMachineId()).isEqualTo(w1.getId());

        // Ngừng máy vì việc khác sau đó không làm đơn thành "đang giữ vì lỗi".
        stop(w1);
        assertThat(support.faultHoldUntil(leg(o, 1))).isNull();
        job();
        assertKept(o);
    }

    @Test
    void bookingsWithoutAFaultHoldAreNotToldAboutTheMachine() {
        Order o = wash(120);
        backInService(w1);
        assertThat(notices(o, "Máy G1W1 đã hoạt động lại")).isEmpty();
    }

    @Test
    void atTheMarkTheBookingIsCancelledWithOneTicket() {
        Order o = wash(120);
        fault(w1);
        startsIn(o, 1, 31);
        job();
        assertKept(o);
        startsIn(o, 1, 30);
        job();
        assertStoreFault(o, 30_000);
        assertThat(o.getCancelReason()).isEqualTo("Máy G1W1 báo lỗi, không có máy thay thế");
        job();
        reassignment.faultHoldDue(leg(o, 1).getId());
        assertThat(tickets(o)).hasSize(1);
        assertThat(notices(o, "Đơn " + o.getCode() + " đã kết thúc")).hasSize(1);
    }

    @Test
    void atTheMarkAFreeMachineTakesTheBooking() {
        Order o = wash(120);
        fault(w1);
        start(w2);
        startsIn(o, 1, 30);
        job();
        assertKept(o);
        assertThat(leg(o, 1).getMachineId()).isEqualTo(w2.getId());
        assertThat(support.faultHoldUntil(leg(o, 1))).isNull();
    }

    @Test
    void aNearBookingIsCancelledAtOnce() {
        Order o = wash(30);
        fault(w1);
        assertStoreFault(o, 30_000);
        assertThat(eventCount(o, FaultHold.HELD)).isZero();
        assertThat(notices(o, HELD)).isEmpty();
    }

    @Test
    void aFreeMachineTakesAFarBookingAtOnce() {
        start(w2);
        Order o = wash(120);
        fault(w1);
        assertKept(o);
        assertThat(leg(o, 1).getMachineId()).isEqualTo(w2.getId());
        assertThat(eventCount(o, FaultHold.HELD)).isZero();
        assertThat(notices(o, HELD)).isEmpty();
    }

    /** Máy hỏng giữa lượt của khách khác (MachineRunService): các đơn đặt trước phía sau theo cùng quy tắc. */
    @Test
    void aFaultDuringSomeoneElsesRunHoldsTheNextBookings() {
        Order running = order(Order.Service.WASH, in(-40));
        OrderLeg l = leg(running, 1, w1, OrderLeg.Status.RUNNING, -20, 30);
        l.setStartedAt(in(-20));
        l.setExpectedEndAt(in(10));
        legs.saveAndFlush(l);
        Order o = wash(120);
        runs.onSnapshot(new DeviceEvents.Snapshot("ESP-TEST", w1.getId(), null, "status", JsonMapper.builder().build().readTree(
                "{\"status\":\"ERROR\",\"phase\":\"ERROR\",\"running\":false,\"error\":\"DOOR_OPEN\",\"runId\":\"" + l.getId() + "\"}")));
        flush();
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.INTERRUPTED);
        assertThat(w1.getAdminStatus()).isEqualTo(Machine.AdminStatus.ERROR);
        assertKept(o);
        assertThat(notices(o, HELD)).hasSize(1);
    }

    // ---- Nhắc sắp tới giờ (L7-01)

    /** Nhắc "Còn 30 phút" của đơn tới giờ gửi, rồi chạy một lượt gửi tin; trả trạng thái của tin. */
    private String remindNow(Order o) {
        flush();
        jdbc.update("update notifications set scheduled_at = now() - interval '1 second' where order_id = ? and type = 'REMIND_BEFORE_START'",
                o.getId());
        notifications.deliverInApp();
        return reminder(o);
    }

    private String reminder(Order o) {
        flush();
        return jdbc.queryForObject("select status from notifications where order_id = ? and channel = 'IN_APP'"
                + " and type = 'REMIND_BEFORE_START'", String.class, o.getId());
    }

    @Test
    void aBookingCancelledAtTheMarkIsNotRemindedEvenWhenTheReminderRunsFirst() {
        Order o = wash(120);
        notifications.confirmed(o);
        fault(w1);
        startsIn(o, 1, 30);
        assertThat(remindNow(o)).isEqualTo("PENDING");
        job();
        assertStoreFault(o, 30_000);
        notifications.deliverInApp();
        assertThat(reminder(o)).isEqualTo("CANCELLED");
    }

    @Test
    void aBookingThatKeepsAMachineIsStillReminded() {
        Order o = wash(120);
        notifications.confirmed(o);
        fault(w1);
        startsIn(o, 1, 30);
        assertThat(remindNow(o)).isEqualTo("PENDING");
        start(w2);
        job();
        notifications.deliverInApp();
        assertThat(reminder(o)).isEqualTo("SENT");
    }

    /** Máy sấy lỗi không cản khách tới giặt đúng giờ. */
    @Test
    void aFaultyDryerDoesNotSilenceTheReminderToComeAndWash() {
        Order o = washDry(60);
        notifications.confirmed(o);
        fault(d1);
        assertThat(remindNow(o)).isEqualTo("SENT");
    }

    // ---- Đơn chưa trả tiền (L7-02)

    private Order unpaid(int minutes) {
        Order o = order(Order.Service.WASH, in(minutes + 10));
        o.setStatus(Order.Status.HOLD);
        o.setHoldExpiresAt(in(5));
        o.setCheckedInAt(null);
        o.setScheduledStartAt(in(minutes));
        o.setCheckinOpensAt(in(minutes));
        o.setPaidAmount(0);
        orders.saveAndFlush(o);
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, minutes, minutes + 63);
        return o;
    }

    @Test
    void anUnpaidBookingIsReleasedAtOnceAndNotCounted() {
        Order o = unpaid(120);
        Order paid = wash(300);
        fault(w1);
        assertThat(o.getStatus()).isEqualTo(Order.Status.CANCELLED);
        assertThat(violation(o)).isFalse();
        assertThat(support.reservation(leg(o, 1)).isActive()).isFalse();
        assertThat(tickets(o)).isEmpty();
        assertThat(eventCount(o, FaultHold.HELD)).isZero();
        assertThat(notices(o, HELD)).isEmpty();
        assertThat(notices(o, "Đã hủy lượt giữ chỗ")).containsExactly("Lượt giữ chỗ của đơn " + o.getCode()
                + " đã hủy vì máy G1W1 gặp sự cố và không có máy khác trống. Bạn chưa bị trừ tiền.");
        assertThat(jdbc.queryForObject("select count(*) from notifications where order_id = ? and channel = 'IN_APP'", Long.class, o.getId()))
                .isEqualTo(1);
        assertKept(paid);
        assertThat(reassignment.faultHoldSummary(w1.getId())).startsWith(" Còn 1 đơn đặt trước đang được giữ.");
    }

    @Test
    void anUnpaidBookingMovesToAFreeMachine() {
        start(w2);
        Order o = unpaid(120);
        fault(w1);
        assertThat(o.getStatus()).isEqualTo(Order.Status.HOLD);
        assertThat(leg(o, 1).getMachineId()).isEqualTo(w2.getId());
        assertThat(notices(o, "Đã hủy lượt giữ chỗ")).isEmpty();
    }

    // ---- Đổi giờ (L7-03)

    @Test
    void aHeldBookingCannotBeRescheduledUntilTheMachineIsBack() {
        Order o = wash(120);
        fault(w1);
        assertThatThrownBy(() -> booking.reschedule(customer, o.getId(), in(24 * 60), null, null))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.RESCHEDULE_NOT_ALLOWED))
                .hasMessage("Máy G1W1 đang gặp sự cố nên chưa đổi giờ được. Máy hoạt động lại là đổi được.");
        assertThat(o.getRescheduleCount()).isZero();
    }

    // ---- Người khóa máy bằng tay

    @Test
    void aManualLockIsHandledAtOnce() {
        Order o = wash(120);
        machineService.setStatus(w1.getId(), Machine.AdminStatus.ERROR, "Kêu to");
        assertStoreFault(o, 30_000);
        assertThat(eventCount(o, FaultHold.HELD)).isZero();
    }

    @Test
    void aManualLockOnAFaultyMachineEndsTheHold() {
        Order o = wash(120);
        fault(w1);
        assertThat(reassignment.lockImpact(w1.getId())).singleElement().satisfies(b -> {
            assertThat(b.getCode()).isEqualTo(o.getCode());
            assertThat(b.getLost()).isEqualTo(ReassignmentService.LostPart.ORDER);
            assertThat(b.getLostAmount()).isEqualTo(30_000);
        });
        machineService.setStatus(w1.getId(), Machine.AdminStatus.MAINTENANCE, "Chờ linh kiện");
        assertStoreFault(o, 30_000);
    }

    // ---- Khách hủy

    @Test
    void aCustomerWhoCancelsDuringTheHoldGetsATicket() {
        Order o = wash(120);
        fault(w1);
        booking.cancelByCustomer(customer, o.getId());
        assertStoreFault(o, 30_000);
        assertThat(notices(o, "Đơn " + o.getCode() + " đã kết thúc")).singleElement().satisfies(b -> assertThat(b)
                .startsWith("Bạn đã hủy đơn khi máy G1W1 đang gặp sự cố. Đơn không tính vi phạm. Cửa hàng đã ghi nhận yêu cầu hoàn tiền"));
        assertThat(CancellationRules.closeHint(o)).isEqualTo("Bạn đã hủy đơn khi máy của đơn đang gặp sự cố; đơn không tính vi phạm.");
    }

    @Test
    void aKioskOrderCancelledDuringTheHoldGetsATicket() {
        UUID kiosk = UUID.randomUUID();
        jdbc.update("insert into kiosks (id, code, name, api_key_hash) values (?, 'KFH', 'Kiosk test', ?)", kiosk,
                UUID.randomUUID().toString());
        Order o = wash(120);
        o.setChannel(Order.Channel.KIOSK);
        o.setCustomerId(null);
        o.setKioskId(kiosk);
        o.setGuestPhone("+84901234567");
        orders.saveAndFlush(o);
        fault(w1);
        booking.cancelAtKiosk(o.getId());
        assertStoreFault(o, 30_000);
    }

    @Test
    void cancellingAfterTheMachineIsBackIsTheCustomersChoice() {
        Order o = wash(120);
        fault(w1);
        backInService(w1);
        booking.cancelByCustomer(customer, o.getId());
        assertThat(o.getCancellationKind()).isEqualTo(Order.CancellationKind.CUSTOMER);
        assertThat(tickets(o)).isEmpty();
    }

    /** Tác vụ không chạy qua mốc (máy chủ tắt): hết hạn check-in thì vẫn là lỗi cửa hàng, không phải "không đến". */
    @Test
    void aHoldThatOutlivedTheCheckInDeadlineIsNotANoShow() {
        Order o = wash(120);
        fault(w1);
        startsIn(o, 1, -12);
        o.setCheckinDeadlineAt(in(-2));
        leg(o, 1).setStartDeadlineAt(in(-2));
        start(w2);
        job();
        assertThat(leg(o, 1).getMachineId()).isEqualTo(w1.getId());
        booking.noShow(o.getId());
        assertStoreFault(o, 30_000);
    }

    // ---- Giặt + sấy, máy sấy lỗi

    private static final String DRYER_HELD = "Máy G1D1 đang gặp sự cố";

    @Test
    void aFarWashDryIsHeldWhenTheDryerFails() {
        Order o = washDry(60);
        fault(d1);
        assertKept(o);
        assertThat(notices(o, DRYER_HELD)).singleElement().satisfies(b -> assertThat(b)
                .startsWith("Lượt sấy của đơn " + o.getCode() + " vẫn được giữ").contains("Nếu tới " + at(73) + " máy sấy chưa hoạt động lại và không có máy sấy khác trống")
                .doesNotContain("trước giờ sấy")
                .contains("chỉ lượt sấy bị hủy").endsWith("Nếu lúc đó bạn chưa bắt đầu giặt thì cả đơn được hủy, không tính vi phạm, và yêu"
                        + " cầu hoàn tiền là cho cả đơn."));
        assertThat(views.view(o, false).getLegs().get(0).getFaultHoldUntil()).isNull();
        assertThat(views.view(o, false).getLegs().get(1).getFaultHoldNote()).contains("Đơn vẫn được giữ");
    }

    private Order washingWithAFaultyDryer() {
        Order o = washDry(0);
        o.setStatus(Order.Status.IN_PROGRESS);
        o.setCheckedInAt(now);
        OrderLeg wash = leg(o, 1);
        wash.setStatus(OrderLeg.Status.RUNNING);
        wash.setStartedAt(now);
        wash.setExpectedEndAt(in(30));
        legs.saveAndFlush(wash);
        fault(d1);
        return o;
    }

    @Test
    void onlyTheDryLegIsLostOnceTheWashRan() {
        Order o = washingWithAFaultyDryer();
        assertThat(leg(o, 2).getStatus()).isEqualTo(OrderLeg.Status.SCHEDULED);
        assertThat(tickets(o)).isEmpty();
        assertThat(notices(o, DRYER_HELD)).singleElement().satisfies(b -> assertThat(b).contains("chỉ lượt sấy bị hủy")
                .doesNotContain("cả đơn"));
        assertThat(views.view(o, false).getLegs().get(1).getFaultHoldNote()).isEqualTo("Máy G1D1 đang gặp sự cố, cửa hàng đang kiểm tra."
                + " Lượt sấy vẫn được giữ. Nếu tới " + at(13) + " máy chưa hoạt động lại, lượt sấy sẽ được đổi máy, hoặc hủy và gửi yêu cầu hoàn tiền cho cửa hàng.");
        startsIn(o, 2, 30);
        job();
        job();
        assertThat(o.isOpen()).isTrue();
        assertThat(leg(o, 2).getStatus()).isEqualTo(OrderLeg.Status.CANCELLED);
        assertThat(leg(o, 1).getStatus()).isEqualTo(OrderLeg.Status.RUNNING);
        assertThat(tickets(o)).singleElement().satisfies(r -> assertThat(r.getSuggestedAmount()).isEqualTo(30_000));
    }

    @Test
    void skippingAFaultyDryerAsksForTheDryerMoney() {
        Order o = washingWithAFaultyDryer();
        switches.skipDryer(o.getId(), 2, who);
        assertThat(leg(o, 2).getStatus()).isEqualTo(OrderLeg.Status.CANCELLED);
        assertThat(leg(o, 2).getInterruptionReason()).isEqualTo(OrderLeg.DRYER_STORE_FAULT);
        assertThat(tickets(o)).singleElement().satisfies(r -> assertThat(r.getSuggestedAmount()).isEqualTo(30_000));
        assertThat(notices(o, "Đơn " + o.getCode() + ": đã bỏ lượt sấy")).singleElement()
                .satisfies(b -> assertThat(b).doesNotContain("không tự hoàn"));
    }

    @Test
    void aNearDryLegIsCancelledAtOnce() {
        Order whole = washDry(-13);
        fault(d1);
        assertStoreFault(whole, 60_000);
    }
}
