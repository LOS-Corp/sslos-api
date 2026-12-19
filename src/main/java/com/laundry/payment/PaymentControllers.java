package com.laundry.payment;

import com.laundry.common.error.BusinessException;
import com.laundry.order.Order;
import com.laundry.order.OrderRepository;
import com.laundry.security.Actor;
import com.laundry.security.Role;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public final class PaymentControllers {

    private PaymentControllers() {
    }

    /**
     * Webhook payOS. Trả 200 khi đã xử lý hoặc bỏ qua; ghi tiền gặp lỗi thì trả 500 để payOS gửi lại, và lần gửi lại được
     * xử lý tiếp vì tin chưa xong (UAT G18). Chữ ký sai thì chỉ lưu lại, không ghi nhận tiền.
     */
    @RestController
    @RequiredArgsConstructor
    @Slf4j
    @Tag(name = "payOS webhook")
    public static class PayOsWebhookController {
        private final PaymentService payments;
        private final PayOsGateway gateway;
        private final JdbcTemplate jdbc;
        private final ObjectMapper mapper;

        @PostMapping("/api/payments/payos/webhook")
        public ResponseEntity<Map<String, Object>> webhook(@RequestBody JsonNode body) {
            JsonNode data = body.path("data");
            String signature = body.path("signature").asString(null);
            boolean valid = gateway.verify(data, signature);
            long orderCode = data.path("orderCode").asLong(0);
            String reference = data.path("reference").asString("");
            String key = orderCode + ":" + reference;
            List<Long> ids = jdbc.queryForList("insert into payment_webhook_events (provider, event_key, signature_valid, payload)\n"
                    + "values ('PAYOS', ?, ?, cast(? as jsonb)) on conflict (provider, event_key) do update set\n"
                    + "  signature_valid = excluded.signature_valid, payload = excluded.payload, error = null\n"
                    + "where payment_webhook_events.processed_at is null\n"
                    + "  and (excluded.signature_valid or not payment_webhook_events.signature_valid) returning id\n",
                    Long.class, key, valid, mapper.writeValueAsString(body));
            if (ids.isEmpty()) return ResponseEntity.ok(Map.of("success", true, "duplicate", true));
            long eventId = ids.get(0);
            if (!valid) {
                log.warn("payOS webhook with invalid signature for orderCode {}", orderCode);
                jdbc.update("update payment_webhook_events set error = 'invalid signature' where id = ?", eventId);
                return ResponseEntity.ok(Map.of("success", true));
            }
            boolean paid = "00".equals(body.path("code").asString("")) && "00".equals(data.path("code").asString("00"));
            try {
                if (paid) {
                    payments.onGatewayPaid(orderCode, data.path("amount").asLong(0), reference,
                            data.path("counterAccountBankId").asString(null),
                            data.path("counterAccountNumber").asString(null),
                            data.path("counterAccountName").asString(null), eventId);
                }
                jdbc.update("update payment_webhook_events set processed_at = now() where id = ?", eventId);
            } catch (RuntimeException e) {
                log.error("payOS webhook {} failed", key, e);
                jdbc.update("update payment_webhook_events set error = ? where id = ?",
                        String.valueOf(e.getMessage()).substring(0, Math.min(500, String.valueOf(e.getMessage()).length())), eventId);
                return ResponseEntity.internalServerError().body(Map.of("success", false));
            }
            return ResponseEntity.ok(Map.of("success", true));
        }
    }

    /** Cổng thanh toán khách chọn được (cổng mặc định đứng đầu). */
    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Công khai · Thanh toán")
    public static class PaymentMethodsController {
        private final PaymentGateways gateways;

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class PaymentMethods {
            private final PaymentIntent.Gateway defaultGateway;
            private final java.util.List<PaymentIntent.Gateway> gateways;

            public PaymentMethods(PaymentIntent.Gateway defaultGateway, java.util.List<PaymentIntent.Gateway> gateways) {
                this.defaultGateway = defaultGateway;
                this.gateways = gateways;
            }
        }

        @GetMapping("/api/public/payment-methods")
        @Operation(summary = "Các cổng thanh toán đang bật và cổng mặc định")
        public PaymentMethods methods() {
            return new PaymentMethods(gateways.active(), gateways.available());
        }
    }

    /**
     * Giả lập khách đã chuyển khoản đúng QR. Chỉ nhận khi cổng thanh toán đang giả lập
     * (PAYMENT_SIMULATION_ENABLED=true hoặc chưa cấu hình khóa payOS), khớp với lúc phiếu thu được tạo QR giả;
     * có khóa payOS thật thì luôn trả 404.
     * <p>
     * Hạ-1 (H3a): production và dev chạy cùng ảnh Docker, chỉ khác biến PAYMENT_SIMULATION_ENABLED, nên bật nhầm biến là
     * ai cũng "trả tiền" được cho phiếu thu bất kỳ. Vì vậy /api/dev/** phải đăng nhập, và chỉ chủ phiếu thu được giả lập:
     * khách tạo phiếu / khách của đơn, kiosk đã tạo phiếu, hoặc quản trị viên / chủ cửa hàng. Người khác nhận đúng 404 như
     * khi giả lập tắt để không lộ phiếu thu nào tồn tại.
     * <p>
     * Hạn chế: kiosk phải gửi khóa (X-Kiosk-Key); kiosk chạy chế độ dùng chung không có khóa chỉ được nhận diện trên
     * /api/kiosk/** (AuthFilter) nên không giả lập được. Chấp nhận vì đây là tiện ích dev, production tắt giả lập và kiosk
     * dev đều có khóa; không mở thêm đường dưới /api/kiosk.
     */
    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Dev · Giả lập thanh toán")
    public static class SimulationController {
        static final String NOT_FOUND = "chức năng giả lập thanh toán";

        private final PaymentService payments;
        private final PaymentGateways gateway;
        private final OrderRepository orders;

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class SimulateBody {
            private final Long amount;

            public SimulateBody(Long amount) {
                this.amount = amount;
            }
        }

        @PostMapping("/api/dev/payments/{intentId}/simulate")
        @Operation(summary = "Giả lập tiền về cho phiếu thu (mặc định đúng số tiền)")
        public Map<String, Object> simulate(@PathVariable UUID intentId, @RequestBody(required = false) SimulateBody body) {
            PaymentIntent i;
            try {
                i = payments.intent(intentId);
            } catch (BusinessException e) {
                // Phiếu không tồn tại trả đúng câu như phiếu của người khác, để không dò được phiếu nào có thật.
                throw BusinessException.notFound(NOT_FOUND);
            }
            if (!gateway.simulated(i.getGateway()) || !mayPay(i, Actor.current())) throw BusinessException.notFound(NOT_FOUND);
            if (i.getPayosOrderCode() == null) return Map.of("result", "NO_GATEWAY_PART");
            long amount = body != null && body.getAmount() != null ? body.getAmount() : i.getGatewayAmount();
            String reference = "SIM" + UUID.randomUUID().toString().substring(0, 12);
            Payment p = payments.onGatewayPaid(PaymentGateways.methodOf(i), i.getPayosOrderCode(), amount, reference,
                    "970436", "0123456789", "NGUYEN VAN A", null);
            if (p == null) {
                return Map.of("result", "IGNORED");
            }
            Map<String, Object> result = Map.of("result", p.getStatus().name(), "receiptNo", p.getReceiptNo());
            return result;
        }

        /** Chủ phiếu thu: người tạo phiếu, khách của đơn, kiosk đã tạo phiếu; quản trị viên và chủ cửa hàng giả lập được mọi phiếu. */
        boolean mayPay(PaymentIntent intent, Actor actor) {
            if (actor instanceof Actor.Kiosk) {
                return ((Actor.Kiosk) actor).getId().equals(intent.getKioskId());
            }
            if (!(actor instanceof Actor.User)) return false;
            Actor.User user = (Actor.User) actor;
            if (user.has(Role.ADMIN) || user.has(Role.OWNER)) return true;
            if (user.getId().equals(intent.getCreatedBy())) return true;
            if (intent.getOrderId() == null) return false;
            Optional<Order> order = orders.findById(intent.getOrderId());
            return order.isPresent() && user.getId().equals(order.get().getCustomerId());
        }
    }
}
