package com.laundry.payment;

import com.laundry.order.Order;
import com.laundry.order.OrderRepository;
import com.laundry.wallet.WalletService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Hỏi trạng thái phiếu payOS khi webhook không tới (đơn S6CF6J). Máy chủ payOS giả trên localhost, không cần DB. */
class PayOsSyncTest {

    private static final String ONE_TRANSFER = "[{\"reference\":\"FT2634800001\",\"amount\":30000,"
            + "\"counterAccountBankId\":\"970422\",\"counterAccountNumber\":\"0123\",\"counterAccountName\":\"NGUYEN VAN A\"}]";

    private HttpServer server;
    private PayOsGateway gateway;
    private volatile int httpStatus = 200;
    private volatile String response = "";
    private volatile String path;
    private volatile String clientId;

    private final PaymentService payments = mock(PaymentService.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            path = exchange.getRequestURI().getPath();
            clientId = exchange.getRequestHeaders().getFirst("x-client-id");
            byte[] body = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(httpStatus, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        gateway = gateway("client", false);
        when(jdbc.queryForList(anyString())).thenReturn(List.of(Map.of("payos_order_code", 100000161L)));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private PayOsGateway gateway(String client, boolean simulation) {
        return new PayOsGateway(new PayOsProperties("http://127.0.0.1:" + server.getAddress().getPort(), client, "api",
                "checksum", "https://shop/payment/return", "https://shop/payment/cancel"),
                JsonMapper.builder().build(), simulation);
    }

    private static String link(String status, long paid, String transactions) {
        return "{\"code\":\"00\",\"desc\":\"success\",\"data\":{\"id\":\"link1\",\"orderCode\":100000161,\"amount\":30000,"
                + "\"amountPaid\":" + paid + ",\"status\":\"" + status + "\",\"transactions\":" + transactions + "}}";
    }

    private void sync() {
        new PayOsSync(payments, gateway, jdbc).sync();
    }

    private void verifyNothingRecorded() {
        verify(payments, never()).onGatewayPaid(anyLong(), anyLong(), any(), any(), any(), any(), any());
    }

    @Test
    void paidLinkIsRecordedWithTheBankReferenceTheWebhookAlsoSends() {
        response = link("PAID", 30000, ONE_TRANSFER);
        sync();
        assertThat(path).isEqualTo("/v2/payment-requests/100000161");
        assertThat(clientId).isEqualTo("client");
        verify(payments).onGatewayPaid(100000161L, 30000L, "FT2634800001", "970422", "0123", "NGUYEN VAN A", null);
    }

    @Test
    void severalTransfersAreRecordedOnceUnderTheLink() {
        response = link("PAID", 30000, "[{\"reference\":\"A\",\"amount\":10000},{\"reference\":\"B\",\"amount\":20000}]");
        sync();
        verify(payments).onGatewayPaid(100000161L, 30000L, "payos-link-100000161", null, null, null, null);
    }

    @Test
    void unpaidLinksAreLeftAlone() {
        for (String status : List.of("PENDING", "PROCESSING", "UNDERPAID", "CANCELLED", "EXPIRED")) {
            response = link(status, 0, "{}");
            sync();
        }
        verifyNothingRecorded();
    }

    @Test
    void gatewayErrorsDoNotRecordMoneyOrStopTheJob() {
        httpStatus = 429;
        response = "{}";
        sync();
        httpStatus = 200;
        response = "{\"code\":\"101\",\"desc\":\"not found\"}";
        sync();
        response = "<html>bad gateway</html>";
        sync();
        verifyNothingRecorded();
    }

    @Test
    void oneFailingIntentDoesNotBlockTheNext() {
        when(jdbc.queryForList(anyString())).thenReturn(List.of(Map.of("payos_order_code", 1L), Map.of("payos_order_code", 2L)));
        when(payments.onGatewayPaid(eq(1L), anyLong(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("x"));
        response = link("PAID", 30000, ONE_TRANSFER);
        sync();
        verify(payments).onGatewayPaid(eq(2L), eq(30000L), any(), any(), any(), any(), any());
    }

    @Test
    void doesNothingWithoutKeysOrInSimulation() {
        gateway = gateway("", false);
        sync();
        gateway = gateway("client", true);
        sync();
        verifyNoInteractions(jdbc, payments);
        assertThat(path).isNull();
    }

    /** Job và webhook cùng báo một giao dịch: đơn chỉ được cộng tiền một lần. */
    @Test
    void webhookAfterTheJobDoesNotAddTheMoneyTwice() {
        PaymentIntentRepository intents = mock(PaymentIntentRepository.class);
        PaymentRepository saved = mock(PaymentRepository.class);
        OrderRepository orders = mock(OrderRepository.class);
        Instant now = Instant.parse("2026-12-13T00:00:00Z");
        Order order = new Order();
        PaymentIntent intent = new PaymentIntent();
        intent.setOrderId(UUID.randomUUID());
        intent.setPurpose(PaymentIntent.Purpose.FULL);
        intent.setStatus(PaymentIntent.Status.PENDING);
        intent.setGatewayAmount(30000);
        intent.setExpiresAt(now.plusSeconds(60));
        when(intents.idByOrderCode(100000161L)).thenReturn(Optional.of(intent.getId()));
        when(intents.orderIdOf(intent.getId())).thenReturn(Optional.of(intent.getOrderId()));
        when(intents.lock(intent.getId())).thenReturn(Optional.of(intent));
        when(orders.lock(intent.getOrderId())).thenReturn(Optional.of(order));
        when(jdbc.queryForList(anyString(), eq(UUID.class), eq("PAYOS"), eq("FT2634800001")))
                .thenReturn(List.of()).thenReturn(List.of(UUID.randomUUID()));
        PaymentService service = new PaymentService(intents, saved, orders, mock(WalletService.class),
                mock(PaymentGateways.class), mock(PaymentRedirects.class), mock(ApplicationEventPublisher.class), jdbc,
                mock(org.springframework.transaction.PlatformTransactionManager.class),
                Clock.fixed(now, ZoneOffset.UTC), mock(com.laundry.notification.NotificationService.class));
        response = link("PAID", 30000, ONE_TRANSFER);

        new PayOsSync(service, gateway, jdbc).sync();
        assertThat(service.onGatewayPaid(100000161L, 30000, "FT2634800001", null, null, null, 1L)).isNull();

        assertThat(intent.getStatus()).isEqualTo(PaymentIntent.Status.PAID);
        assertThat(order.getPaidAmount()).isEqualTo(30000);
        verify(saved).saveAndFlush(any());
    }
}
