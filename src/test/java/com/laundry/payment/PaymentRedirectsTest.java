package com.laundry.payment;

import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** UAT B8c: phiếu do kiosk tạo quay về trang pay-done của kiosk để kiosk biết khách đã huỷ trên trang thanh toán. */
class PaymentRedirectsTest {

    private static PaymentIntent intent(UUID kioskId) {
        PaymentIntent i = new PaymentIntent();
        i.setKioskId(kioskId);
        return i;
    }

    @Test
    void kioskIntentsReturnToTheKioskPage() {
        PaymentRedirects redirects = new PaymentRedirects("https://kiosk.laundryos.store/");
        PaymentRedirects.Urls urls = redirects.forIntent(intent(UUID.randomUUID()));
        assertThat(urls.getCancel()).isEqualTo("https://kiosk.laundryos.store/pay-done.html?status=cancel");
        assertThat(urls.getSuccess()).isEqualTo("https://kiosk.laundryos.store/pay-done.html?status=success");
        assertThat(urls.getError()).isEqualTo("https://kiosk.laundryos.store/pay-done.html?status=error");
    }

    @Test
    void appIntentsAndUnconfiguredKioskKeepTheGatewayDefaults() {
        assertThat(new PaymentRedirects("https://kiosk.laundryos.store").forIntent(intent(null))).isNull();
        assertThat(new PaymentRedirects("").forIntent(intent(UUID.randomUUID()))).isNull();
    }

    @Test
    void sepayFormUsesTheKioskPagesWhenGiven() {
        SePayProperties props = new SePayProperties("sandbox", "SP-TEST-ABC123", "spsk_test_secret", "ipn", null,
                "http://localhost:5173/payment/return", null, "http://localhost:5173/payment/cancel", null);
        SePayGateway sepay = new SePayGateway(props, JsonMapper.builder().build());
        PaymentRedirects.Urls urls = new PaymentRedirects("https://kiosk.laundryos.store").forIntent(intent(UUID.randomUUID()));
        Map<String, String> form = sepay.checkoutForm(1, 30000, "x", urls);
        assertThat(form.get("cancel_url")).isEqualTo("https://kiosk.laundryos.store/pay-done.html?status=cancel");
        assertThat(form.get("success_url")).isEqualTo("https://kiosk.laundryos.store/pay-done.html?status=success");
        assertThat(sepay.checkoutForm(1, 30000, "x").get("cancel_url")).isEqualTo("http://localhost:5173/payment/cancel");
    }
}
