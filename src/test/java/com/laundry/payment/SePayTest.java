package com.laundry.payment;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Form thanh toán của Cổng thanh toán SePay: thứ tự trường, chữ ký, mã đơn. Không cần DB / mạng. */
class SePayTest {

    private final SePayProperties props = new SePayProperties("sandbox", "SP-TEST-ABC123", "spsk_test_secret", "ipn",
            "http://192.168.1.4:8080", "http://localhost:5173/payment/return", null, "http://localhost:5173/payment/cancel",
            null);
    private final SePayGateway sepay = new SePayGateway(props, JsonMapper.builder().build());

    private static String hmac(String data, String key) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return Base64.getEncoder().encodeToString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void formIsSignedInTheDocumentedOrderSkippingEmptyFields() throws Exception {
        Map<String, String> form = sepay.checkoutForm(1234567, 30000, "Thanh toan don FSLCFB");
        // Thứ tự theo tài liệu SePay; error_url không đặt nên bỏ qua.
        String signed = "order_amount=30000,merchant=SP-TEST-ABC123,currency=VND,operation=PURCHASE,"
                + "order_description=Thanh toan don FSLCFB,order_invoice_number=SSLOS1234567,"
                + "success_url=http://localhost:5173/payment/return,cancel_url=http://localhost:5173/payment/cancel";
        assertThat(form.get("signature")).isEqualTo(hmac(signed, "spsk_test_secret"));
        assertThat(form).doesNotContainKey("error_url");
        assertThat(form.keySet()).startsWith("order_amount", "merchant", "currency", "operation");
    }

    @Test
    void invoiceNumberMapsBackToTheIntentCode() {
        assertThat(sepay.invoice(1234567)).isEqualTo("SSLOS1234567");
        assertThat(sepay.codeOf("SSLOS1234567")).isEqualTo(1234567L);
        assertThat(sepay.codeOf("INV-1759134677")).isNull();
        assertThat(sepay.codeOf(null)).isNull();
        assertThat(sepay.codeOf("SSLOS")).isNull();
    }

    @Test
    void eachEnvironmentOnlyReadsItsOwnInvoices() {
        SePayGateway dev = gatewayWithPrefix("sslosdevA");
        assertThat(dev.invoice(42)).isEqualTo("SSLOSDEVA42");
        assertThat(dev.codeOf("SSLOSDEVA42")).isEqualTo(42L);
        // Cùng mã phiếu 42 ở môi trường dùng tiền tố mặc định: hai bên không nhận nhầm hóa đơn của nhau.
        assertThat(dev.codeOf("SSLOS42")).isNull();
        assertThat(sepay.codeOf("SSLOSDEVA42")).isNull();
        // Form gửi SePay dùng đúng tiền tố của môi trường.
        assertThat(dev.checkoutForm(42, 30000, "x").get("order_invoice_number")).isEqualTo("SSLOSDEVA42");
    }

    @Test
    void prefixEndingWithADigitOrWithSymbolsStopsStartup() {
        assertThatThrownBy(() -> gatewayWithPrefix("SSLOS1")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> gatewayWithPrefix("SSLOS-DEV")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void sePayTimestampsAreRead() {
        assertThat(SePayGateway.instant("2026-12-05T03:00:00Z")).isEqualTo(java.time.Instant.parse("2026-12-05T03:00:00Z"));
        assertThat(SePayGateway.instant("2026-12-05 10:00:00")).isEqualTo(java.time.Instant.parse("2026-12-05T03:00:00Z"));
        assertThat(SePayGateway.instant("hôm qua")).isNull();
        assertThat(SePayGateway.instant(null)).isNull();
    }

    private static SePayGateway gatewayWithPrefix(String prefix) {
        return new SePayGateway(new SePayProperties("sandbox", "SP-TEST-ABC123", "spsk_test_secret", "ipn", null, null,
                null, null, prefix), JsonMapper.builder().build());
    }

    @Test
    void sandboxAndProductionUseTheirOwnHosts() {
        assertThat(props.checkoutUrl()).isEqualTo("https://pay-sandbox.sepay.vn/v1/checkout/init");
        assertThat(props.apiBaseUrl()).isEqualTo("https://pgapi-sandbox.sepay.vn");
        SePayProperties live = new SePayProperties("production", "m", "s", null, null, null, null, null, null);
        assertThat(live.checkoutUrl()).isEqualTo("https://pay.sepay.vn/v1/checkout/init");
        assertThat(sepay.checkoutLink(42)).isEqualTo("http://192.168.1.4:8080/api/payments/sepay/checkout/42");
    }
}
