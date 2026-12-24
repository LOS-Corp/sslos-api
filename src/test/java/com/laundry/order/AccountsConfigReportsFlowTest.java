package com.laundry.order;

import com.laundry.auth.LoginEventService;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.machine.MachineInsightService;
import com.laundry.report.ReportController;
import com.laundry.security.Role;
import com.laundry.store.StoreDtos;
import com.laundry.store.StoreService;
import com.laundry.user.User;
import com.laundry.user.UserDtos;
import com.laundry.user.UserService;
import com.laundry.wallet.WalletWithdrawal;
import com.laundry.wallet.WithdrawalService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Test mù vòng 2, lô 5: tài khoản, ví, cấu hình, báo cáo trên PostgreSQL thật. */
class AccountsConfigReportsFlowTest extends OrderFlowTestBase {

    @Autowired
    StaffOrderController staffOrders;
    @Autowired
    ReportController reports;
    @Autowired
    MachineInsightService insights;
    @Autowired
    UserService userService;
    @Autowired
    LoginEventService loginEvents;
    @Autowired
    WithdrawalService withdrawals;
    @Autowired
    StoreService store;

    private List<String> lookup(String q) {
        return staffOrders.lookup(q).stream().map(OrderViews.OrderView::getCode).toList();
    }

    /** HT2-16: một ô nhận mã đơn, số điện thoại (kiosk hoặc tài khoản) hoặc mấy số cuối. */
    @Test
    void staffFindOrdersByCodeOrPhone() {
        User u = users.findById(customer).orElseThrow();
        u.setPhone("+84907654321");
        users.saveAndFlush(u);
        Order account = order(Order.Service.WASH, in(-40));
        Order kiosk = order(Order.Service.WASH, in(-40));
        kiosk.setCustomerId(null);
        kiosk.setChannel(Order.Channel.KIOSK);
        kiosk.setGuestPhone("+84917654321");
        orders.saveAndFlush(kiosk);
        Order old = order(Order.Service.WASH, in(-40));
        jdbc.update("update orders set created_at = now() - interval '31 days' where id = ?", old.getId());

        assertThat(lookup(" " + account.getCode().toLowerCase() + " ")).containsExactly(account.getCode());
        assertThat(lookup("0907 654 321")).containsExactly(account.getCode());
        assertThat(lookup("+84 917.654.321")).containsExactly(kiosk.getCode());
        assertThat(lookup("7654321")).contains(account.getCode(), kiosk.getCode()).doesNotContain(old.getCode());
        assertThat(lookup(old.getCode())).containsExactly(old.getCode());
        assertThat(lookup("KHONGCO")).isEmpty();
        assertThatThrownBy(() -> lookup("321")).hasMessage("Nhập ít nhất 4 số cuối của số điện thoại");
        for (int i = 0; i < 25; i++) order(Order.Service.WASH, in(-40));
        assertThat(lookup("907654321")).hasSize(20);
    }

    private void paid(Order o, long amount, int minutesAgo) {
        orders.flush();
        UUID intent = UUID.randomUUID();
        jdbc.update("insert into payment_intents (id, order_id, purpose, amount, wallet_amount, status, expires_at, paid_at)"
                + " values (?, ?, 'FULL', ?, ?, 'PAID', now(), now())", intent, o.getId(), amount, amount);
        jdbc.update("insert into payments (id, payment_intent_id, receipt_no, order_id, method, amount, status, provider_reference, received_at)"
                        + " values (?, ?, ?, ?, 'PAYOS', ?, 'CAPTURED', ?, ?)", UUID.randomUUID(), intent,
                "T" + UUID.randomUUID().toString().substring(0, 12), o.getId(), amount, UUID.randomUUID().toString(),
                Timestamp.from(in(-minutesAgo)));
    }

    /** HT7-01: giảm giá tính một lần cho mỗi đơn đã thu; đơn hủy không tính; giá niêm yết − giảm giá = đã thu. */
    @Test
    void revenueShowsDiscountsOncePerPaidOrder() {
        ReportController.RevenueReport before = reports.revenue(null, null);
        Order sold = order(Order.Service.WASH, in(-40));
        sold.setDiscountAmount(6_000);
        orders.saveAndFlush(sold);
        paid(sold, 10_000, 3);
        paid(sold, 14_000, 2);
        Order cancelled = order(Order.Service.WASH, in(-40));
        cancelled.setDiscountAmount(5_000);
        cancelled.setStatus(Order.Status.CANCELLED);
        cancelled.setCancellationKind(Order.CancellationKind.CUSTOMER);
        cancelled.setCancelledAt(now);
        orders.saveAndFlush(cancelled);
        paid(cancelled, 7_000, 2);

        ReportController.RevenueReport r = reports.revenue(null, null);
        assertThat(r.getTotals().getDiscountVnd() - before.getTotals().getDiscountVnd()).isEqualTo(6_000);
        assertThat(r.getTotals().getListedVnd() - r.getTotals().getDiscountVnd()).isEqualTo(r.getTotals().getGrossVnd());
        assertThat(r.getDaily().stream().mapToLong(ReportController.DayRow::getDiscountVnd).sum())
                .isEqualTo(r.getTotals().getDiscountVnd());
    }

