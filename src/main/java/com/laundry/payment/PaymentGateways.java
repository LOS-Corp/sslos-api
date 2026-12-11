package com.laundry.payment;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Các cổng thanh toán của cửa hàng: cổng nào có đủ khóa trong .env thì bật, khách chọn được trên web / kiosk.
 * app.payment.gateway (payos | sepay) là cổng mặc định khi tạo phiếu. Chạy giả lập (QR giả, xác nhận bằng
 * POST /api/dev/payments/{id}/simulate) khi: PAYMENT_GATEWAY để trống / không có, bật PAYMENT_SIMULATION_ENABLED,
 * hoặc cổng chưa có khóa.
 */
@Component
@Slf4j
public class PaymentGateways {

    /** Kết quả tạo phiếu ở cổng: link trang thanh toán và (payOS) chuỗi VietQR. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Created {
        private final PaymentIntent.Gateway gateway;
        private final String checkoutUrl;
        private final String qrCode;
        private final String paymentLinkId;

        public Created(PaymentIntent.Gateway gateway, String checkoutUrl, String qrCode, String paymentLinkId) {
            this.gateway = gateway;
            this.checkoutUrl = checkoutUrl;
            this.qrCode = qrCode;
            this.paymentLinkId = paymentLinkId;
        }
    }

    private final PayOsGateway payos;
    private final SePayGateway sepay;
    private final PaymentIntent.Gateway preferred;
    private final boolean simulationEnabled;

    public PaymentGateways(PayOsGateway payos, SePayGateway sepay,
                           @Value("${app.payment.gateway:}") String gateway,
                           @Value("${app.payment.simulation-enabled:false}") boolean simulationEnabled) {
        this.payos = payos;
        this.sepay = sepay;
        String name = gateway == null ? "" : gateway.trim().toLowerCase(Locale.ROOT);
        this.preferred = "sepay".equals(name) ? PaymentIntent.Gateway.SEPAY : PaymentIntent.Gateway.PAYOS;
        // Không chọn cổng: luôn giả lập, kể cả khi .env có khóa thật (không tạo thanh toán thật ngoài ý muốn).
        this.simulationEnabled = simulationEnabled || name.isEmpty();
        if (name.isEmpty()) {
            log.warn("[PAYMENT] PAYMENT_GATEWAY trống: chạy GIẢ LẬP thanh toán (POST /api/dev/payments/{id}/simulate)");
        } else if (this.simulationEnabled) {
            log.warn("[PAYMENT] PAYMENT_SIMULATION_ENABLED=true: chạy GIẢ LẬP thanh toán cho mọi cổng");
        } else if (!configured(preferred)) {
            log.warn("[PAYMENT] Cổng {} chưa đủ khóa: chạy GIẢ LẬP cho cổng này", preferred);
        }
    }

    private boolean configured(PaymentIntent.Gateway g) {
        return g == PaymentIntent.Gateway.SEPAY ? sepay.configured() : payos.configured();
    }

    /** Cổng khách chọn được: cổng có khóa; không cổng nào có khóa thì chỉ cổng mặc định (giả lập). */
    public List<PaymentIntent.Gateway> available() {
        List<PaymentIntent.Gateway> out = new ArrayList<>();
        // Cổng mặc định đứng đầu danh sách.
        for (PaymentIntent.Gateway g : preferred == PaymentIntent.Gateway.SEPAY
                ? List.of(PaymentIntent.Gateway.SEPAY, PaymentIntent.Gateway.PAYOS)
                : List.of(PaymentIntent.Gateway.PAYOS, PaymentIntent.Gateway.SEPAY)) {
            if (configured(g)) out.add(g);
        }
        return out.isEmpty() ? List.of(preferred) : out;
    }

    /** Cổng dùng khi tạo phiếu: cổng mặc định nếu đã bật, không thì cổng đầu tiên đang bật. */
    public PaymentIntent.Gateway active() {
        List<PaymentIntent.Gateway> list = available();
        return list.contains(preferred) ? preferred : list.get(0);
    }

    /** Cổng {@code g} chạy giả lập (chưa có khóa / bật giả lập). */
    public boolean simulated(PaymentIntent.Gateway g) {
        return simulationEnabled || !configured(g == null ? PaymentIntent.Gateway.PAYOS : g);
    }

    /** Cổng mặc định chạy giả lập. */
    public boolean simulated() {
        return simulated(active());
    }

    public Created create(long code, long amount, String description, Instant expiresAt) {
        return create(active(), code, amount, description, expiresAt);
    }

    /**
     * Tạo phần thanh toán ở cổng {@code g}. SePay không trả link / QR qua API: checkoutUrl là trang của backend tự gửi
     * form có chữ ký sang SePay; không có chuỗi VietQR (kiosk hiện QR của link để khách mở bằng điện thoại).
     */
    public Created create(PaymentIntent.Gateway g, long code, long amount, String description, Instant expiresAt) {
        return create(g, code, amount, description, expiresAt, null);
    }

    /** Như trên; {@code urls} là trang trả xong / huỷ riêng của phiếu (null = mặc định của cổng). */
    public Created create(PaymentIntent.Gateway g, long code, long amount, String description, Instant expiresAt,
                          PaymentRedirects.Urls urls) {
        if (simulated(g)) {
            String name = g.name().toLowerCase(Locale.ROOT);
            return new Created(g, "sim://" + name + "/" + code, "SIMULATED|" + code + "|" + amount, null);
        }
        if (g == PaymentIntent.Gateway.SEPAY) {
            // Link trang thanh toán công khai của SePay (mở được trên điện thoại); lỗi thì dùng trang nội bộ của backend.
            String url = sepay.initCheckout(code, amount, description, urls);
            return new Created(g, url != null ? url : sepay.checkoutLink(code), null, null);
        }
        PayOsGateway.Link link = payos.create(code, amount, description, expiresAt, urls);
        return new Created(g, link.getCheckoutUrl(), link.getQrCode(), link.getPaymentLinkId());
    }

    /** Hủy phần thanh toán ở cổng khi phiếu hết hạn / bị thay; lỗi chỉ ghi log. */
    public void cancel(PaymentIntent intent, String reason) {
        cancel(intent.getGateway(), intent.getPayosOrderCode(), reason);
    }

    public void cancel(PaymentIntent.Gateway g, Long code, String reason) {
        if (code == null || simulated(g)) return;
        if (g == PaymentIntent.Gateway.SEPAY) sepay.cancel(code);
        else payos.cancel(code, reason);
    }

    /** Phương thức ghi trên biên nhận cho tiền về của phiếu. */
    public static Payment.Method methodOf(PaymentIntent intent) {
        return intent.getGateway() == PaymentIntent.Gateway.SEPAY ? Payment.Method.SEPAY : Payment.Method.PAYOS;
    }
}
