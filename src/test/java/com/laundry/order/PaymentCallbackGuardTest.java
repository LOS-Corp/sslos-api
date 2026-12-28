package com.laundry.order;

import com.laundry.payment.PaymentIntent;
import com.laundry.payment.PaymentIntentRepository;
import com.laundry.payment.PaymentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * BR-41 qua HTTP và PostgreSQL thật: chỉ callback có chữ ký payOS đúng hoặc khóa SePay đúng mới ghi tiền. Tin giả để lại một
 * dòng nhật ký, không tạo khoản thu, không đổi phiếu thu hay đơn, và không chặn tin thật đến sau. Khóa ở đây là khóa giả của
 * test; phiếu thu được tạo ở chế độ giả lập nên không gọi ra cổng thật.
 * Cấu hình riêng nên có context riêng: giữ ít kết nối và đóng ngay khi xong, để cả bộ test không vượt số kết nối của PostgreSQL.
 */
@AutoConfigureMockMvc
@DirtiesContext
@TestPropertySource(properties = {"app.payment.simulation-enabled=true", "app.payos.client-id=test-client",
        "app.payos.api-key=test-api", "app.payos.checksum-key=" + PaymentCallbackGuardTest.CHECKSUM_KEY,
        "app.sepay.ipn-secret-key=" + PaymentCallbackGuardTest.IPN_KEY, "app.sepay.invoice-prefix=SSLOS",
        "spring.datasource.hikari.maximum-pool-size=2"})
class PaymentCallbackGuardTest extends OrderFlowTestBase {

    static final String CHECKSUM_KEY = "test-checksum-key";
    static final String IPN_KEY = "test-ipn-key";
    private static final long PRICE = 30_000;

    @Autowired
    MockMvc mvc;
    @Autowired
    PaymentService payments;
    @Autowired
    PaymentIntentRepository intents;
    @Autowired
    ObjectMapper mapper;

    Order order;
    PaymentIntent intent;
    long code;
    String reference;

    @BeforeEach
    void unpaidOrder() {
        order = order(Order.Service.WASH, in(10));
        order.setStatus(Order.Status.HOLD);
        order.setPaidAmount(0);
        order.setHoldExpiresAt(in(4));
        order.setCheckedInAt(null);
        orders.saveAndFlush(order);
        leg(order, 1, w1, OrderLeg.Status.SCHEDULED, 0, 60);
        intent = payments.create(order, PaymentIntent.Purpose.FULL, PRICE, false, in(4));
        intents.flush();
        code = intent.getPayosOrderCode();
        reference = "FT-GUARD-" + code;
    }

    // ---- payOS ----

    @Test
    void payOsWebhookSignedWithAnotherKeyIsIgnored() throws Exception {
        payOs(payOsData(PRICE), sign(payOsData(PRICE), "another-key")).andExpect(status().isOk());
        assertNoMoney("PAYOS", "invalid signature");
    }

    /** Chữ ký thật của một tin khác không dùng lại được cho nội dung đã sửa. */
    @Test
    void payOsWebhookChangedAfterSigningIsIgnored() throws Exception {
        payOs(payOsData(PRICE), sign(payOsData(1_000), CHECKSUM_KEY)).andExpect(status().isOk());
        assertNoMoney("PAYOS", "invalid signature");
    }

