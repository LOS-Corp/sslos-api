package com.laundry.payment;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * Hỏi payOS trạng thái các phiếu payOS đang chờ (mỗi 5 giây): bù webhook bị lỡ hoặc chưa khai báo, giống SePaySync.
 * Dùng cùng mã giao dịch ngân hàng với webhook nên một khoản chỉ ghi một lần.
 */
@Component
@ConditionalOnProperty(prefix = "app.jobs", name = "enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class PayOsSync {

    private final PaymentService payments;
    private final PayOsGateway payos;
    private final JdbcTemplate jdbc;

    @Scheduled(fixedDelay = 5_000, initialDelay = 30_000)
    public void sync() {
        if (payos.simulated()) return;
        List<Map<String, Object>> pending = jdbc.queryForList("select payos_order_code from payment_intents\n"
                + "where status = 'PENDING' and gateway = 'PAYOS' and payos_order_code is not null\n"
                + "  and expires_at > now() - interval '2 minutes'\n"
                + "union all select c.order_code from payment_intent_old_codes c\n"
                + "join payment_intents i on i.id = c.payment_intent_id\n"
                + "where i.status = 'PENDING' and c.gateway = 'PAYOS' and i.expires_at > now() - interval '2 minutes'\n");
        for (Map<String, Object> row : pending) {
            long code = ((Number) row.get("payos_order_code")).longValue();
            PayOsGateway.PaidLink paid = payos.paid(code);
            if (paid == null) continue;
            try {
                Payment p = payments.onGatewayPaid(code, paid.getAmount(), paid.getReference(), paid.getPayerBin(),
                        paid.getPayerAccount(), paid.getPayerName(), null);
                if (p != null) log.info("payOS sync: {} {}", code, p.getStatus());
            } catch (RuntimeException e) {
                log.warn("payOS sync {} failed: {}", code, e.getMessage());
            }
        }
    }
}
