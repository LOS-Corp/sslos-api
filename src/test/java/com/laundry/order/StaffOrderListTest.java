package com.laundry.order;

import com.laundry.assisted.LaundryJob;
import com.laundry.assisted.LaundryMachineRun;
import com.laundry.assisted.LaundryMachineRunRepository;
import com.laundry.assisted.LaundryService;
import com.laundry.assisted.LockerAssignment;
import com.laundry.assisted.LockerAssignmentRepository;
import com.laundry.device.DeviceCommandService;
import com.laundry.issue.IssueReport;
import com.laundry.issue.IssueReportRepository;
import com.laundry.machine.Machine;
import com.laundry.payment.PaymentIntent;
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
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** Lô 10 (F9): danh sách đơn của nhân viên đọc gộp, nội dung từng đơn y như đường chi tiết. */
class StaffOrderListTest extends OrderFlowTestBase {

    /** Ngày không có đơn nào khác. */
    static final LocalDate DAY = LocalDate.of(2041, 3, 5);
    static final String GUEST = "+84977000111";

    @Autowired
    StaffOrderController api;
    @Autowired
    LaundryService laundry;
    @Autowired
    LaundryMachineRunRepository machineRuns;
    @Autowired
    LockerAssignmentRepository assignments;
    @Autowired
    PaymentService payments;
    @Autowired
    IssueReportRepository issues;
    @Autowired
    VoucherRepository vouchers;
    @Autowired
    EntityManager em;
    @Autowired
    ObjectMapper mapper;

    final UUID kg = UUID.randomUUID();
    final UUID lockerId = UUID.randomUUID();
    private int sets;
    private int minute;

