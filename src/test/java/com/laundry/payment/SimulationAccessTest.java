package com.laundry.payment;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.order.Order;
import com.laundry.order.OrderRepository;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Hạ-1 (H3a): chỉ chủ phiếu thu (hoặc quản trị viên / chủ cửa hàng) giả lập được tiền về; người khác nhận 404. */
class SimulationAccessTest {

    private final PaymentService payments = mock(PaymentService.class);
    private final PaymentGateways gateways = mock(PaymentGateways.class);
    private final OrderRepository orders = mock(OrderRepository.class);
    private final PaymentControllers.SimulationController controller =
            new PaymentControllers.SimulationController(payments, gateways, orders);

    private final UUID customerId = UUID.randomUUID();
    private final UUID kioskId = UUID.randomUUID();
    private final PaymentIntent intent = new PaymentIntent();

    SimulationAccessTest() {
        Order order = new Order();
        order.setCustomerId(customerId);
        intent.setOrderId(order.getId());
        intent.setGateway(PaymentIntent.Gateway.PAYOS);
        intent.setPayosOrderCode(123L);
        intent.setGatewayAmount(50_000);
        when(payments.intent(intent.getId())).thenReturn(intent);
        when(orders.findById(order.getId())).thenReturn(Optional.of(order));
        when(gateways.simulated(PaymentIntent.Gateway.PAYOS)).thenReturn(true);
        Payment paid = mock(Payment.class);
        when(paid.getStatus()).thenReturn(Payment.Status.CAPTURED);
        when(paid.getReceiptNo()).thenReturn("R-1");
        when(payments.onGatewayPaid(any(Payment.Method.class), anyLong(), anyLong(), anyString(), anyString(),
                anyString(), anyString(), any())).thenReturn(paid);
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    private static void signIn(Actor actor) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(actor, null, List.of()));
    }

    private static Actor.User user(UUID id, Role role) {
        return new Actor.User(id, "x@example.test", Set.of(role));
    }

    private void assertHidden() {
        assertThatThrownBy(() -> controller.simulate(intent.getId(), null))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).code()).isEqualTo(ErrorCode.NOT_FOUND));
        verify(payments, never()).onGatewayPaid(any(Payment.Method.class), anyLong(), anyLong(), anyString(),
                anyString(), anyString(), anyString(), any());
    }

    private void assertPaid() {
        Map<String, Object> result = controller.simulate(intent.getId(), null);
        assertThat(result).containsEntry("receiptNo", "R-1");
        verify(payments).onGatewayPaid(eq(Payment.Method.PAYOS), eq(123L), eq(50_000L), anyString(), anyString(),
                anyString(), anyString(), any());
    }

    /** Phiếu không tồn tại và phiếu của người khác trả cùng một câu 404: không dò được phiếu nào có thật. */
    @Test
    void unknownIntentGetsTheSameNotFoundAsSomeoneElsesIntent() {
        signIn(user(UUID.randomUUID(), Role.CUSTOMER));
        UUID unknown = UUID.randomUUID();
        when(payments.intent(unknown)).thenThrow(BusinessException.notFound("phiếu thu"));
        String other = assertThatThrownBy(() -> controller.simulate(intent.getId(), null)).actual().getMessage();
        assertThatThrownBy(() -> controller.simulate(unknown, null))
                .isInstanceOf(BusinessException.class)
                .hasMessage(other);
    }

    @Test
    void anotherCustomerGetsNotFound() {
        signIn(user(UUID.randomUUID(), Role.CUSTOMER));
        assertHidden();
    }

    @Test
    void staffWhoIsNotTheOwnerGetsNotFound() {
        signIn(user(UUID.randomUUID(), Role.STAFF));
        assertHidden();
    }

    @Test
    void anonymousGetsNotFound() {
        assertHidden();
    }

    @Test
    void orderCustomerCanSimulate() {
        signIn(user(customerId, Role.CUSTOMER));
        assertPaid();
    }

    @Test
    void creatorCanSimulate() {
        UUID creator = UUID.randomUUID();
        intent.setCreatedBy(creator);
        signIn(user(creator, Role.CUSTOMER));
        assertPaid();
    }

    @Test
    void ownerCanSimulateAnyIntent() {
        signIn(user(UUID.randomUUID(), Role.OWNER));
        assertPaid();
    }

    @Test
    void kioskThatCreatedTheIntentCanSimulate() {
        intent.setKioskId(kioskId);
        signIn(new Actor.Kiosk(kioskId, "K1"));
        assertPaid();
    }

    @Test
    void otherKioskGetsNotFound() {
        intent.setKioskId(kioskId);
        signIn(new Actor.Kiosk(UUID.randomUUID(), "K2"));
        assertHidden();
    }

    @Test
    void simulationOffStillNotFoundEvenForOwner() {
        when(gateways.simulated(PaymentIntent.Gateway.PAYOS)).thenReturn(false);
        signIn(user(UUID.randomUUID(), Role.OWNER));
        assertHidden();
    }
}
