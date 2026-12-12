package com.laundry.payment;

import com.laundry.common.Tokens;
import com.laundry.order.Order;
import com.laundry.order.OrderRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.HtmlUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Cổng thanh toán SePay: trang chuyển sang SePay, IPN, và job hỏi trạng thái đơn (chạy được trên localhost). */
public final class SePayControllers {

    private SePayControllers() {
    }

    @RestController
    @RequiredArgsConstructor
    @Slf4j
    @Tag(name = "SePay")
    public static class SePayController {
        private final PaymentService payments;
        private final PaymentIntentRepository intents;
        private final OrderRepository orders;
        private final SePayGateway sepay;
        private final PaymentRedirects redirects;
        private final SePayProperties props;
        private final JdbcTemplate jdbc;
        private final ObjectMapper mapper;
        private final Clock clock;

        /**
         * Trang khách mở (nút "Mở trang thanh toán" / quét QR ở kiosk): tự gửi form có chữ ký sang SePay. Phiếu đã trả,
         * hết hạn hoặc bị hủy thì báo lại thay vì chuyển đi.
         */
        @GetMapping(value = "/api/payments/sepay/checkout/{code}", produces = MediaType.TEXT_HTML_VALUE)
        @Operation(summary = "Chuyển khách sang trang thanh toán SePay (form POST có chữ ký)")
        public ResponseEntity<String> checkout(@PathVariable long code) {
            PaymentIntent intent = null;
            Optional<PaymentIntent> found = intents.findByPayosOrderCode(code);
            if (found.isPresent() && found.get().getGateway() == PaymentIntent.Gateway.SEPAY) {
                intent = found.get();
            }
            if (intent == null) return page(HttpStatus.NOT_FOUND, "Không tìm thấy phiếu thanh toán.");
            if (intent.getStatus() == PaymentIntent.Status.PAID) return page(HttpStatus.OK, "Phiếu này đã được thanh toán.");
            if (intent.getStatus() != PaymentIntent.Status.PENDING || clock.instant().isAfter(intent.getExpiresAt())) {
                return page(HttpStatus.GONE, "Phiếu thanh toán đã hết hạn. Quay lại ứng dụng / kiosk để tạo phiếu mới.");
            }
            if (!sepay.configured()) return page(HttpStatus.SERVICE_UNAVAILABLE, "Cửa hàng chưa cấu hình SePay.");
            String orderCode = "";
            Optional<Order> order = orders.findById(intent.getOrderId());
            if (order.isPresent() && order.get().getCode() != null) {
                orderCode = order.get().getCode();
            }
            Map<String, String> form = sepay.checkoutForm(code, intent.getGatewayAmount(), "Thanh toan don " + orderCode,
                    redirects.forIntent(intent));
            StringBuilder inputs = new StringBuilder();
            for (Map.Entry<String, String> field : form.entrySet()) {
                inputs.append("<input type=\"hidden\" name=\"").append(HtmlUtils.htmlEscape(field.getKey()))
                        .append("\" value=\"").append(HtmlUtils.htmlEscape(field.getValue())).append("\">");
            }
            String template = "<!doctype html><html lang=\"vi\"><head><meta charset=\"utf-8\">\n"
                    + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                    + "<title>Đang chuyển sang SePay…</title></head>\n"
                    + "<body style=\"font-family:system-ui,sans-serif;display:grid;place-items:center;min-height:90vh;"
                    + "color:#334155\">\n"
                    + "<form id=\"f\" method=\"POST\" action=\"%s\">%s\n"
                    + "<p>Đang chuyển sang trang thanh toán SePay…</p><button type=\"submit\">Tiếp tục</button></form>\n"
                    + "<script>document.getElementById('f').submit()</script></body></html>\n";
            String html = template.formatted(HtmlUtils.htmlEscape(sepay.checkoutAction()), inputs);
            return ResponseEntity.ok().contentType(new MediaType(MediaType.TEXT_HTML, java.nio.charset.StandardCharsets.UTF_8))
                    .header("Cache-Control", "no-store").body(html);
        }