    /** HT7-06: trang máy và báo cáo cùng số lượt, lượt bỏ dở, mẻ giặt hộ, phút và tiền. */
    @Test
    void machinePageAndReportCountRunsTheSameWay() {
        run(OrderLeg.Status.DONE, -100, -70);
        run(OrderLeg.Status.INTERRUPTED, -60, -50);
        run(OrderLeg.Status.CANCELLED, -45, -40);
        Order laundry = order(Order.Service.LAUNDRY, null);
        jdbc.update("insert into laundry_jobs (order_id, stage, drop_off_deadline_at, price_per_kg, minimum_amount)"
                + " values (?, 'PROCESSING', now(), 20000, 60000)", laundry.getId());
        jdbc.update("insert into laundry_machine_runs (order_id, step, machine_id, authorization_id, status, cycle_minutes,"
                        + " authorized_until, started_at, expected_end_at, finished_at) values (?, 'WASHING', ?, ?, 'DONE', 30, ?, ?, ?, ?)",
                laundry.getId(), w1.getId(), UUID.randomUUID(), Timestamp.from(in(-35)), Timestamp.from(in(-35)),
                Timestamp.from(in(-5)), Timestamp.from(in(-5)));

        ReportController.MachineRow row = reports.revenue(null, null).getByMachine().stream()
                .filter(m -> m.getMachineId().equals(w1.getId())).findFirst().orElseThrow();
        MachineInsightService.Kpi kpi = insights.insight(w1.getId(), 30).getPeriod();
        assertThat(row.getRuns()).isEqualTo(4).isEqualTo(kpi.getRuns());
        assertThat(row.getInterrupted()).isEqualTo(2).isEqualTo(kpi.getInterrupted());
        assertThat(row.getAssistedRuns()).isEqualTo(1).isEqualTo(kpi.getAssistedRuns());
        assertThat(row.getRunMinutes()).isEqualTo(75).isEqualTo(kpi.getRunMinutes());
        assertThat(row.getRevenueVnd()).isEqualTo(30_000).isEqualTo(kpi.getRevenueVnd());
    }

    private void run(OrderLeg.Status status, int from, int to) {
        OrderLeg l = leg(order(Order.Service.WASH, in(from)), 1, w1, OrderLeg.Status.SCHEDULED, from, to);
        l.setStatus(status);
        l.setStartedAt(in(from));
        l.setFinishedAt(in(to));
        legs.saveAndFlush(l);
        if (l.getReservationId() != null) support.release(l);
        legs.saveAndFlush(l);
    }

    /** HT8-06/07: tin "không đến" nói lần thứ mấy và phạt tới khi nào; điều kiện đặt trước trả số lần và luật. */
    @Test
    void noShowNoticeCountsViolationsAndNamesThePenalty() {
        int threshold = store.settings().getViolationThreshold();
        for (int i = 1; i <= threshold; i++) {
            Order o = order(Order.Service.WASH, in(-20));
            o.setStatus(Order.Status.CONFIRMED);
            o.setCheckedInAt(null);
            orders.saveAndFlush(o);
            leg(o, 1, w1, OrderLeg.Status.SCHEDULED, -30, 10);
            booking.noShow(o.getId());
            assertThat(orders.findById(o.getId()).orElseThrow().getStatus()).isEqualTo(Order.Status.NO_SHOW);
            String body = jdbc.queryForObject("select payload->>'body' from notifications where user_id = ? and order_id = ?"
                    + " and type = 'ORDER_CANCELLED' and channel = 'IN_APP'", String.class, customer, o.getId());
            assertThat(body).contains("Đơn này đã tính 1 lần vi phạm: " + i + " lần trong ")
                    .contains(" ngày (ngưỡng " + threshold + " lần)");
            if (i < threshold) assertThat(body).doesNotContain("trả đủ tiền khi đặt trước tới");
            else assertThat(body).contains("trả đủ tiền khi đặt trước tới");
            assertThat(booking.terms(customer).getRecentViolations()).isEqualTo(i);
        }
        assertThat(booking.terms(customer).getPrepayFullUntil()).isNotNull();
    }

