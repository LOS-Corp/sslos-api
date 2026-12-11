package com.laundry.payment;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Cổng thanh toán SePay. Không có API trả link: trình duyệt phải POST một form có chữ ký tới /v1/checkout/init, SePay
 * chuyển tiếp sang trang thanh toán. Backend dựng form đó ({@link #checkoutForm}) và phục vụ ở
 * GET /api/payments/sepay/checkout/{mã}; link này là checkoutUrl của phiếu thu.
 */
@Component
@Slf4j
public class SePayGateway {

    /** Các trường được ký, đúng thứ tự trong tài liệu SePay (trang "Form thanh toán"). */
    static final List<String> SIGNED_FIELDS = List.of("order_amount", "merchant", "currency", "operation",
            "order_description", "order_invoice_number", "customer_id", "payment_method", "success_url", "error_url",
            "cancel_url");

    /**
     * Kết quả tra cứu một đơn ở SePay. {@code paid}: SePay đã ghi nhận thanh toán (CAPTURED). {@code amount} 0 và
     * {@code createdAt} null khi SePay không trả trường đó.
     */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class OrderStatus {
        private final boolean paid;
        private final long amount;
        private final String transactionId;
        private final Instant createdAt;

        public OrderStatus(boolean paid, long amount, String transactionId) {
            this(paid, amount, transactionId, null);
        }

        public OrderStatus(boolean paid, long amount, String transactionId, Instant createdAt) {
            this.paid = paid;
            this.amount = amount;
            this.transactionId = transactionId;
            this.createdAt = createdAt;
        }
    }

    private final SePayProperties props;
    private final ObjectMapper mapper;
    private final RestClient http;
    /** Như trình duyệt gửi form, nhưng không đi theo chuyển hướng (để đọc Location). */
    private final HttpClient browser = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    public SePayGateway(SePayProperties props, ObjectMapper mapper) {
        this.props = props;
        props.invoicePrefix();   // tiền tố sai thì dừng ngay lúc khởi động
        this.mapper = mapper;
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5)).build());
        factory.setReadTimeout(Duration.ofSeconds(10));
        this.http = RestClient.builder().baseUrl(props.apiBaseUrl()).requestFactory(factory).build();
    }

    public boolean configured() {
        return props.configured();
    }

    /**
     * Mã đơn bên SePay (order_invoice_number) của phiếu có mã {@code code}: tiền tố của môi trường này + mã phiếu,
     * khớp IPN với phiếu.
     */
    public String invoice(long code) {
        return props.invoicePrefix() + code;
    }

    /**
     * Mã phiếu từ order_invoice_number; null nếu không phải hóa đơn của môi trường này (khác tiền tố, hoặc phần sau
     * tiền tố không phải toàn số, vd "SSLOSDEV12" khi tiền tố là "SSLOS").
     */
    public Long codeOf(String invoice) {
        String prefix = props.invoicePrefix();
        if (invoice == null || !invoice.startsWith(prefix)) return null;
        String digits = invoice.substring(prefix.length());
        if (digits.isEmpty() || digits.length() > 18 || !digits.chars().allMatch(Character::isDigit)) return null;
        return Long.parseLong(digits);
    }

    /** Link backend mà khách mở để sang trang thanh toán SePay. */
    public String checkoutLink(long code) {
        return props.publicBase() + "/api/payments/sepay/checkout/" + code;
    }

    /** Nơi form được gửi tới. */
    public String checkoutAction() {
        return props.checkoutUrl();
    }

    /** Các trường của form thanh toán (đúng thứ tự tài liệu), kèm chữ ký. */
    public Map<String, String> checkoutForm(long code, long amount, String description) {
        return checkoutForm(code, amount, description, null);
    }

    /** Như trên; {@code urls} khác null thì dùng trang trả xong / lỗi / huỷ riêng (phiếu kiosk, UAT B8c). */
    public Map<String, String> checkoutForm(long code, long amount, String description, PaymentRedirects.Urls urls) {
        String success = urls != null ? urls.getSuccess() : props.getSuccessUrl();
        String error = urls != null ? urls.getError() : props.getErrorUrl();
        String cancel = urls != null ? urls.getCancel() : props.getCancelUrl();
        Map<String, String> f = new LinkedHashMap<>();
        f.put("order_amount", Long.toString(amount));
        f.put("merchant", props.getMerchantId().trim());
        f.put("currency", "VND");
        f.put("operation", "PURCHASE");
        f.put("order_description", description);
        f.put("order_invoice_number", invoice(code));
        if (SePayProperties.notBlank(success)) f.put("success_url", success.trim());
        if (SePayProperties.notBlank(error)) f.put("error_url", error.trim());
        if (SePayProperties.notBlank(cancel)) f.put("cancel_url", cancel.trim());
        f.put("signature", sign(f, props.getSecretKey().trim()));
        return f;
    }

    /**
     * Chữ ký form: lấy các trường trong {@link #SIGNED_FIELDS} theo đúng thứ tự, bỏ trường rỗng hoặc bằng 0, nối "k=v"
     * bằng dấu phẩy rồi base64(HMAC-SHA256(chuỗi, secretKey)).
     */
    static String sign(Map<String, String> fields, String secretKey) {
        StringBuilder sb = new StringBuilder();
        for (String name : SIGNED_FIELDS) {
            String v = fields.get(name);
            if (v == null || v.isEmpty() || "0".equals(v)) continue;
            if (!sb.isEmpty()) sb.append(',');
            sb.append(name).append('=').append(v);
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secretKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getEncoder().encodeToString(mac.doFinal(sb.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("Không ký được form SePay", e);
        }
    }

    /**
     * Gửi form thanh toán từ phía máy chủ và lấy địa chỉ trang thanh toán công khai mà SePay chuyển tới
     * (303 → https://pay.sepay.vn/v1/checkout?...). Link này mở được trên mọi thiết bị (điện thoại quét QR ở kiosk),
     * không cần backend có địa chỉ công khai. Lỗi / SePay không chuyển tiếp: null (dùng trang nội bộ thay thế).
     */
    public String initCheckout(long code, long amount, String description) {
        return initCheckout(code, amount, description, null);
    }

    public String initCheckout(long code, long amount, String description, PaymentRedirects.Urls urls) {
        if (!props.configured()) return null;
        StringBuilder body = new StringBuilder();
        Map<String, String> form = checkoutForm(code, amount, description, urls);
        for (Map.Entry<String, String> field : form.entrySet()) {
            if (!body.isEmpty()) body.append('&');
            String encodedName = URLEncoder.encode(field.getKey(), StandardCharsets.UTF_8);
            String encodedValue = URLEncoder.encode(field.getValue(), StandardCharsets.UTF_8);
            body.append(encodedName).append('=').append(encodedValue);
        }
        try {
            HttpResponse<Void> res = browser.send(HttpRequest.newBuilder(URI.create(props.checkoutUrl()))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(), HttpResponse.BodyHandlers.discarding());
            // Giá trị đầu tiên của header Location (nếu có).
            List<String> locations = res.headers().allValues("Location");
            String location = locations.isEmpty() ? null : locations.get(0);
            if (res.statusCode() / 100 == 3 && location != null && location.contains("/v1/checkout")) {
                URI target = URI.create(props.checkoutUrl()).resolve(location);
                if ("https".equals(target.getScheme()) && target.getHost() != null && target.getHost().endsWith("sepay.vn")) {
                    return target.toString();
                }
            }
            log.warn("SePay checkout init for {} answered {} without a checkout redirect", invoice(code), res.statusCode());
        } catch (IOException | RuntimeException e) {
            log.warn("SePay checkout init for {} failed: {}", invoice(code), e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return null;
    }

    /**
     * Trạng thái đơn ở SePay (GET /v1/order/detail/{invoice}, Basic merchantId:secretKey). Tài liệu chưa công bố đủ
     * cấu trúc trả về, nên đọc mềm: tìm order_status / order_amount / transaction_id ở bất kỳ đâu trong JSON.
     * Chưa có đơn (khách chưa mở trang SePay) hoặc lỗi: empty.
     */
    /** Trạng thái đơn ở SePay; null nếu chưa cấu hình hoặc không đọc được. */
    public OrderStatus status(long code) {
        if (!props.configured()) {
            return null;
        }
        try {
            String body = http.get().uri("/v1/order/detail/{invoice}", invoice(code))
                    .header("Authorization", basicAuth()).accept(MediaType.APPLICATION_JSON)
                    .retrieve().body(String.class);
            JsonNode json = mapper.readTree(body);
            String status = text(json.findValue("order_status"));
            String amount = text(json.findValue("order_amount"));
            boolean captured = "CAPTURED".equalsIgnoreCase(status);
            long paidAmount = 0;
            if (amount != null) {
                paidAmount = (long) Double.parseDouble(amount);
            }
            return new OrderStatus(captured, paidAmount, text(json.findValue("transaction_id")),
                    instant(text(json.findValue("created_at"))));
        } catch (RuntimeException e) {
            log.debug("SePay order {} not available: {}", invoice(code), e.getMessage());
            return null;
        }
    }

    /** Hủy đơn ở SePay khi phiếu hết hạn / bị thay (POST /v1/order/cancel); lỗi chỉ ghi log. */
    public void cancel(long code) {
        if (!props.configured()) return;
        try {
            http.post().uri("/v1/order/cancel").header("Authorization", basicAuth())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(mapper.writeValueAsString(Map.of("order_invoice_number", invoice(code))))
                    .retrieve().toBodilessEntity();
        } catch (RuntimeException e) {
            log.debug("SePay cancel {} skipped: {}", invoice(code), e.getMessage());
        }
    }

    /** Thời điểm SePay ghi (ISO, hoặc "yyyy-MM-dd HH:mm:ss" giờ Việt Nam); null nếu không đọc được. */
    static Instant instant(String value) {
        if (value == null || value.isBlank()) return null;
        String v = value.trim();
        try {
            return Instant.parse(v);
        } catch (java.time.format.DateTimeParseException ignored) {
            // thử dạng không có múi giờ
        }
        try {
            return java.time.LocalDateTime.parse(v.replace(' ', 'T')).atZone(java.time.ZoneId.of("Asia/Ho_Chi_Minh"))
                    .toInstant();
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }

    private String basicAuth() {
        String raw = props.getMerchantId().trim() + ":" + props.getSecretKey().trim();
        return "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static String text(JsonNode node) {
        return node == null || node.isNull() ? null : node.asString();
    }
}