    @Test
    void payOsWebhookWithoutSignatureIsIgnored() throws Exception {
        Map<String, Object> body = payOsBody(payOsData(PRICE), null);
        body.remove("signature");
        send(post("/api/payments/payos/webhook"), body).andExpect(status().isOk());
        assertNoMoney("PAYOS", "invalid signature");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " "})
    void payOsWebhookWithEmptySignatureIsIgnored(String signature) throws Exception {
        payOs(payOsData(PRICE), signature).andExpect(status().isOk());
        assertNoMoney("PAYOS", "invalid signature");
    }

    /** Đối chứng: cùng nội dung, chữ ký đúng thì ghi tiền, kể cả khi tin giả cùng mã đã tới trước. */
    @Test
    void payOsWebhookWithTheRightSignatureIsRecordedEvenAfterAForgedOne() throws Exception {
        payOs(payOsData(PRICE), "0".repeat(64)).andExpect(status().isOk());
        assertNoMoney("PAYOS", "invalid signature");

        payOs(payOsData(PRICE), sign(payOsData(PRICE), CHECKSUM_KEY)).andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
        assertPaid("PAYOS");

        // Tin giả gửi lại sau đó không đổi được gì.
        payOs(payOsData(PRICE), "0".repeat(64)).andExpect(status().isOk()).andExpect(jsonPath("$.duplicate").value(true));
        assertPaid("PAYOS");
    }

    // ---- SePay ----

    @ParameterizedTest
    @ValueSource(strings = {"wrong-key", IPN_KEY + "x", "TEST-IPN-KEY", ""})
    void sePayIpnWithTheWrongKeyIsRejected(String key) throws Exception {
        sePay(key).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.success").value(false));
        assertNoMoney("SEPAY", "invalid secret key");
    }

    @Test
    void sePayIpnWithoutAKeyIsRejected() throws Exception {
        sePay(null).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.success").value(false));
        assertNoMoney("SEPAY", "invalid secret key");
    }

    /** Đối chứng: cùng nội dung, khóa đúng thì ghi tiền, kể cả khi tin giả cùng mã đã tới trước. */
    @Test
    void sePayIpnWithTheRightKeyIsRecordedEvenAfterAForgedOne() throws Exception {
        sePay("wrong-key").andExpect(status().isUnauthorized());
        assertNoMoney("SEPAY", "invalid secret key");

        sePay(IPN_KEY).andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true));
        assertPaid("SEPAY");

        // Tin giả gửi lại sau đó không đổi được gì.
        sePay("wrong-key").andExpect(jsonPath("$.duplicate").value(true));
        assertPaid("SEPAY");
    }

    // ---- gửi tin ----

    private Map<String, Object> payOsData(long amount) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("orderCode", code);
        data.put("amount", amount);
        data.put("reference", reference);
        data.put("code", "00");
        data.put("desc", "success");
        data.put("counterAccountName", null);
        return data;
    }

    private static Map<String, Object> payOsBody(Map<String, Object> data, String signature) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "00");
        body.put("success", true);
        body.put("data", data);
        body.put("signature", signature);
        return body;
    }

    private ResultActions payOs(Map<String, Object> data, String signature) throws Exception {
        return send(post("/api/payments/payos/webhook"), payOsBody(data, signature));
    }

    private ResultActions sePay(String key) throws Exception {
        MockHttpServletRequestBuilder request = post("/api/payments/sepay/ipn");
        if (key != null) request.header("X-Secret-Key", key);
        return send(request, Map.of("notification_type", "ORDER_PAID",
                "order", Map.of("order_status", "CAPTURED", "order_invoice_number", "SSLOS" + code, "order_amount", PRICE + ".00"),
                "transaction", Map.of("transaction_id", reference)));
    }

    private ResultActions send(MockHttpServletRequestBuilder request, Map<String, Object> body) throws Exception {
        return mvc.perform(request.contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body)));
    }

    /** Tính chữ ký theo tài liệu payOS, không dùng lại mã của máy chủ: các trường xếp theo tên, null là chuỗi rỗng. */
    private static String sign(Map<String, Object> data, String key) throws Exception {
        String text = new TreeMap<>(data).entrySet().stream()
                .map(e -> e.getKey() + "=" + (e.getValue() == null ? "" : e.getValue())).collect(Collectors.joining("&"));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
    }

    // ---- kiểm trong cơ sở dữ liệu ----

    private void assertNoMoney(String provider, String error) {
        assertState(0, "PENDING", "HOLD", 0);
        Map<String, Object> event = event(provider);
        assertThat(event.get("signature_valid")).isEqualTo(false);
        assertThat(event.get("processed_at")).isNull();
        assertThat(event.get("error")).isEqualTo(error);
    }

    private void assertPaid(String provider) {
        assertState(1, "PAID", "CONFIRMED", PRICE);
        assertThat(jdbc.queryForMap("select status, method, amount from payments where order_id = ?", order.getId()))
                .containsEntry("status", "CAPTURED").containsEntry("method", provider).containsEntry("amount", PRICE);
        Map<String, Object> event = event(provider);
        assertThat(event.get("signature_valid")).isEqualTo(true);
        assertThat(event.get("processed_at")).isNotNull();
        assertThat(event.get("error")).isNull();
    }

    private void assertState(int paymentRows, String intentStatus, String orderStatus, long paidAmount) {
        orders.flush();
        assertThat(jdbc.queryForObject("select count(*) from payments where order_id = ? or provider_reference in (?, ?)",
                Integer.class, order.getId(), reference, "SSLOS" + code)).as("số khoản thu").isEqualTo(paymentRows);
        assertThat(jdbc.queryForObject("select status from payment_intents where id = ?", String.class, intent.getId()))
                .as("phiếu thu").isEqualTo(intentStatus);
        assertThat(jdbc.queryForMap("select status, paid_amount from orders where id = ?", order.getId()))
                .as("đơn").containsEntry("status", orderStatus).containsEntry("paid_amount", paidAmount);
    }

    /** Đúng một dòng nhật ký cho giao dịch này. */
    private Map<String, Object> event(String provider) {
        return jdbc.queryForMap("select signature_valid, processed_at, error from payment_webhook_events "
                + "where provider = ? and event_key like ?", provider, "%" + reference);
    }
}
