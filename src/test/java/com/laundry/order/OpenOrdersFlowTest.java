package com.laundry.order;

import com.laundry.security.Actor;
import com.laundry.security.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Test mù vòng 2, đợt 2: đơn còn mở của khách (VK-01) và đơn cần xử lý của nhân viên (VN-07) trên PostgreSQL thật. */
class OpenOrdersFlowTest extends OrderFlowTestBase {

    @Autowired
    OrderControllers.CustomerOrderController customerApi;
    @Autowired
    StaffOrderController staffApi;
    @Autowired
    FoundItemRepository items;

    @BeforeEach
    void signInAsCustomer() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new Actor.User(customer, "Khách", Set.of(Role.CUSTOMER)), null, List.of()));
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    private Order saved(Order.Status status) {
        Order o = order(Order.Service.WASH, in(-40));
        o.setStatus(status);
        if (status == Order.Status.HOLD) o.setHoldExpiresAt(in(5));
        if (status == Order.Status.CANCELLED) o.setCancellationKind(Order.CancellationKind.STORE_FAULT);
        return orders.saveAndFlush(o);
    }

    private Order created(Order.Status status, int daysAgo) {
        Order o = saved(status);
        jdbc.update("update orders set created_at = ? where id = ?", Timestamp.from(in(-daysAgo * 1440)), o.getId());
        return o;
    }

    private Order drumCheck(Order.Status status, Instant checkedAt) {
        Order o = created(status, 30);
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.DONE, -30, -20);
        support.reservation(l).setActive(false);
        l.setDrumCheckDueAt(in(-20));
        l.setDrumCheckedAt(checkedAt);
        legs.saveAndFlush(l);
        return o;
    }

    private Order kept(FoundItem.Status status) {
        Order o = created(Order.Status.CANCELLED, 50);
        FoundItem f = new FoundItem();
        f.setOrderId(o.getId());
        f.setMachineId(w1.getId());
        f.setDescription("Quần áo (1)");
        f.setStorageLocation("Kệ A");
        f.setStatus(status);
        f.setFoundAt(in(-60));
        f.setFoundBy(customer);
        f.setFreeUntil(in(1440));
        f.setDisposeAfter(in(1440));
        items.saveAndFlush(f);
        return o;
    }

    @Test
    void openOrdersComeBackEvenBehindMoreThanAPageOfNewerOnes() {
        Order hold = created(Order.Status.HOLD, 57);
        Order confirmed = created(Order.Status.CONFIRMED, 58);
        Order running = created(Order.Status.IN_PROGRESS, 59);
        Order drum = drumCheck(Order.Status.COMPLETED, null);
        Order stored = kept(FoundItem.Status.STORED);
        drumCheck(Order.Status.COMPLETED, in(-5));
        drumCheck(Order.Status.CANCELLED, null);
        kept(FoundItem.Status.RETURNED);
        for (int i = 0; i < 55; i++) created(Order.Status.COMPLETED, 1);
        UUID me = customer;
        customer = anotherCustomer();
        Order someoneElses = created(Order.Status.IN_PROGRESS, 0);
        customer = me;

        assertThat(customerApi.mine(0, 50).getItems()).extracting(OrderViews.OrderView::getId).doesNotContain(running.getId());
        assertThat(customerApi.stillOpen()).extracting(OrderViews.OrderView::getId)
                .containsExactly(hold.getId(), confirmed.getId(), running.getId(), drum.getId(), stored.getId())
                .doesNotContain(someoneElses.getId());
    }

    private Order interrupted(Order.Status status) {
        Order o = saved(status);
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.INTERRUPTED, -30, -20);
        support.reservation(l).setActive(false);
        return o;
    }

    private Order activationExpired(Order.Status status) {
        Order o = interrupted(status);
        OrderLeg l = legs.findByOrderIdOrderByLegNo(o.getId()).get(0);
        l.setStatus(OrderLeg.Status.ACTIVATED);
        l.setActivationExpiresAt(in(-5));
        legs.saveAndFlush(l);
        return o;
    }

    @Test
    void onlyOpenOrdersNeedStaffAttention() {
        Order open = interrupted(Order.Status.IN_PROGRESS);
        Order waiting = activationExpired(Order.Status.CONFIRMED);
        Order cancelled = interrupted(Order.Status.CANCELLED);
        Order closed = activationExpired(Order.Status.CANCELLED);
        assertThat(staffApi.attention(1)).extracting(OrderViews.OrderView::getId)
                .contains(open.getId(), waiting.getId()).doesNotContain(cancelled.getId(), closed.getId());
    }
}
