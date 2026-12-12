package com.laundry.order;

import com.laundry.payment.Payment;
import com.laundry.payment.PaymentGateways;
import com.laundry.payment.PaymentIntent;
import com.laundry.payment.PaymentIntentRepository;
import com.laundry.payment.PaymentService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.transaction.TestTransaction;
import jakarta.persistence.EntityManager;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** Thu tiền trên PostgreSQL thật: dùng lại phiếu, mã cũ sau khi đổi cổng, tiền về trễ, phút sấy mua thêm (UAT G17–G21). */
class PaymentFlowTest extends OrderFlowTestBase {

    @Autowired
    PaymentService payments;
    @Autowired
    PaymentIntentRepository intents;
    @Autowired
    EntityManager em;
    @MockitoSpyBean
    PaymentGateways gateways;

    private Order unpaid(Order.Status status, Instant deadline) {
        Order o = order(Order.Service.WASH, deadline);
        o.setStatus(status);
        o.setPaidAmount(0);
        o.setDepositAmount(10_000);
        o.setHoldExpiresAt(in(4));
        o.setCheckedInAt(null);
        return orders.saveAndFlush(o);
    }

    @Test
    void theSameBillIsReusedSoMoneyOnItsWayIsNotRefused() {
        Order o = unpaid(Order.Status.CONFIRMED, in(10));
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 0, 60);
        PaymentIntent first = payments.create(o, PaymentIntent.Purpose.BALANCE, 30_000, false, in(5));
        PaymentIntent again = payments.create(o, PaymentIntent.Purpose.BALANCE, 30_000, false, in(5));
        assertThat(again.getId()).isEqualTo(first.getId());

