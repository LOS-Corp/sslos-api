package com.laundry.order;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.security.Actor;
import com.laundry.issue.IssueCompensation;
import com.laundry.issue.IssueControllers;
import com.laundry.issue.IssueReport;
import com.laundry.issue.IssueReportRepository;
import com.laundry.issue.RefundTickets;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineAvailabilityChanged;
import com.laundry.machine.MachineService;
import com.laundry.payment.Payment;
import com.laundry.payment.PaymentRepository;
import com.laundry.report.ReportController;
import com.laundry.security.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tiền và hủy đơn (test mù vòng 2, lô 1) trên PostgreSQL thật: yêu cầu Hoàn tiền tự tạo ở từng đường đóng đơn vì lỗi cửa hàng,
 * chống trùng, riêng chặng sấy, tài khoản nhận tiền của khách kiosk, hoàn tiền mặt, tổng đã hoàn, đóng lượt gián đoạn.
 */
class RefundTicketFlowTest extends OrderFlowTestBase {

    static final String GUEST_PHONE = "+84901234567";

    @Autowired
    IssueReportRepository issues;
    @Autowired
    PaymentRepository payments;
    @Autowired
    RefundTickets refunds;
    @Autowired
    com.laundry.payment.PaymentService gateway;
    @Autowired
    OrderViews views;
    @Autowired
    FoundItemService found;
    @Autowired
    CheckInService checkIn;
    @Autowired
    MachineService machineService;
    @Autowired
    StaffOrderController staffOrders;
    @Autowired
    IssueControllers.CustomerIssueController customerIssues;
    @Autowired
    IssueControllers.KioskIssueController kioskIssues;
    @Autowired
    IssueControllers.StaffIssueController storeIssues;
    @Autowired
    IssueControllers.OwnerIssueCompensationController compensation;
    @Autowired
    ReportController reports;
    @Autowired
    TrackController track;
    @Autowired
    QrCodes qr;
    @Autowired
    jakarta.persistence.EntityManager em;

    final UUID kiosk = UUID.randomUUID();