        /**
         * IPN của SePay (Cổng thanh toán → Cấu hình → IPN, xác thực SECRET_KEY): header X-Secret-Key phải khớp
         * SEPAY_IPN_SECRET_KEY. ORDER_PAID (order_status CAPTURED) thì ghi tiền cho phiếu SSLOS&lt;mã&gt;.
         */
        @PostMapping("/api/payments/sepay/ipn")
        @Operation(summary = "SePay báo đơn đã thanh toán (IPN)")
        public ResponseEntity<Map<String, Object>> ipn(@RequestHeader(value = "X-Secret-Key", required = false) String key,
                                                       @RequestBody JsonNode body) {
            boolean valid = SePayProperties.notBlank(props.getIpnSecretKey()) && key != null
                    && Tokens.constantTimeEquals(props.getIpnSecretKey().trim(), key.trim());
            JsonNode order = body.path("order");
            String invoice = order.path("order_invoice_number").asString("");
            String type = body.path("notification_type").asString("");
            String eventKey = "sepay:" + type + ":" + invoice + ":" + body.path("transaction").path("transaction_id").asString("");
            List<Long> ids = jdbc.queryForList("insert into payment_webhook_events (provider, event_key, signature_valid, payload)\n"
                    + "values ('SEPAY', ?, ?, cast(? as jsonb)) on conflict (provider, event_key) do update set\n"
                    + "  signature_valid = excluded.signature_valid, payload = excluded.payload, error = null\n"
                    + "where payment_webhook_events.processed_at is null\n"
                    + "  and (excluded.signature_valid or not payment_webhook_events.signature_valid) returning id\n",
                    Long.class, eventKey, valid, mapper.writeValueAsString(body));
            if (ids.isEmpty()) return ResponseEntity.ok(Map.of("success", true, "duplicate", true));
            long eventId = ids.get(0);
            if (!valid) {
                log.warn("SePay IPN for {} rejected: wrong or missing X-Secret-Key", invoice);
                jdbc.update("update payment_webhook_events set error = 'invalid secret key' where id = ?", eventId);
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("success", false));
            }
            try {
                Long code = sepay.codeOf(invoice);
                if ("ORDER_PAID".equals(type) && "CAPTURED".equalsIgnoreCase(order.path("order_status").asString(""))
                        && code != null) {
                    long amount = (long) Double.parseDouble(order.path("order_amount").asString("0"));
                    payments.onGatewayPaid(Payment.Method.SEPAY, code, amount, invoice, null, null, null, eventId);
                }
                jdbc.update("update payment_webhook_events set processed_at = now() where id = ?", eventId);
            } catch (RuntimeException e) {
                log.error("SePay IPN for {} failed", invoice, e);
                String message = String.valueOf(e.getMessage());
                jdbc.update("update payment_webhook_events set error = ? where id = ?",
                        message.substring(0, Math.min(500, message.length())), eventId);
                return ResponseEntity.internalServerError().body(Map.of("success", false));
            }
            return ResponseEntity.ok(Map.of("success", true));
        }

        private static ResponseEntity<String> page(HttpStatus status, String message) {
            String html = "<!doctype html><html lang=\"vi\"><head><meta charset=\"utf-8\">"
                    + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>Thanh toán</title></head>"
                    + "<body style=\"font-family:system-ui,sans-serif;display:grid;place-items:center;min-height:90vh\">"
                    + "<p>" + HtmlUtils.htmlEscape(message) + "</p></body></html>";
            return ResponseEntity.status(status).contentType(new MediaType(MediaType.TEXT_HTML, java.nio.charset.StandardCharsets.UTF_8))
                    .body(html);
        }
    }

    /**
     * Hỏi SePay trạng thái các phiếu SePay đang chờ (mỗi 5 giây): bù IPN bị lỡ và cho chạy thử trên localhost, nơi SePay
     * không gọi IPN tới được. Cùng mã đơn chỉ ghi một lần (provider_reference = order_invoice_number).
     */
    @Component
    @ConditionalOnProperty(prefix = "app.jobs", name = "enabled", havingValue = "true", matchIfMissing = true)
    @RequiredArgsConstructor
    @Slf4j
    public static class SePaySync {
        /** Chênh giờ chấp nhận được giữa máy chủ SePay và máy chủ này khi so thời điểm tạo hóa đơn. */
        static final java.time.Duration CLOCK_SKEW = java.time.Duration.ofMinutes(5);

        private final PaymentService payments;
        private final PaymentGateways gateways;
        private final SePayGateway sepay;
        private final JdbcTemplate jdbc;

        @Scheduled(fixedDelay = 5_000, initialDelay = 30_000)
        public void sync() {
            if (gateways.simulated() || !sepay.configured()) return;
            List<Map<String, Object>> pending = jdbc.queryForList("select payos_order_code, gateway_amount, created_at from payment_intents\n"
                    + "where status = 'PENDING' and gateway = 'SEPAY' and payos_order_code is not null\n"
                    + "  and expires_at > now() - interval '2 minutes'\n"
                    + "union all select c.order_code, i.gateway_amount, i.created_at from payment_intent_old_codes c\n"
                    + "join payment_intents i on i.id = c.payment_intent_id\n"
                    + "where i.status = 'PENDING' and c.gateway = 'SEPAY' and i.expires_at > now() - interval '2 minutes'\n");
            for (Map<String, Object> row : pending) {
                long code = ((Number) row.get("payos_order_code")).longValue();
                long expected = ((Number) row.get("gateway_amount")).longValue();
                SePayGateway.OrderStatus s = sepay.status(code);
                if (s == null || !s.isPaid()) {
                    continue;
                }
                // Hóa đơn SePay tạo trước phiếu thu: số hóa đơn trùng với một hóa đơn cũ (môi trường khác dùng chung
                // merchant, hoặc DB được tạo lại), không phải tiền của phiếu này.
                Instant intentCreated = ((java.sql.Timestamp) row.get("created_at")).toInstant();
                if (s.getCreatedAt() != null && s.getCreatedAt().isBefore(intentCreated.minus(CLOCK_SKEW))) {
                    log.warn("SePay sync: {} was created at {} before intent ({}), skipped", sepay.invoice(code),
                            s.getCreatedAt(), intentCreated);
                    continue;
                }
                try {
                    long paidAmount = s.getAmount() > 0 ? s.getAmount() : expected;
                    payments.onGatewayPaid(Payment.Method.SEPAY, code, paidAmount,
                            sepay.invoice(code), null, null, null, null);
                    log.info("SePay sync: {} paid", sepay.invoice(code));
                } catch (RuntimeException e) {
                    log.warn("SePay sync {} failed: {}", sepay.invoice(code), e.getMessage());
                }
            }
        }
    }
}