    /** HT8-12: tài khoản cửa hàng bị bắt đổi mật khẩu; khách thì không đặt hộ được mật khẩu. */
    @Test
    void storeAccountsMustChangeAPasswordSetByOthersAndCustomersGetALink() {
        UserDtos.UserView staff = userService.adminCreate(new UserDtos.CreateUser("Nhân viên thử", "lo5-" + UUID.randomUUID() + "@test.local",
                "0" + (900_000_000 + new java.util.Random().nextInt(99_999_999)), "MatKhau9", Set.of(Role.STAFF)));
        assertThat(staff.isMustChangePassword()).isTrue();
        assertThatThrownBy(() -> userService.adminResetPassword(customer, "MatKhau9", "Khách quên"))
                .satisfies(e -> assertThat(((BusinessException) e).code()).isEqualTo(ErrorCode.BAD_REQUEST))
                .hasMessageContaining("Gửi liên kết đặt lại mật khẩu");
        assertThat(users.findById(customer).orElseThrow().isMustChangePassword()).isFalse();
    }

    /** HT8-01/02: đếm theo email lạ; danh sách tài khoản biết ai đang tạm khóa và hết khi đổi mật khẩu. */
    @Test
    void loginLocksAreReadFromTheLoginLog() {
        String unknown = "La-" + UUID.randomUUID() + "@test.local";
        attempt(null, unknown.toLowerCase(), "UNKNOWN_EMAIL");
        assertThat(loginEvents.recentUnknownEmailFailures(" " + unknown.toUpperCase(), now.minusSeconds(60))).hasSize(1);
        String email = users.findById(customer).orElseThrow().getEmail();
        for (int i = 0; i < 5; i++) {
            attempt(customer, email, "WRONG_PASSWORD");
        }
        assertThat(loginEvents.lockedUntil(List.of(customer)).get(customer)).isAfter(Instant.now().plusSeconds(600));
        jdbc.update("update users set password_changed_at = now() + interval '1 second' where id = ?", customer);
        assertThat(loginEvents.lockedUntil(List.of(customer))).isEmpty();
    }

    /** Ghi thẳng: record() mở giao dịch riêng nên không thấy khách của test và không tự hoàn tác. */
    private void attempt(UUID userId, String email, String failure) {
        jdbc.update("insert into login_events (user_id, email, success, failure_reason, occurred_at) values (?, ?, false, ?, ?)",
                userId, email, failure, Timestamp.from(now));
    }

    /** HT6-05/06: khách chỉ xem biên lai của mình; danh sách "đã xử lý" mới trước. */
    @Test
    void processedWithdrawalsAreListedAndReceiptsStayPrivate() {
        jdbc.update("insert into wallets (user_id, balance, held_balance) values (?, 50000, 0) on conflict (user_id) do update set balance = 50000", customer);
        WithdrawalService.Request ten = new WithdrawalService.Request(10_000, "970436", "VCB", "0123456789", "An");
        UUID first = withdrawals.request(customer, ten).getId();
        UUID second = withdrawals.request(customer, ten).getId();
        withdrawals.cancel(customer, first);
        withdrawals.cancel(customer, second);
        jdbc.update("update wallet_withdrawals set processed_at = now() + interval '1 day' where id = ?", second);
        jdbc.update("update wallet_withdrawals set processed_at = now() + interval '1 hour' where id = ?", first);
        List<UUID> done = withdrawals.byStatus(Set.of(WalletWithdrawal.Status.COMPLETED, WalletWithdrawal.Status.REJECTED,
                WalletWithdrawal.Status.CANCELLED), 0, 20).map(WalletWithdrawal::getId).getContent();
        assertThat(done).startsWith(second, first);
        assertThatThrownBy(() -> withdrawals.proof(customer, first)).hasMessageContaining("biên lai");
        assertThatThrownBy(() -> withdrawals.proof(anotherCustomer(), first)).hasMessageContaining("biên lai");
    }

    /** HT7-09: danh sách đơn đang dùng dịch vụ có mã đơn và id để mở đúng đơn. */
    @Test
    void serviceImpactNamesTheOrders() {
        Order o = order(Order.Service.WASH, in(-40));
        leg(o, 1, w1, OrderLeg.Status.RUNNING, -30, 30);
        StoreDtos.ImpactItem item = store.serviceImpact("WASH").getInUse().stream()
                .filter(x -> x.getCode().equals(o.getCode())).findFirst().orElseThrow();
        assertThat(item.getOrderId()).isEqualTo(o.getId());
        assertThat(item.getState()).isEqualTo("Máy đang chạy");
    }
}