        PaymentIntent other = payments.create(o, PaymentIntent.Purpose.BALANCE, 20_000, false, in(5));
        assertThat(other.getId()).isNotEqualTo(first.getId());
        assertThat(first.getStatus()).isEqualTo(PaymentIntent.Status.CANCELLED);
    }

    @Test
    void moneyPaidToTheOldCodeAfterChangingTheGatewayStillCounts() {
        Order o = unpaid(Order.Status.HOLD, in(10));
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 0, 60);
        PaymentIntent i = payments.create(o, PaymentIntent.Purpose.FULL, 30_000, false, in(4));
        long oldCode = i.getPayosOrderCode();
        payments.renewLink(i.getId());
        intents.flush();
        assertThat(i.getPayosOrderCode()).isNotEqualTo(oldCode);

        Payment p = payments.onGatewayPaid(oldCode, 30_000, "FT-OLD-" + oldCode, null, null, null, null);
        assertThat(p.getStatus()).isEqualTo(Payment.Status.CAPTURED);
        assertThat(p.getOrderId()).isEqualTo(o.getId());
        assertThat(i.getStatus()).isEqualTo(PaymentIntent.Status.PAID);
        assertThat(o.getStatus()).isEqualTo(Order.Status.CONFIRMED);

        Payment twice = payments.onGatewayPaid(i.getPayosOrderCode(), 30_000, "FT-NEW-" + oldCode, null, null, null, null);
        assertThat(twice.getStatus()).isEqualTo(Payment.Status.REJECTED);
        assertThat(twice.getOrderId()).as("khoản dư vẫn gắn đơn để đối soát").isEqualTo(o.getId());
    }

    @Test
    void jobsWaitForMoneyThatIsAFewSecondsLate() {
        Order o = unpaid(Order.Status.HOLD, in(10));
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 0, 60);
        o.setHoldExpiresAt(Instant.now().minusSeconds(10));
        orders.saveAndFlush(o);
        booking.expireHold(o.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.HOLD);
        o.setHoldExpiresAt(Instant.now().minusSeconds(40));
        orders.saveAndFlush(o);
        booking.expireHold(o.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.EXPIRED);
    }

    @Test
    void theBalancePaidRightAfterTheDeadlineOpensTheMachineInsteadOfNoShow() {
        Order o = unpaid(Order.Status.CONFIRMED, in(10));
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.SCHEDULED, -5, 60);
        PaymentIntent i = payments.create(o, PaymentIntent.Purpose.BALANCE, 30_000, false, in(1));
        i.setKioskId(kiosk());
        Instant justNow = Instant.now().minusSeconds(8);
        i.setExpiresAt(justNow);
        o.setCheckinDeadlineAt(justNow);
        intents.flush();
        booking.noShow(o.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.CONFIRMED);

        payments.onGatewayPaid(i.getPayosOrderCode(), 30_000, "FT-LATE-" + i.getPayosOrderCode(), null, null, null, null);
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.ACTIVATED);
        booking.noShow(o.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.IN_PROGRESS);
    }

    /** Link ở cổng chỉ được tạo sau khi giao dịch xong, nên cổng chậm không giữ khóa lịch. */
    @Test
    void theGatewayIsCalledOnlyAfterTheCommit() {
        doReturn(false).when(gateways).simulated(any(PaymentIntent.Gateway.class));
        doNothing().when(gateways).cancel(any(PaymentIntent.Gateway.class), any(), anyString());
        doReturn(new PaymentGateways.Created(PaymentIntent.Gateway.PAYOS, "https://pay/1", "QR1", "L1")).when(gateways)
                .create(any(), anyLong(), anyLong(), anyString(), any(), any());
        Order o = unpaid(Order.Status.CONFIRMED, in(10));
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 0, 60);
        PaymentIntent i = payments.create(o, PaymentIntent.Purpose.BALANCE, 30_000, false, in(5));
        verify(gateways, never()).create(any(), anyLong(), anyLong(), anyString(), any(), any());
        assertThat(i.getCheckoutUrl()).isNull();
        commit();
        try {
            assertThat(i.getQrCode()).isEqualTo("QR1");
            assertThat(jdbc.queryForObject("select checkout_url from payment_intents where id = ?", String.class, i.getId()))
                    .isEqualTo("https://pay/1");
        } finally {
            cleanUp(o);
        }
    }

    @Test
    void aGatewayErrorClosesTheBillSoTheCustomerCanTryAgain() {
        doReturn(false).when(gateways).simulated(any(PaymentIntent.Gateway.class));
        doNothing().when(gateways).cancel(any(PaymentIntent.Gateway.class), any(), anyString());
        doThrow(new IllegalStateException("cổng lỗi")).when(gateways).create(any(), anyLong(), anyLong(), anyString(), any(), any());
        Order o = unpaid(Order.Status.HOLD, in(10));
        o.setChannel(Order.Channel.KIOSK);
        o.setKioskId(kiosk());
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 0, 60);
        PaymentIntent i = payments.create(o, PaymentIntent.Purpose.FULL, 30_000, false, in(4));
        assertThatThrownBy(this::commit).hasMessageContaining("cổng lỗi");
        try {
            assertThat(jdbc.queryForObject("select status from payment_intents where id = ?", String.class, i.getId())).isEqualTo("EXPIRED");
            assertThat(jdbc.queryForObject("select status from orders where id = ?", String.class, o.getId())).isEqualTo("EXPIRED");
            assertThat(jdbc.queryForObject("select active from machine_reservations where id = ?", Boolean.class, l.getReservationId()))
                    .as("máy đặt ngay được nhả liền").isFalse();
        } finally {
            cleanUp(o);
        }
    }

    private void commit() {
        TestTransaction.flagForCommit();
        TestTransaction.end();
    }

    private UUID kiosk() {
        UUID id = UUID.randomUUID();
        jdbc.update("insert into kiosks (id, code, name) values (?, ?, 'Kiosk test')", id, "K" + id.toString().substring(0, 8));
        return id;
    }

    /** Test có commit: dọn dữ liệu của mình. */
    private void cleanUp(Order o) {
        List<UUID> reservationIds = jdbc.queryForList("select reservation_id from order_legs where order_id = ?", UUID.class, o.getId());
        jdbc.update("delete from notifications where order_id = ?", o.getId());
        jdbc.update("delete from payment_intents where order_id = ?", o.getId());
        jdbc.update("delete from order_legs where order_id = ?", o.getId());
        jdbc.update("alter table order_events disable trigger user");
        jdbc.update("delete from order_events where order_id = ?", o.getId());
        jdbc.update("alter table order_events enable trigger user");
        jdbc.update("delete from orders where id = ?", o.getId());
        for (UUID r : reservationIds) jdbc.update("delete from machine_reservations where id = ?", r);
        for (Object m : List.of(w1.getId(), w2.getId(), d1.getId())) jdbc.update("delete from machines where id = ?", m);
        jdbc.update("delete from users where id = ?", customer);
    }
}