    @BeforeEach
    void actors() {
        jdbc.update("insert into kiosks (id, code, name, api_key_hash) values (?, 'KR9', 'Kiosk test', ?)", kiosk,
                UUID.randomUUID().toString());
        login(Role.OWNER);
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    private void login(Role role) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new Actor.User(customer, "T", Set.of(role)), null, List.of()));
    }

    private void loginKiosk() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new Actor.Kiosk(kiosk, "KR9"), null, List.of()));
    }

    // ---- Dựng dữ liệu

    private void pay(Order o, long amount) {
        UUID intent = UUID.randomUUID();
        jdbc.update("insert into payment_intents (id, order_id, purpose, amount, wallet_amount, status, expires_at, paid_at)"
                + " values (?, ?, 'FULL', ?, ?, 'PAID', now(), now())", intent, o.getId(), amount, amount);
        Payment p = new Payment();
        p.setPaymentIntentId(intent);
        p.setReceiptNo("T" + UUID.randomUUID().toString().substring(0, 12));
        p.setOrderId(o.getId());
        p.setMethod(Payment.Method.WALLET);
        p.setAmount(amount);
        p.setStatus(Payment.Status.CAPTURED);
        p.setReceivedAt(now);
        payments.saveAndFlush(p);
        o.setPaidAmount(amount);
        orders.saveAndFlush(o);
    }

    /** Đơn app đã trả {@code amount}, chưa đến. */
    private Order app(Order.Service service, long amount) {
        Order o = order(service, in(20));
        o.setStatus(Order.Status.CONFIRMED);
        o.setCheckedInAt(null);
        o.setTotalAmount(Math.max(amount, 30_000));
        if (amount > 0) pay(o, amount);
        else o.setPaidAmount(0);
        return orders.saveAndFlush(o);
    }

    private Order guest(Order.Service service, long amount) {
        Order o = app(service, amount);
        o.setChannel(Order.Channel.KIOSK);
        o.setCustomerId(null);
        o.setKioskId(kiosk);
        o.setGuestPhone(GUEST_PHONE);
        return orders.saveAndFlush(o);
    }

    private void flush() {
        orders.flush();
        legs.flush();
        issues.flush();
    }

    private List<IssueReport> tickets(Order o) {
        flush();
        return issues.findByOrderIdAndCategoryOrderByCreatedAtDesc(o.getId(), IssueReport.Category.REFUND);
    }

    private IssueReport ticket(Order o) {
        List<IssueReport> all = tickets(o);
        assertThat(all).hasSize(1);
        return all.get(0);
    }

    private String notice(Order o) {
        flush();
        List<String> bodies = jdbc.queryForList("select payload::text from notifications where order_id = ? and type = 'ORDER_CANCELLED'",
                String.class, o.getId());
        assertThat(bodies).isNotEmpty();
        return bodies.get(0);
    }

    private static String reference(IssueReport r) {
        return r.getId().toString().substring(0, 6).toUpperCase();
    }

    private static IssueControllers.OwnerIssueCompensationController.CompensationBody cash(long amount, String recipient, boolean close) {
        return new IssueControllers.OwnerIssueCompensationController.CompensationBody(amount, IssueCompensation.Method.CASH,
                "Trả tại quầy", null, null, recipient, close);
    }

    // ---- Phiếu tự tạo ở từng đường đóng đơn

    @Test
    void staffStoreFaultCancelOpensOneTicketForTheAppCustomer() {
        Order o = app(Order.Service.WASH, 30_000);
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 5, 60);
        booking.cancelByStaff(o.getId(), true, "Cúp nước");

        IssueReport r = ticket(o);
        assertThat(r.getReporterId()).isEqualTo(customer);
        assertThat(r.getReporterRole()).isEqualTo(IssueReport.ReporterRole.CUSTOMER);
        assertThat(r.getTarget()).isEqualTo(IssueReport.Target.STORE);
        assertThat(r.getSuggestedAmount()).isEqualTo(30_000);
        assertThat(r.getDescription()).startsWith("Hệ thống tự tạo.").contains("Cúp nước", "Tiền đã thu: 30.000");
        assertThat(notice(o)).contains("Cửa hàng đã ghi nhận yêu cầu hoàn tiền cho đơn này, mã phiếu " + reference(r))
                .doesNotContain("Tiền đã trả không tự hoàn");
    }

    @Test
    void staffCancelWithoutStoreFaultOpensNoTicket() {
        Order o = app(Order.Service.WASH, 30_000);
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 5, 60);
        booking.cancelByStaff(o.getId(), false, "Khách gọi nhờ hủy");
        assertThat(tickets(o)).isEmpty();
        assertThat(notice(o)).contains(CancellationRules.MONEY_HELP);
    }

    @Test
    void customerCancelAndNoShowOpenNoTicket() {
        Order cancelled = app(Order.Service.WASH, 30_000);
        leg(cancelled, 1, w1, OrderLeg.Status.SCHEDULED, 30, 85);
        booking.cancelByCustomer(customer, cancelled.getId());
        assertThat(tickets(cancelled)).isEmpty();

        Order late = app(Order.Service.WASH, 30_000);
        late.setCheckinDeadlineAt(in(-10));
        leg(late, 1, w2, OrderLeg.Status.SCHEDULED, -30, 25);
        booking.noShow(late.getId());
        assertThat(late.getStatus()).isEqualTo(Order.Status.NO_SHOW);
        assertThat(tickets(late)).isEmpty();
    }

    @Test
    void anUnpaidOrderClosedForStoreFaultOpensNoTicket() {
        Order o = app(Order.Service.WASH, 0);
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 5, 60);
        booking.cancelByStaff(o.getId(), true, "Cúp nước");
        assertThat(o.getStatus()).isEqualTo(Order.Status.CANCELLED);
        assertThat(tickets(o)).isEmpty();
    }

    @Test
    void aKioskOrderTicketCarriesTheKioskAndThePhone() {
        Order o = guest(Order.Service.WASH, 30_000);
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 5, 60);
        booking.cancelByStaff(o.getId(), true, "Máy hỏng");
        IssueReport r = ticket(o);
        assertThat(r.getReporterId()).isNull();
        assertThat(r.getKioskId()).isEqualTo(kiosk);
        assertThat(r.getContactPhone()).isEqualTo(GUEST_PHONE);
        RefundTickets.RefundView v = views.kiosk(o).getRefund();
        assertThat(v.getRequest().getReference()).isEqualTo(reference(r));
        assertThat(v.isPayoutEditable()).isTrue();
    }

    @Test
    void lockingTheLastMachineCancelsWithATicketAndHidesTheStaffNote() {
        Order o = app(Order.Service.WASH, 30_000);
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 5, 60);
        w2.setAdminStatus(Machine.AdminStatus.MAINTENANCE);
        w2.setStatusReason("Bảo trì");
        machines.saveAndFlush(w2);
        flush();
        assertThat(staffOrders.bookedOrders(w1.getId())).singleElement().satisfies(b -> {
            assertThat(b.getCode()).isEqualTo(o.getCode());
            assertThat(b.getLost()).isEqualTo(ReassignmentService.LostPart.ORDER);
            assertThat(b.getLostAmount()).isEqualTo(30_000);
        });

        machineService.setStatus(w1.getId(), Machine.AdminStatus.MAINTENANCE, "Ghi chú nội bộ của nhân viên");
        assertThat(o.getCancellationKind()).isEqualTo(Order.CancellationKind.STORE_FAULT);
        assertThat(ticket(o).getDescription()).contains("Máy G1W1 tạm ngừng để kiểm tra, không có máy thay thế");
        assertThat(notice(o)).contains("Máy G1W1 tạm ngừng để kiểm tra, không có máy thay thế").doesNotContain("Ghi chú nội bộ");
        assertThat(machineService.listPublic()).filteredOn(m -> m.getId().equals(w1.getId()))
                .allSatisfy(m -> assertThat(m.getStatusReason()).isNull());
    }

    @Test
    void aScannedTicketWhoseMachineNeverRanOpensATicket() {
        Order o = app(Order.Service.WASH, 30_000);
        o.setCheckedInAt(in(-15));
        o.setCheckinDeadlineAt(in(-10));
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, -30, 25);
        booking.noShow(o.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.NO_SHOW);
        assertThat(ticket(o).getDescription()).startsWith("Hệ thống tự tạo.");
    }

    /** Tiền về trễ, máy đã thuộc đơn khác: phiếu phải thấy khoản vừa thu và tin báo khách phải nêu mã phiếu. */
    @Test
    void moneyArrivingAfterTheHoldWasLostOpensATicketForWhatWasPaid() {
        Order o = app(Order.Service.WASH, 0);
        o.setStatus(Order.Status.HOLD);
        o.setDepositAmount(10_000);
        o.setHoldExpiresAt(in(4));
        OrderLeg lost = leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 5, 60);
        com.laundry.payment.PaymentIntent bill = gateway.create(o, com.laundry.payment.PaymentIntent.Purpose.DEPOSIT, 10_000, false, in(4));
        Instant justNow = Instant.now().minusSeconds(8);
        bill.setExpiresAt(justNow);
        o.setHoldExpiresAt(justNow);
        flush();
        jdbc.update("update machine_reservations set active = false where id = ?", lost.getReservationId());
        em.refresh(support.reservation(lost));
        leg(app(Order.Service.WASH, 30_000), 1, w1, OrderLeg.Status.SCHEDULED, 5, 60);

        Payment paid = gateway.onGatewayPaid(bill.getPayosOrderCode(), 10_000, "FT-LOST-" + bill.getPayosOrderCode(), null, null, null, null);

        assertThat(paid.getStatus()).isEqualTo(Payment.Status.CAPTURED);
        assertThat(o.getStatus()).isEqualTo(Order.Status.CANCELLED);
        IssueReport r = ticket(o);
        assertThat(r.getSuggestedAmount()).isEqualTo(10_000);
        assertThat(jdbc.queryForList("select payload::text from notifications where order_id = ? and type = 'ORDER_CANCELLED'", String.class, o.getId()))
                .isNotEmpty().allSatisfy(text -> assertThat(text).contains("mã phiếu " + reference(r)));
    }

    @Test
    void droppingTheOnlyInterruptedLegOpensATicket() {
        Order o = interrupted(app(Order.Service.WASH, 30_000));
        switches.cancelInterrupted(o.getId(), 1, who);
        assertThat(o.getStatus()).isEqualTo(Order.Status.CANCELLED);
        assertThat(ticket(o).getSuggestedAmount()).isEqualTo(30_000);
    }

    // ---- Chống trùng

    @Test
    void anOpenRequestStopsASecondOneFromTheSystemAndFromTheCustomer() {
        Order o = app(Order.Service.WASH, 30_000);
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 5, 60);
        login(Role.CUSTOMER);
        customerIssues.create(new IssueControllers.CustomerIssueController.CreateBody(IssueReport.Category.REFUND, null, o.getId(), "Xin hoàn tiền"));
        assertThat(tickets(o)).hasSize(1);
        assertThatThrownBy(() -> customerIssues.create(new IssueControllers.CustomerIssueController.CreateBody(
                IssueReport.Category.REFUND, null, o.getId(), "Gửi lần hai")))
                .isInstanceOf(BusinessException.class).hasMessageContaining(reference(ticket(o)))
                .extracting("code").isEqualTo(ErrorCode.CONFLICT);

        booking.cancelByStaff(o.getId(), true, "Cúp nước");
        assertThat(ticket(o).getDescription()).isEqualTo("Xin hoàn tiền");
    }

    @Test
    void theKioskAlsoRefusesASecondRequest() {
        Order o = guest(Order.Service.WASH, 30_000);
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 5, 60);
        booking.cancelByStaff(o.getId(), true, "Máy hỏng");
        flush();
        loginKiosk();
        assertThatThrownBy(() -> kioskIssues.create(new IssueControllers.KioskIssueController.CreateBody(
                IssueReport.Category.REFUND, null, "Xin hoàn", "0901234567", o.getCode())))
                .isInstanceOf(BusinessException.class).extracting("code").isEqualTo(ErrorCode.CONFLICT);
    }

    // ---- Riêng chặng sấy

    private Order washed(long paid) {
        Order o = app(Order.Service.WASH_DRY, paid);
        o.setStatus(Order.Status.IN_PROGRESS);
        o.setCheckedInAt(in(-60));
        o.setCheckinDeadlineAt(in(-50));
        OrderLeg wash = leg(o, 1, w1, OrderLeg.Status.DONE, -60, -5);
        wash.setStartedAt(in(-55));
        wash.setFinishedAt(in(-20));
        wash.setDoneAt(in(-10));
        legs.saveAndFlush(wash);
        return orders.saveAndFlush(o);
    }

    @Test
    void losingOnlyTheDryerToTheStoreAsksForTheDryerMoney() {
        Order o = washed(60_000);
        leg(o, 2, d1, OrderLeg.Status.SCHEDULED, -5, 60);
        lockOtherDryers();
        reassignment.onMachineUnavailable(new MachineAvailabilityChanged(d1.getId(), false, "Máy G1D1 mất kết nối"));

        assertThat(o.getStatus()).isEqualTo(Order.Status.COMPLETED);
        IssueReport r = ticket(o);
        assertThat(r.getSuggestedAmount()).isEqualTo(30_000);
        assertThat(r.getDescription()).contains("Lượt sấy", "30.000", "cả đơn đã thu 60.000");
        assertThat(jdbc.queryForObject("select count(*) from notifications where order_id = ? and payload::text like ?", Long.class,
                o.getId(), "%mã phiếu " + reference(r) + "%")).isPositive();
    }

    private void lockOtherDryers() {
        lockOthers(d1);
    }

    private void lockOthers(Machine kept) {
        for (Machine m : machines.findByMachineTypeOrderByDisplayOrderAscCodeAsc(kept.getMachineType())) {
            if (m.getId().equals(kept.getId())) continue;
            m.setAdminStatus(Machine.AdminStatus.MAINTENANCE);
            m.setStatusReason("Bảo trì");
        }
        machines.flush();
    }

    private String noticesOf(Order o) {
        flush();
        return String.join("\n", jdbc.queryForList("select payload::text from notifications where order_id = ?", String.class, o.getId()));
    }

    /** L1-08, L1-03: khóa máy sấy lúc đang giặt chỉ mất lượt sấy, đúng số đã báo trước; giặt xong thì chỉ mời lấy đồ. */
    @Test
    void lockingTheDryerWhileWashingLosesOnlyTheDryLegAndTheWashEndsWithAPickUp() {
        Order o = app(Order.Service.WASH_DRY, 60_000);
        o.setStatus(Order.Status.IN_PROGRESS);
        o.setCheckedInAt(in(-20));
        OrderLeg wash = leg(o, 1, w1, OrderLeg.Status.RUNNING, -20, 40);
        wash.setStartedAt(in(-20));
        legs.saveAndFlush(wash);
        OrderLeg dry = leg(o, 2, d1, OrderLeg.Status.SCHEDULED, 40, 100);
        lockOtherDryers();
        flush();
        List<ReassignmentService.LockImpact> before = staffOrders.bookedOrders(d1.getId());
        assertThat(before).singleElement().satisfies(b -> {
            assertThat(b.getLost()).isEqualTo(ReassignmentService.LostPart.DRY_LEG);
            assertThat(b.getLostAmount()).isEqualTo(30_000);
        });

        machineService.setStatus(d1.getId(), Machine.AdminStatus.MAINTENANCE, "Kiểm tra máy sấy");
        assertThat(dry.getStatus()).isEqualTo(OrderLeg.Status.CANCELLED);
        assertThat(o.getStatus()).isEqualTo(Order.Status.IN_PROGRESS);
        assertThat(ticket(o).getSuggestedAmount()).isEqualTo(before.get(0).getLostAmount());

        runs.finish(wash);
        assertThat(wash.getStatus()).isEqualTo(OrderLeg.Status.AWAITING_UNLOAD);
        assertThat(noticesOf(o)).contains("Máy G1W1 đã xong, bạn có", "phút lấy đồ", "Sắp hết giờ lấy đồ")
                .doesNotContain("chuyển đồ sang máy sấy", "máy sấy sẽ báo");
        runs.unloadTimedOut(wash.getId());
        assertThat(noticesOf(o)).contains("Đã hết giờ lấy đồ ở máy");
        assertThat(o.getStatus()).isEqualTo(Order.Status.COMPLETED);
    }

    /** Chưa giặt thì khóa máy sấy là mất cả đơn (L1-05 giữ nguyên). */
    @Test
    void aComboThatHasNotStartedLosesTheWholeOrder() {
        Order o = app(Order.Service.WASH_DRY, 60_000);
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 5, 60);
        leg(o, 2, d1, OrderLeg.Status.SCHEDULED, 60, 120);
        lockOtherDryers();
        flush();
        assertThat(staffOrders.bookedOrders(d1.getId())).singleElement().satisfies(b -> {
            assertThat(b.getLost()).isEqualTo(ReassignmentService.LostPart.ORDER);
            assertThat(b.getLostAmount()).isEqualTo(60_000);
        });
        machineService.setStatus(d1.getId(), Machine.AdminStatus.MAINTENANCE, "Kiểm tra máy sấy");
        assertThat(o.getStatus()).isEqualTo(Order.Status.CANCELLED);
        assertThat(ticket(o).getSuggestedAmount()).isEqualTo(60_000);
        String why = "Máy G1D1 tạm ngừng để kiểm tra, không có máy thay thế";
        assertThat(o.getCancelReason()).isEqualTo(why + ". Bạn vẫn đặt được lượt giặt riêng");
        assertThat(notice(o)).contains(why + ". Bạn vẫn đặt được lượt giặt riêng. Cửa hàng đã ghi nhận yêu cầu hoàn tiền");
        // Phiếu là chữ cho chủ cửa hàng: không kèm lời gợi ý cho khách.
        assertThat(ticket(o).getDescription()).contains(why).doesNotContain("Bạn vẫn đặt được");
    }

    /** L1-05, L1B-02: kiosk và trang tra đơn không hiện lý do hủy nguyên văn nên nhận riêng câu cho khách. */
    @Test
    void theKioskAndTheTrackingPageAlsoSuggestAWashOnItsOwn() {
        Order o = guest(Order.Service.WASH_DRY, 60_000);
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 5, 60);
        leg(o, 2, d1, OrderLeg.Status.SCHEDULED, 60, 120);
        lockOtherDryers();
        flush();
        machineService.setStatus(d1.getId(), Machine.AdminStatus.MAINTENANCE, "Kiểm tra máy sấy");
        flush();
        String hint = "Máy sấy của đơn không dùng được và cửa hàng không còn máy sấy khác trống. Bạn vẫn đặt được lượt giặt riêng.";
        assertThat(track.get(o.getId(), qr.trackToken(o.getId())).getCloseHint()).isEqualTo(hint).doesNotContain("Kiểm tra máy sấy");
        assertThat(views.kiosk(o).getCloseHint()).isEqualTo(hint);
        assertThatThrownBy(() -> checkIn.scan(kiosk, null, o.getCode(), GUEST_PHONE.substring(GUEST_PHONE.length() - 4)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("Bạn vẫn đặt được lượt giặt riêng. Cửa hàng đã ghi nhận yêu cầu hoàn tiền");
    }

    @Test
    void noWashIsSuggestedWhenTheWasherIsLostOrTheOrderHasOneLeg() {
        Order combo = app(Order.Service.WASH_DRY, 60_000);
        leg(combo, 1, w1, OrderLeg.Status.SCHEDULED, 5, 60);
        leg(combo, 2, d1, OrderLeg.Status.SCHEDULED, 60, 120);
        Order dry = app(Order.Service.DRY, 30_000);
        leg(dry, 1, d1, OrderLeg.Status.SCHEDULED, 200, 260);
        lockOthers(w1);
        lockOtherDryers();
        flush();
        machineService.setStatus(w1.getId(), Machine.AdminStatus.MAINTENANCE, "Kiểm tra máy giặt");
        machineService.setStatus(d1.getId(), Machine.AdminStatus.MAINTENANCE, "Kiểm tra máy sấy");
        for (Order o : List.of(combo, dry)) {
            assertThat(o.getStatus()).isEqualTo(Order.Status.CANCELLED);
            assertThat(o.getCancelReason()).endsWith("không có máy thay thế");
            assertThat(notice(o)).doesNotContain("Bạn vẫn đặt được");
        }
    }

    /** Máy giặt của đơn cũng đang ngừng: không mời đặt lượt giặt. */
    @Test
    void noWashIsSuggestedWhenTheWasherIsOutOfServiceToo() {
        Order o = app(Order.Service.WASH_DRY, 60_000);
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 5, 60);
        leg(o, 2, d1, OrderLeg.Status.SCHEDULED, 60, 120);
        w1.setAdminStatus(Machine.AdminStatus.MAINTENANCE);
        w1.setStatusReason("Bảo trì");
        machines.saveAndFlush(w1);
        lockOtherDryers();
        flush();
        machineService.setStatus(d1.getId(), Machine.AdminStatus.MAINTENANCE, "Kiểm tra máy sấy");
        assertThat(o.getCancelReason()).endsWith("không có máy thay thế");
    }

    @Test
    void losingTheDryerToTheCustomersOwnDelayTellsThemButOpensNoTicket() {
        Order o = washed(60_000);
        OrderLeg dry = leg(o, 2, d1, OrderLeg.Status.ACTIVATED, -20, 45);
        for (int i = 0; i < 2; i++) { // lần đầu được giữ thêm
            dry.setActivationExpiresAt(Instant.now().minusSeconds(20));
            legs.saveAndFlush(dry);
            runs.expireActivation(dry.getId());
        }
        assertThat(dry.getStatus()).isEqualTo(OrderLeg.Status.CANCELLED);
        assertThat(tickets(o)).isEmpty();
        assertThat(jdbc.queryForObject("select count(*) from notifications where order_id = ? and payload::text like ?", Long.class,
                o.getId(), "%" + CancellationRules.MONEY_HELP + "%")).isPositive();
    }

    @Test
    void storingItemsLeftInTheWasherCancelsTheDryerAtOnce() {
        Order o = washed(60_000);
        OrderLeg wash = support.legs(o.getId()).get(0);
        wash.setStatus(OrderLeg.Status.AWAITING_UNLOAD);
        wash.setDoneAt(null);
        legs.saveAndFlush(wash);
        OrderLeg dry = leg(o, 2, d1, OrderLeg.Status.SCHEDULED, -5, 60);
        found.record(w1.getId(), o.getId(), List.of(new FoundItemService.ItemCount(com.laundry.order.FoundItem.Category.CLOTHES, 2)),
                null, "Kệ 1");
        assertThat(dry.getStatus()).isEqualTo(OrderLeg.Status.CANCELLED);
        assertThat(o.isOpen()).isFalse();
        assertThat(tickets(o)).isEmpty();
        assertThat(jdbc.queryForObject("select count(*) from notifications where order_id = ? and payload::text like ?", Long.class,
                o.getId(), "%Nhân viên đã cất đồ của bạn ở máy giặt nên lượt sấy kết thúc%")).isPositive();
    }

    // ---- Tài khoản nhận tiền của khách kiosk

    @Test
    void aGuestFillsAndChangesTheirAccountUntilTheRefundIsRecorded() {
        Order o = guest(Order.Service.WASH, 30_000);
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 5, 60);
        booking.cancelByStaff(o.getId(), true, "Máy hỏng");
        flush();
        assertThatThrownBy(() -> refunds.savePayout(o.getId(), "970436", "Vietcombank", "12a", "A"))
                .isInstanceOf(BusinessException.class);
        refunds.savePayout(o.getId(), "970436", "Vietcombank", "0011 0022 33", "nguyen van a");
        refunds.savePayout(o.getId(), "970415", "VietinBank", "9988776655", "nguyen van a");

        RefundTickets.PayoutHint hint = views.kiosk(o).getRefund().getPayout();
        assertThat(hint.getAccountLast4()).isEqualTo("6655");
        IssueControllers.PayoutAccount full = storeView(ticket(o)).getPayoutAccount();
        assertThat(full.getAccountNumber()).isEqualTo("9988776655");
        assertThat(full.getAccountName()).isEqualTo("NGUYEN VAN A");

        compensation.compensate(ticket(o).getId(), new IssueControllers.OwnerIssueCompensationController.CompensationBody(
                30_000L, IssueCompensation.Method.BANK_TRANSFER, "Đã chuyển", "FT123", null, null, null));
        flush();
        assertThat(views.kiosk(o).getRefund().isPayoutEditable()).isFalse();
        assertThatThrownBy(() -> refunds.savePayout(o.getId(), "970436", "Vietcombank", "0011002233", "A"))
                .isInstanceOf(BusinessException.class).extracting("code").isEqualTo(ErrorCode.ORDER_STATE);
    }

    @Test
    void theTrackPageNeedsTheOrdersPhoneToSetTheAccount() {
        Order o = guest(Order.Service.WASH, 30_000);
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 5, 60);
        booking.cancelByStaff(o.getId(), true, "Máy hỏng");
        flush();
        String token = qr.trackToken(o.getId());
        MockHttpServletRequest http = new MockHttpServletRequest();
        http.setRemoteAddr("10.9.8." + new java.util.Random().nextInt(250));
        assertThatThrownBy(() -> track.refundAccount(o.getId(), token, new TrackController.RefundAccountBody("0909999999",
                "970436", "Vietcombank", "0011002233", "Nguyen Van A"), http)).isInstanceOf(BusinessException.class);
        TrackController.TrackView v = track.refundAccount(o.getId(), token, new TrackController.RefundAccountBody("0901234567",
                "970436", "Vietcombank", "0011002233", "Nguyen Van A"), http);
        assertThat(v.getRefund().getPayout().getAccountLast4()).isEqualTo("2233");
        assertThat(v.getRefund().getPaidAmount()).isEqualTo(30_000);
    }

    @Test
    void anAppCustomersTicketTakesNoBankAccount() {
        Order o = app(Order.Service.WASH, 30_000);
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 5, 60);
        booking.cancelByStaff(o.getId(), true, "Cúp nước");
        flush();
        assertThat(views.kiosk(o).getRefund().isPayoutEditable()).isFalse();
        assertThatThrownBy(() -> refunds.savePayout(o.getId(), "970436", null, "0011002233", "A")).isInstanceOf(BusinessException.class);
    }

    // ---- Hoàn tiền mặt, tổng đã hoàn, còn hoàn được, báo cáo

    private IssueControllers.IssueView storeView(IssueReport r) {
        flush();
        return storeIssues.list(null, null, reference(r), 0, 30).getItems().stream().filter(v -> v.getId().equals(r.getId())).findFirst().get();
    }

    @Test
    void cashNeedsARecipientAndShowsEverywhere() {
        Order o = guest(Order.Service.WASH, 30_000);
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 5, 60);
        booking.cancelByStaff(o.getId(), true, "Máy hỏng");
        IssueReport r = ticket(o);
        ReportController.RevenueReport before = reports.revenue(null, null);
        assertThatThrownBy(() -> compensation.compensate(r.getId(), cash(10_000, "  ", false)))
                .isInstanceOf(BusinessException.class).hasMessage("Ghi tên người nhận tiền mặt");
        IssueControllers.IssueView done = compensation.compensate(r.getId(), cash(10_000, " Chị Hoa ", false));
        flush();
        assertThat(done.getCompensation().getRecipientName()).isEqualTo("Chị Hoa");

        RefundTickets.RefundView v = views.kiosk(o).getRefund();
        assertThat(v.getPaidAmount()).isEqualTo(30_000);
        assertThat(v.getRefundedAmount()).isEqualTo(10_000);
        assertThat(v.getItems()).singleElement().satisfies(i -> assertThat(i.getMethod()).isEqualTo(IssueCompensation.Method.CASH));
        assertThat(refunds.moneyNote(o)).isEqualTo("Cửa hàng đã hoàn 10.000 đ cho đơn này");

        ReportController.RevenueReport after = reports.revenue(null, null);
        assertThat(after.getTotals().getCashCompensationVnd() - before.getTotals().getCashCompensationVnd()).isEqualTo(10_000);
        assertThat(after.getTotals().getCompensationVnd() - before.getTotals().getCompensationVnd()).isEqualTo(10_000);
        assertThat(reports.compensations(null, null, 0, 200).getItems()).anySatisfy(row -> {
            assertThat(row.getOrderCode()).isEqualTo(o.getCode());
            assertThat(row.getRecipientName()).isEqualTo("Chị Hoa");
            assertThat(row.getIssueReference()).isEqualTo(reference(r));
        });

        // Phiếu thứ hai của cùng đơn thấy ngay phần đã hoàn và phần còn lại, và không ghi quá phần còn lại.
        IssueReport second = new IssueReport();
        second.setKioskId(kiosk);
        second.setCategory(IssueReport.Category.REFUND);
        second.setTarget(IssueReport.Target.STORE);
        second.setOrderId(o.getId());
        second.setDescription("Xin hoàn nốt");
        issues.saveAndFlush(second);
        IssueControllers.IssueView sv = storeView(second);
        assertThat(sv.getOrderRefundedElsewhere()).isEqualTo(10_000);
        assertThat(sv.getOrderRefundable()).isEqualTo(20_000);
        assertThatThrownBy(() -> compensation.compensate(second.getId(), cash(20_001, "Chị Hoa", false)))
                .isInstanceOf(BusinessException.class);
    }

    // ---- Đóng lượt bị gián đoạn khi hoàn

    private Order interrupted(Order o) {
        o.setStatus(Order.Status.IN_PROGRESS);
        o.setCheckedInAt(in(-60));
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.INTERRUPTED, -60, 40);
        l.setStartedAt(in(-20));
        l.setInterruptionReason("Máy báo lỗi: DOOR_OPEN");
        support.release(l);
        legs.saveAndFlush(l);
        return orders.saveAndFlush(o);
    }

    private IssueReport request(Order o) {
        IssueReport r = new IssueReport();
        r.setReporterId(customer);
        r.setCategory(IssueReport.Category.REFUND);
        r.setTarget(IssueReport.Target.STORE);
        r.setOrderId(o.getId());
        r.setDescription("Máy hỏng giữa chừng");
        return issues.saveAndFlush(r);
    }

    @Test
    void refundingWithTheBoxTickedClosesTheInterruptedRunWithoutANewTicket() {
        Order o = interrupted(app(Order.Service.WASH, 30_000));
        IssueReport r = request(o);
        assertThat(storeView(r).isOrderInterrupted()).isTrue();
        compensation.compensate(r.getId(), cash(20_000, "Khách G1", true));
        assertThat(o.getStatus()).isEqualTo(Order.Status.CANCELLED);
        assertThat(support.legs(o.getId()).get(0).getStatus()).isEqualTo(OrderLeg.Status.CANCELLED);
        assertThat(tickets(o)).as("hoàn một phần rồi thì không tự xin phần còn lại").hasSize(1);
    }

    @Test
    void refundingWithTheBoxClearedKeepsTheRun() {
        Order o = interrupted(app(Order.Service.WASH, 30_000));
        compensation.compensate(request(o).getId(), cash(5_000, "Khách G1", false));
        assertThat(o.isOpen()).isTrue();
        assertThat(support.legs(o.getId()).get(0).getStatus()).isEqualTo(OrderLeg.Status.INTERRUPTED);
    }

    // ---- Kiosk: mã đơn đã kết thúc (HT1-10)

    @Test
    void scanningAFinishedOrderAtTheKioskTalksAboutTheMoney() {
        Order o = guest(Order.Service.WASH, 30_000);
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 5, 60);
        booking.cancelByStaff(o.getId(), false, "Khách nhờ hủy");
        flush();
        assertThatThrownBy(() -> checkIn.scan(kiosk, null, o.getCode(), GUEST_PHONE.substring(GUEST_PHONE.length() - 4)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("gửi yêu cầu hoàn tiền trên web hoặc hỏi nhân viên");
    }
}
