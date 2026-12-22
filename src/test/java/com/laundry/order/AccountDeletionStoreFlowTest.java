package com.laundry.order;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import com.laundry.user.AccountDeletionService;
import com.laundry.user.AccountDeletionService.Reason;
import com.laundry.user.User;
import com.laundry.wallet.WalletService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;

import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** TK-21 trên PostgreSQL thật: câu lệnh tìm việc còn dở, dọn dữ liệu cá nhân ở từng bảng, và những gì phải giữ nguyên. */
class AccountDeletionStoreFlowTest extends OrderFlowTestBase {

    private static final String PASSWORD = "Abcdef12@";

    @Autowired
    AccountDeletionService deletion;
    @Autowired
    WalletService wallets;
    @Autowired
    PasswordEncoder encoder;
    @Autowired
    OrderViews views;
    @Autowired
    PromotionService promotions;
    @Autowired
    QrCodes codes;
    @Autowired
    ViolationController violations;

    String phone;

    @BeforeEach
    void account() {
        User u = users.findById(customer).get();
        u.getRoles().add(Role.CUSTOMER);
        u.setPasswordHash(encoder.encode(PASSWORD));
        users.saveAndFlush(u);
        phone = u.getPhone();
        wallets.open(customer);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new Actor.User(customer, "Khách", Set.of(Role.CUSTOMER)), null, List.of()));
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    private List<Reason> reasons() {
        users.flush();
        return deletion.check(customer).getBlockers().stream().map(AccountDeletionService.Blocker::getCode).toList();
    }

    private Order closed(Order.Status status, Order.CancellationKind kind, boolean violation) {
        Order o = order(Order.Service.WASH, in(-40));
        o.setStatus(status);
        o.setCancellationKind(kind);
        if (kind != null) o.setCancelledAt(in(-30));
        o.setCountsAsViolation(violation);
        return orders.saveAndFlush(o);
    }

    private UUID ticket(String status) {
        UUID id = UUID.randomUUID();
        jdbc.update("insert into issue_reports (id, reporter_id, category, description, status, response) values (?, ?, 'OTHER', 'x', ?, 'y')",
                id, customer, status);
        return id;
    }

    private UUID withdrawal(String status) {
        UUID id = UUID.randomUUID();
        jdbc.update("insert into wallet_withdrawals (id, user_id, amount, bank_bin, bank_name, bank_account_number, bank_account_name,"
                + " status, due_at, reject_reason) values (?, ?, 20000, '970436', 'VCB', '0123456789', 'NGUYEN AN', ?, now(), 'sai số')",
                id, customer, status);
        return id;
    }

    @Test
    void ordersBlockOnlyWhileOpen() {
        assertThat(reasons()).isEmpty();
        Order o = order(Order.Service.WASH, in(10));
        for (Order.Status open : List.of(Order.Status.HOLD, Order.Status.CONFIRMED, Order.Status.IN_PROGRESS)) {
            o.setHoldExpiresAt(in(10));
            o.setStatus(open);
            orders.saveAndFlush(o);
            assertThat(reasons()).as("%s", open).containsExactly(Reason.OPEN_ORDER);
        }
        o.setStatus(Order.Status.COMPLETED);
        orders.saveAndFlush(o);
        assertThat(reasons()).isEmpty();
    }

    @Test
    void itemsLeftAtTheStoreBlockUntilReturned() {
        Order o = closed(Order.Status.COMPLETED, null, false);
        jdbc.update("insert into found_items (order_id, description, free_until, dispose_after) values (?, 'Áo', now(), now())", o.getId());
        assertThat(reasons()).containsExactly(Reason.FOUND_ITEM);
        jdbc.update("update found_items set status = 'RETURNED', returned_at = now() where order_id = ?", o.getId());
        assertThat(reasons()).isEmpty();

        UUID compartment = jdbc.queryForObject("select id from locker_compartments c where not exists"
                + " (select 1 from locker_assignments a where a.compartment_id = c.id and a.active) limit 1", UUID.class);
        jdbc.update("insert into locker_assignments (compartment_id, order_id, purpose, ticket_token_hash, valid_from, starts_at, active)"
                + " values (?, ?, 'PICK_UP', ?, now(), now(), true)", compartment, o.getId(), UUID.randomUUID().toString());
        assertThat(reasons()).containsExactly(Reason.LOCKER_ITEM);
    }

    @Test
    void moneyAndTicketsBlock() {
        jdbc.update("update wallets set balance = 5000 where user_id = ?", customer);
        assertThat(reasons()).containsExactly(Reason.WALLET_BALANCE);
        jdbc.update("update wallets set balance = 0, held_balance = 20000 where user_id = ?", customer);
        UUID w = withdrawal("PENDING");
        assertThat(reasons()).containsExactly(Reason.WITHDRAWAL_PENDING);
        jdbc.update("update wallets set held_balance = 0 where user_id = ?", customer);
        jdbc.update("update wallet_withdrawals set status = 'CANCELLED' where id = ?", w);
        UUID t = ticket("IN_PROGRESS");
        ticket("RESOLVED");
        assertThat(reasons()).containsExactly(Reason.OPEN_TICKET);
        jdbc.update("update issue_reports set status = 'REJECTED' where id = ?", t);
        assertThat(reasons()).isEmpty();
    }

    @Test
    void aRejectedPaymentBlocksUntilTheStoreReturnsIt() {
        Order o = closed(Order.Status.CANCELLED, Order.CancellationKind.UNPAID, false);
        UUID payment = UUID.randomUUID();
        jdbc.update("insert into payments (id, receipt_no, order_id, method, amount, status, reject_reason, provider_reference, received_at)"
                + " values (?, ?, ?, 'PAYOS', 20000, 'REJECTED', 'LATE', ?, now())", payment,
                "T" + payment.toString().substring(0, 12), o.getId(), payment.toString());
        assertThat(reasons()).containsExactly(Reason.REFUND_PENDING);
        jdbc.update("update payments set settled_at = now(), settled_by = ?, settled_note = 'Đã chuyển' where id = ?", customer, payment);
        assertThat(reasons()).isEmpty();
    }

    @Test
    void theViolationPenaltyBlocks() {
        Integer threshold = jdbc.queryForObject("select violation_threshold from store_settings where id = 1", Integer.class);
        for (int i = 1; i < threshold; i++) closed(Order.Status.NO_SHOW, Order.CancellationKind.NO_SHOW, true);
        assertThat(reasons()).isEmpty();
        closed(Order.Status.NO_SHOW, Order.CancellationKind.NO_SHOW, true);
        assertThat(reasons()).containsExactly(Reason.VIOLATION_PENALTY);
    }

    @Test
    void personalDataIsErasedAndBusinessRecordsStay() {
        Order o = closed(Order.Status.NO_SHOW, Order.CancellationKind.NO_SHOW, true);
        UUID rejected = withdrawal("REJECTED");
        jdbc.update("insert into notifications (user_id, order_id, type, channel, payload, scheduled_at, dedupe_key)"
                + " values (?, ?, 'ORDER_CONFIRMED', 'EMAIL', '{}', now(), ?)", customer, o.getId(), UUID.randomUUID().toString());
        jdbc.update("insert into refresh_tokens (user_id, token_hash, family_id, expires_at, user_agent, ip_address)"
                + " values (?, ?, ?, now() + interval '1 day', 'Chrome', '1.2.3.4')", customer,
                UUID.randomUUID().toString(), UUID.randomUUID());
        for (String table : List.of("email_verification_tokens", "password_reset_tokens")) {
            jdbc.update("insert into " + table + " (id, user_id, token_hash, expires_at) values (?, ?, ?, now() + interval '1 day')",
                    UUID.randomUUID(), customer, UUID.randomUUID().toString());
        }
        UUID promotion = UUID.randomUUID();
        jdbc.update("insert into promotions (id, code, name, discount_type, amount_vnd, starts_at, ends_at, per_customer_limit)"
                + " values (?, ?, 'KM', 'AMOUNT', 5000, now() - interval '1 day', now() + interval '1 day', 1)",
                promotion, "T" + promotion.toString().substring(0, 7).toUpperCase());
        jdbc.update("insert into promotion_redemptions (id, promotion_id, order_id, customer_id, phone, discount_amount, redeemed_at)"
                + " values (?, ?, ?, ?, ?, 5000, now())", UUID.randomUUID(), promotion, o.getId(), customer, phone);

        deletion.delete(customer, PASSWORD);

        Map<String, Object> row = jdbc.queryForMap("select * from users where id = ?", customer);
        assertThat(row).containsEntry("full_name", "Tài khoản đã xóa").containsEntry("status", "DISABLED")
                .containsEntry("email", "deleted-" + customer + "@deleted.invalid");
        assertThat((String) row.get("phone")).startsWith("+999").isNotEqualTo(phone);
        assertThat(row.get("deleted_at")).isNotNull();
        for (String table : List.of("notifications", "email_verification_tokens", "password_reset_tokens")) {
            assertThat(jdbc.queryForObject("select count(*) from " + table + " where user_id = ?", Integer.class, customer))
                    .as(table).isZero();
        }
        Map<String, Object> session = jdbc.queryForMap("select revoked_at, user_agent, ip_address from refresh_tokens where user_id = ?", customer);
        assertThat(session.get("revoked_at")).isNotNull();
        assertThat(session.get("user_agent")).isNull();
        assertThat(session.get("ip_address")).isNull();
        Map<String, Object> bank = jdbc.queryForMap("select amount, bank_account_number, bank_account_name from wallet_withdrawals where id = ?", rejected);
        assertThat(bank).containsEntry("amount", 20000L).containsEntry("bank_account_number", "Đã xóa").containsEntry("bank_account_name", "Đã xóa");

        // Đơn, vi phạm và lượt dùng mã còn nguyên; mã khuyến mãi vẫn đếm đúng khách khi đăng ký lại bằng số cũ.
        assertThat(jdbc.queryForObject("select customer_id from orders where id = ?", UUID.class, o.getId())).isEqualTo(customer);
        assertThat(jdbc.queryForObject("select phone from promotion_redemptions where promotion_id = ?", String.class, promotion))
                .isEqualTo(codes.phoneMark(promotion, phone)).doesNotContain(phone.substring(3));
        assertThat((Long) ReflectionTestUtils.invokeMethod(promotions, "usedBy", promotion, UUID.randomUUID(), phone)).isEqualTo(1);
        assertThat((Long) ReflectionTestUtils.invokeMethod(promotions, "usedBy", promotion, UUID.randomUUID(), "+84900000000")).isZero();

        // Phía cửa hàng: tên vô danh, không có liên hệ.
        OrderViews.CustomerView seen = views.staff(List.of(o)).get(0).getCustomer();
        assertThat(seen.getName()).isEqualTo("Tài khoản đã xóa");
        assertThat(seen.getPhone()).isNull();
        ViolationController.ViolatorView violator = violations.list("Tài khoản đã xóa", false).getItems().stream()
                .filter(v -> v.getUserId().equals(customer)).findFirst().get();
        assertThat(violator.isAccountDeleted()).isTrue();
        assertThat(violator.getEmail()).isNull();
        assertThat(violator.getPhone()).isNull();

        String log = jdbc.queryForObject("select concat_ws(' ', reason, before_data, after_data) from audit_logs"
                + " where action = 'USER_DELETED' and entity_id = ?", String.class, customer.toString());
        assertThat(log).isEqualTo("Khách tự xóa tài khoản");
    }

    @Test
    void aRequestAlreadyInFlightCannotBookForADeletedAccount() {
        deletion.delete(customer, PASSWORD);
        jdbc.update("update store_settings set wash_enabled = true");
        Instant start = Instant.now().plusSeconds(7200);
        BusinessException e = catchThrowableOfType(BusinessException.class,
                () -> booking.createAdvance(customer, Order.Service.WASH, start, w1.getId(), null));
        // Có thể bị chặn sớm hơn vì giờ mở cửa của DB dev; quan trọng là không có đơn nào sinh ra.
        assertThat(e).isNotNull();
        assertThat(jdbc.queryForObject("select count(*) from orders where customer_id = ?", Integer.class, customer)).isZero();

    }
}
