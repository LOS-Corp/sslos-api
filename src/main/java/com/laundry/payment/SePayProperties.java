package com.laundry.payment;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Cổng thanh toán SePay (Payment Gateway, https://developer.sepay.vn/vi/cong-thanh-toan/gioi-thieu): khách được chuyển
 * sang trang thanh toán của SePay (chuyển khoản / thẻ), SePay báo kết quả qua IPN; backend cũng hỏi trạng thái đơn.
 *
 * @param env           sandbox (mặc định) hoặc production; mỗi môi trường có cặp Merchant ID / Secret Key riêng
 * @param merchantId    Merchant ID của đơn vị bán hàng (dạng SP-TEST-XXXXXXX ở sandbox)
 * @param secretKey     Secret Key (spsk_test_... / spsk_live_...): ký form thanh toán và gọi API (Basic auth)
 * @param ipnSecretKey  khóa đặt ở Cổng thanh toán → Cấu hình → IPN (xác thực SECRET_KEY); SePay gửi header X-Secret-Key
 * @param publicBaseUrl địa chỉ backend mà trình duyệt / điện thoại của khách mở được, để vào trang chuyển sang SePay
 *                      (mặc định http://localhost:8080; kiosk cần địa chỉ LAN, ví dụ http://192.168.1.4:8080)
 * @param successUrl    SePay đưa khách về đây khi trả xong
 * @param errorUrl      khi thanh toán lỗi
 * @param cancelUrl     khi khách hủy
 * @param invoicePrefix tiền tố số hóa đơn (order_invoice_number = tiền tố + mã phiếu). Mã phiếu lấy từ sequence của
 *                      từng DB, nên mỗi môi trường dùng chung một merchant phải có tiền tố riêng, kẻo trùng số hóa đơn
 */
@ConfigurationProperties(prefix = "app.sepay")
@Getter
@EqualsAndHashCode
@ToString
public final class SePayProperties {
    private final String env;
    private final String merchantId;
    private final String secretKey;
    private final String ipnSecretKey;
    private final String publicBaseUrl;
    private final String successUrl;
    private final String errorUrl;
    private final String cancelUrl;
    private final String invoicePrefix;

    public SePayProperties(String env, String merchantId, String secretKey, String ipnSecretKey, String publicBaseUrl, String successUrl, String errorUrl, String cancelUrl, String invoicePrefix) {
        this.env = env;
        this.merchantId = merchantId;
        this.secretKey = secretKey;
        this.ipnSecretKey = ipnSecretKey;
        this.publicBaseUrl = publicBaseUrl;
        this.successUrl = successUrl;
        this.errorUrl = errorUrl;
        this.cancelUrl = cancelUrl;
        this.invoicePrefix = invoicePrefix;
    }

    /**
     * Tiền tố số hóa đơn đã chuẩn hóa (mặc định SSLOS): chữ in hoa và số, tối đa 20 ký tự, không kết thúc bằng số
     * (để tách được mã phiếu phía sau). Sai thì báo lỗi lúc khởi động.
     */
    public String invoicePrefix() {
        String p = notBlank(invoicePrefix) ? invoicePrefix.trim().toUpperCase(java.util.Locale.ROOT) : "SSLOS";
        if (!p.matches("[A-Z0-9]{1,20}") || Character.isDigit(p.charAt(p.length() - 1))) {
            throw new IllegalStateException("SEPAY_INVOICE_PREFIX chỉ gồm chữ và số (tối đa 20 ký tự), không kết thúc"
                    + " bằng số: " + p);
        }
        return p;
    }

    public boolean configured() {
        return notBlank(merchantId) && notBlank(secretKey);
    }

    public boolean production() {
        return "production".equalsIgnoreCase(env == null ? "" : env.trim());
    }

    /** Nơi trình duyệt gửi form thanh toán. */
    public String checkoutUrl() {
        return production() ? "https://pay.sepay.vn/v1/checkout/init" : "https://pay-sandbox.sepay.vn/v1/checkout/init";
    }

    /** API của cổng (tra cứu / hủy đơn). */
    public String apiBaseUrl() {
        return production() ? "https://pgapi.sepay.vn" : "https://pgapi-sandbox.sepay.vn";
    }

    public String publicBase() {
        return (notBlank(publicBaseUrl) ? publicBaseUrl.trim() : "http://localhost:8080").replaceAll("/+$", "");
    }

    static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}