    @BeforeEach
    void storeAndStaff() {
        jdbc.update("update lockers set admin_status = 'MAINTENANCE'");
        jdbc.update("update locker_assignments set active = false where active and purpose = 'FOUND_ITEM'");
        jdbc.update("update store_settings set laundry_service_enabled = true, laundry_storage_fee_per_day = 10000,"
                + " laundry_free_storage_hours = 24, laundry_min_weight_kg = 3, laundry_express_fee_vnd = 0, checkout_reward_enabled = true");
        jdbc.update("update laundry_price_items set active = false, base = false");
        jdbc.update("insert into laundry_price_items (id, code, name, category, unit_price, base) values (?, 'T-KG', 'Đồ thường', 'PER_KG', 20000, true)", kg);
        jdbc.update("insert into lockers (id, code, name) values (?, 'T9', 'Tủ test')", lockerId);
        for (int no = 1; no <= 12; no++) {
            jdbc.update("insert into locker_compartments (locker_id, compartment_no, door_closed, unlocked, state_updated_at)"
                    + " values (?, ?, true, false, now())", lockerId, no);
        }
        jdbc.update("insert into devices (id, device_type, public_key, key_fingerprint, link_state, locker_id)"
                + " values ('ESP-0000000000F9', 'LOCKER', 'k', 'TEST', 'BOUND', ?)", lockerId);
        when(devices.isLockerOnline(lockerId)).thenReturn(true);
        when(devices.lockerTarget(any())).thenReturn(new DeviceCommandService.Target("ESP-0000000000F9", "T9"));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new Actor.User(customer, "nv@test.local", Set.of(Role.STAFF)), null, List.of()));
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    // ---- Kiểm thử

    @Test
    void theNumberOfQueriesDoesNotGrowWithTheNumberOfOrders() {
        int orders = everyKind().size();
        flush();
        List<String> one = sqlOf(() -> assertThat(api.list(DAY, null)).hasSize(orders));
        everyKind();
        everyKind();
        flush();
        List<String> three = sqlOf(() -> assertThat(api.list(DAY, null)).hasSize(3 * orders));
        assertThat(three.size()).as("%d đơn: %d câu, %d đơn: %d câu\n%s", orders, one.size(), 3 * orders, three.size(), byTable(three))
                .isEqualTo(one.size());
    }

    @Test
    void everyOrderInTheListIsTheSameAsItsDetail() {
        Map<String, Order> kinds = everyKind();
        Map<String, Order> again = everyKind();
        flush();
        List<String> list = new ArrayList<>();
        for (OrderViews.OrderView v : api.list(DAY, null)) list.add(json(v));
        List<String> details = new ArrayList<>();
        for (Map<String, Order> set : List.of(kinds, again)) {
            for (Order o : set.values()) {
                flush();
                details.add(json(api.get(o.getId()).getOrder()));
            }
        }
        // Đơn được tạo theo giờ bắt đầu tăng dần, cũng là thứ tự của danh sách.
        assertThat(list).containsExactlyElementsOf(details);
    }

    @Test
    void everyOrderKeepsItsOwnData() {
        Map<String, Order> kinds = everyKind();
        everyKind();
        flush();
        Map<UUID, OrderViews.OrderView> seen = new LinkedHashMap<>();
        for (OrderViews.OrderView v : api.list(DAY, null)) seen.put(v.getId(), v);
        java.util.function.Function<String, OrderViews.OrderView> of = k -> seen.get(kinds.get(k).getId());

        assertThat(of.apply("giặt").getLegs()).singleElement()
                .satisfies(l -> assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.RUNNING));
        assertThat(of.apply("giặt").getCustomer().isRegistered()).isTrue();
        assertThat(of.apply("sấy thêm phút").getLegs().get(0).getExtras()).extracting(OrderViews.ExtraMinutesView::getMinutes)
                .containsExactly(10, 15);
        assertThat(of.apply("giặt + sấy").getLegs()).extracting(OrderViews.LegView::getLegNo).containsExactly(1, 2);
        assertThat(of.apply("giặt + sấy").getLegs().get(0).getUnloadDeadlineAt()).isNotNull();
        assertThat(of.apply("giặt hộ").getLaundry()).satisfies(l -> {
            assertThat(l.getItems()).hasSize(1);
            assertThat(l.getTickets()).singleElement().satisfies(t -> {
                assertThat(t.getCompartment()).startsWith("T9-");
                assertThat(t.getDoorClosed()).isTrue();
            });
            assertThat(l.getPhotos()).extracting(p -> p.getNote()).containsExactly("ảnh 1", "ảnh 2");
            assertThat(l.getMachineRuns()).hasSize(2);
        });
        assertThat(of.apply("mã đổi thưởng").getVoucherCode()).startsWith("SACH-");
        assertThat(of.apply("mã khuyến mãi").getVoucherCode()).startsWith("KM");
        assertThat(of.apply("hoàn tiền").getRefund()).satisfies(r -> {
            assertThat(r.getRefundedAmount()).isEqualTo(12_000);
            assertThat(r.getItems()).hasSize(1);
            assertThat(r.getRequest()).isNotNull();
        });
        assertThat(of.apply("hoàn tiền").getReceipts()).hasSize(2);
        assertThat(of.apply("gián đoạn").getLegs().get(0).getStatus()).isEqualTo(OrderLeg.Status.INTERRUPTED);
        assertThat(of.apply("đồ bỏ quên").getFoundItems()).extracting(FoundItemService.CustomerView::getDescription)
                .containsExactly("Áo khoác", "Khăn");
        assertThat(of.apply("đồ bỏ quên").getFoundItems().get(1).getCompartment()).startsWith("T9-");
        assertThat(of.apply("đồ bỏ quên").isCheckoutRewardable()).isFalse();
        assertThat(of.apply("khách vãng lai").getCustomer().isRegistered()).isFalse();
        assertThat(of.apply("khách vãng lai").getCustomer().getPhone()).isEqualTo(GUEST);
        assertThat(of.apply("khách vãng lai").isCheckoutRewardable()).isFalse();
        assertThat(of.apply("phiếu thu đang chờ").getPendingPayment()).isNotNull();
        assertThat(of.apply("giặt").getPendingPayment()).isNull();
        assertThat(of.apply("giữ vì máy lỗi").getLegs().get(0).getFaultHoldUntil()).isNotNull();
        assertThat(of.apply("giữ vì máy lỗi").getLegs().get(0).getFaultHoldNote()).contains("đang gặp sự cố");
        assertThat(of.apply("máy đã hoạt động lại").getLegs().get(0).getFaultHoldUntil()).isNull();
        assertThat(of.apply("giặt").isCheckoutRewardable()).isTrue();
    }

    /** Tra theo số điện thoại (mới nhất trước) và "cần xử lý" (giờ muộn nhất trước) dùng chung phần dựng, giữ thứ tự. */
    @Test
    void lookupAndAttentionKeepTheirOrder() {
        List<Order> guests = new ArrayList<>();
        List<Order> broken = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Map<String, Order> set = everyKind();
            guests.add(0, set.get("khách vãng lai"));
            broken.add(0, set.get("gián đoạn"));
        }
        flush();
        for (int i = 0; i < 3; i++) {
            jdbc.update("update orders set created_at = ? where id = ?", Timestamp.from(in(-i)), guests.get(i).getId());
        }
        em.clear();
        assertThat(api.lookup(GUEST.substring(1))).extracting(OrderViews.OrderView::getId)
                .containsExactlyElementsOf(guests.stream().map(Order::getId).toList());
        List<UUID> own = broken.stream().map(Order::getId).toList();
        assertThat(api.attention(1)).extracting(OrderViews.OrderView::getId).filteredOn(own::contains).containsExactlyElementsOf(own);
    }

    // ---- Dựng dữ liệu

    private void flush() {
        em.flush();
        em.clear();
    }

    private String json(Object o) {
        return mapper.writeValueAsString(o);
    }

    /** Số câu theo bảng, để biết câu nào còn lặp khi kiểm thử trượt. */
    private static String byTable(List<String> sql) {
        Map<String, Integer> count = new java.util.TreeMap<>();
        java.util.regex.Pattern from = java.util.regex.Pattern.compile("(?i)\\bfrom\\s+(\\w+)");
        for (String s : sql) {
            java.util.regex.Matcher m = from.matcher(s);
            count.merge(m.find() ? m.group(1) : s, 1, Integer::sum);
        }
        return count.toString();
    }

    /** Mỗi loại một đơn, mỗi đơn một máy riêng. */
    Map<String, Order> everyKind() {
        sets++;
        customer = anotherCustomer();   // mỗi khách chỉ được giữ một đơn chờ trả tiền
        Map<String, Order> all = new LinkedHashMap<>();
        Order o;

        o = one(all, "giặt", Order.Service.WASH);
        OrderLeg l = leg(o, 1, washer("A"), OrderLeg.Status.RUNNING, -10, 50);
        l.setStartedAt(in(-10));
        l.setExpectedEndAt(in(20));
        pay(o, 30_000, true, -40);

        o = one(all, "sấy thêm phút", Order.Service.DRY);
        l = leg(o, 1, dryer("B"), OrderLeg.Status.RUNNING, -10, 80);
        l.setStartedAt(in(-10));
        l.setExpectedEndAt(in(55));
        l.setExtraMinutes(25);
        legs.saveAndFlush(l);
        extension(l, 15, "FAILED", -4);
        extension(l, 10, "APPLIED", -6);
        extension(l, 20, "PENDING_PAYMENT", -1);

        o = one(all, "giặt + sấy", Order.Service.WASH_DRY);
        Machine shared = washer("C");
        l = leg(o, 1, shared, OrderLeg.Status.AWAITING_UNLOAD, -40, 3);
        l.setStartedAt(in(-40));
        l.setFinishedAt(in(-2));
        support.reserve(shared.getId(), in(4), in(40));
        l = leg(o, 2, dryer("C"), OrderLeg.Status.SCHEDULED, 0, 60);
        l.setStartDeadlineAt(in(8));

        o = laundry.create(customer, false, false, null);
        PaymentIntent paid = laundry.pay(customer, o.getId(), false);
        payments.onGatewayPaid(paid.getPayosOrderCode(), paid.getGatewayAmount(), "FT-" + paid.getPayosOrderCode(), null, null, null, null);
        laundry.confirmDroppedOff(o.getId(), "Tủ không ghi nhận");
        laundry.receive(o.getId());
        laundry.quote(o.getId(), new BigDecimal("4"), List.of(new LaundryService.QuoteItem(kg, new BigDecimal("4"))), null, null);
        o.setScheduledStartAt(next());
        all.put("giặt hộ", orders.saveAndFlush(o));
        run(o, LaundryJob.Step.WASHING, washer("D"));
        run(o, LaundryJob.Step.DRYING, dryer("D"));
        for (int i = 2; i >= 1; i--) photo(o, "ảnh " + i, i);

        o = one(all, "mã đổi thưởng", Order.Service.WASH);
        leg(o, 1, washer("E"), OrderLeg.Status.SCHEDULED, 5, 60);
        o.setVoucherId(voucher(o, "USED", o.getId(), null));
        o.setDiscountAmount(5_000);

        o = one(all, "mã khuyến mãi", Order.Service.WASH);
        leg(o, 1, washer("F"), OrderLeg.Status.SCHEDULED, 5, 60);
        UUID promotion = UUID.randomUUID();
        jdbc.update("insert into promotions (id, code, name, discount_type, amount_vnd, starts_at, ends_at)"
                + " values (?, ?, 'Khuyến mãi test', 'AMOUNT', 5000, now(), now() + interval '1 day')", promotion, "KMTEST" + sets);
        o.setPromotionId(promotion);
        o.setDiscountAmount(5_000);

        o = one(all, "hoàn tiền", Order.Service.WASH);
        o.setStatus(Order.Status.CANCELLED);
        o.setCancellationKind(Order.CancellationKind.STORE_FAULT);
        o.setCancelReason("Máy hỏng");
        o.setCancelledAt(in(-5));
        leg(o, 1, washer("G"), OrderLeg.Status.CANCELLED, 5, 60);
        pay(o, 30_000, true, -40);
        pay(o, 9_000, false, -20);
        IssueReport closed = refundIssue(o, IssueReport.Status.RESOLVED);
        jdbc.update("insert into issue_compensations (id, issue_id, amount, method, note, decided_by, decided_at)"
                + " values (?, ?, 12000, 'WALLET', 'Hoàn', ?, now())", UUID.randomUUID(), closed.getId(), customer);

        o = one(all, "gián đoạn", Order.Service.WASH);
        l = leg(o, 1, washer("H"), OrderLeg.Status.INTERRUPTED, -20, 40);
        l.setStartedAt(in(-20));
        l.setInterruptionReason("Nhân viên dừng máy");

        o = one(all, "đồ bỏ quên", Order.Service.WASH);
        Machine left = washer("I");
        l = leg(o, 1, left, OrderLeg.Status.AWAITING_UNLOAD, -60, -1);
        l.setStartedAt(in(-60));
        l.setFinishedAt(in(-20));
        foundItem(o, left, "Khăn", "STORED", -5, ticket(o));
        foundItem(o, left, "Áo khoác", "STORED", -9, null);
        foundItem(o, left, "Vớ", "DISPOSED", -12, null);

        o = one(all, "khách vãng lai", Order.Service.WASH);
        o.setChannel(Order.Channel.KIOSK);
        o.setCustomerId(null);
        o.setGuestPhone(GUEST);
        leg(o, 1, washer("J"), OrderLeg.Status.SCHEDULED, 5, 60);
        voucher(o, "REVOKED", null, o.getId());

        o = one(all, "phiếu thu đang chờ", Order.Service.WASH);
        o.setStatus(Order.Status.HOLD);
        o.setHoldExpiresAt(in(4));
        o.setPaidAmount(0);
        leg(o, 1, washer("K"), OrderLeg.Status.SCHEDULED, 5, 60);
        intent(o, 30_000, "CANCELLED", -3);
        intent(o, 30_000, "PENDING", -1);

        for (String kind : List.of("giữ vì máy lỗi", "máy đã hoạt động lại")) {
            o = one(all, kind, Order.Service.WASH);
            Machine m = washer(kind.startsWith("giữ") ? "L" : "M");
            l = leg(o, 1, m, OrderLeg.Status.SCHEDULED, 120, 180);
            m.setAdminStatus(Machine.AdminStatus.MAINTENANCE);
            m.setStatusReason("Bo báo lỗi");
            machines.saveAndFlush(m);
            event(o, l, FaultHold.HELD);
            if (!kind.startsWith("giữ")) event(o, l, FaultHold.OVER);
        }
        for (Order x : all.values()) orders.saveAndFlush(x);
        legs.flush();
        return all;
    }

    private Instant next() {
        return DAY.atTime(8, 0).atZone(ZoneId.of("Asia/Ho_Chi_Minh")).toInstant().plusSeconds(60L * minute++);
    }

    private Order one(Map<String, Order> all, String kind, Order.Service service) {
        Order o = order(service, in(10));
        o.setScheduledStartAt(next());
        all.put(kind, o);
        return o;
    }

    private Machine washer(String name) {
        return machine("F9W" + name + sets, Machine.Type.WASHER, 30);
    }

    private Machine dryer(String name) {
        return machine("F9D" + name + sets, Machine.Type.DRYER, 40);
    }

    private UUID intent(Order o, long amount, String status, int minutes) {
        UUID id = UUID.randomUUID();
        orders.flush();
        jdbc.update("insert into payment_intents (id, order_id, purpose, amount, wallet_amount, status, checkout_url, expires_at, created_at)"
                + " values (?, ?, 'FULL', ?, ?, ?, 'https://pay.test/x', ?, ?)", id, o.getId(), amount, amount, status,
                Timestamp.from(in(5)), Timestamp.from(in(minutes)));
        return id;
    }

    private void pay(Order o, long amount, boolean captured, int minutes) {
        jdbc.update("insert into payments (id, receipt_no, order_id, payment_intent_id, method, amount, status, reject_reason, received_at)"
                + " values (?, ?, ?, ?, 'WALLET', ?, ?, ?, ?)", UUID.randomUUID(), "F9" + UUID.randomUUID().toString().substring(0, 12),
                o.getId(), intent(o, amount, captured ? "PAID" : "EXPIRED", minutes), amount, captured ? "CAPTURED" : "REJECTED",
                captured ? null : "LATE", Timestamp.from(in(minutes)));
    }

    private void extension(OrderLeg l, int minutes, String status, int at) {
        jdbc.update("insert into dryer_extensions (id, order_leg_id, minutes, price_amount, status, created_at) values (?, ?, ?, 5000, ?, ?)",
                UUID.randomUUID(), l.getId(), minutes, status, Timestamp.from(in(at)));
    }

    private void run(Order o, LaundryJob.Step step, Machine m) {
        LaundryMachineRun r = new LaundryMachineRun();
        r.setOrderId(o.getId());
        r.setStep(step);
        r.setMachineId(m.getId());
        r.setReservationId(support.reserve(m.getId(), in(-10), in(30)).getId());
        r.setAuthorizationId(UUID.randomUUID());
        r.setCycleMinutes(30);
        r.setAuthorizedUntil(in(5));
        r.setStatus(LaundryMachineRun.Status.RUNNING);
        r.setStartedAt(in(-10));
        machineRuns.saveAndFlush(r);
        jdbc.update("update laundry_machine_runs set created_at = ? where id = ?",
                Timestamp.from(in(step == LaundryJob.Step.WASHING ? -30 : -10)), r.getId());
    }

    private void photo(Order o, String note, int minutes) {
        jdbc.update("insert into attachments (id, owner_type, owner_id, purpose, storage_key, content_type, size_bytes, sha256, note, created_at)"
                + " values (?, 'LAUNDRY_JOB', ?, 'INTAKE_PHOTO', ?, 'image/jpeg', 10, 'x', ?, ?)", UUID.randomUUID(), o.getId(),
                "f9/" + UUID.randomUUID(), note, Timestamp.from(in(minutes)));
    }

    /** {@code source}: đơn được thưởng mã này. */
    private UUID voucher(Order o, String status, UUID usedBy, UUID source) {
        UUID id = UUID.randomUUID();
        orders.flush();
        jdbc.update("insert into vouchers (id, code, amount, status, source_order_id, issued_at, activated_at, expires_at, used_order_id, used_at,"
                + " revoked_at) values (?, ?, 5000, ?, ?, now(), now(), now() + interval '1 day', ?, ?, ?)", id,
                "SACH" + UUID.randomUUID().toString().substring(0, 6).toUpperCase(), status, source, usedBy,
                usedBy == null ? null : Timestamp.from(now), "REVOKED".equals(status) ? Timestamp.from(now) : null);
        return id;
    }

    private IssueReport refundIssue(Order o, IssueReport.Status status) {
        IssueReport r = new IssueReport();
        r.setReporterId(customer);
        r.setCategory(IssueReport.Category.REFUND);
        r.setOrderId(o.getId());
        r.setDescription("Hoàn tiền");
        r.setSuggestedAmount(30_000L);
        r.setStatus(status);
        r.setResponse("Đã hoàn");
        return issues.saveAndFlush(r);
    }

    private LockerAssignment ticket(Order o) {
        LockerAssignment a = new LockerAssignment();
        a.setOrderId(o.getId());
        a.setPurpose(LockerAssignment.Purpose.FOUND_ITEM);
        a.setCompartmentId(jdbc.queryForObject("select c.id from locker_compartments c where c.locker_id = ? and not exists (select 1 from"
                + " locker_assignments x where x.compartment_id = c.id) order by compartment_no desc limit 1", UUID.class, lockerId));
        a.setTicketTokenHash(UUID.randomUUID().toString());
        a.setStartsAt(in(-30));
        a.setValidFrom(in(-30));
        a.setActive(true);
        return assignments.saveAndFlush(a);
    }

    private void foundItem(Order o, Machine m, String what, String status, int at, LockerAssignment place) {
        jdbc.update("insert into found_items (id, order_id, machine_id, description, status, found_at, free_until, dispose_after,"
                + " disposal_method, locker_assignment_id, locker_stored_at) values (?, ?, ?, ?, ?, ?, now(), now(), ?, ?, ?)", UUID.randomUUID(),
                o.getId(), m.getId(), what, status, Timestamp.from(in(at)), "DISPOSED".equals(status) ? "DISCARDED" : null,
                place == null ? null : place.getId(), place == null ? null : Timestamp.from(now));
    }

    private void event(Order o, OrderLeg l, String type) {
        jdbc.update("insert into order_events (order_id, event_type, data, actor_type) values (?, ?, ?::jsonb, 'SYSTEM')", o.getId(), type,
                "{\"legNo\": " + l.getLegNo() + ", \"machineId\": \"" + l.getMachineId() + "\"}");
    }
}
