package com.laundry.payment;

import java.util.UUID;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;

/** Phát đồng bộ trong transaction ghi nhận tiền; module đơn xử lý (xác nhận đơn, kích hoạt máy, thêm phút sấy). */
public final class PaymentEvents {

    private PaymentEvents() {
    }

    /** Phiếu thu đã trả đủ (ví + payOS). */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class IntentPaid {
        private final UUID intentId;
        private final UUID orderId;
        private final PaymentIntent.Purpose purpose;

        public IntentPaid(UUID intentId, UUID orderId, PaymentIntent.Purpose purpose) {
            this.intentId = intentId;
            this.orderId = orderId;
            this.purpose = purpose;
        }
    }

    /** Phiếu thu hết hạn mà chưa trả đủ. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class IntentExpired {
        private final UUID intentId;
        private final UUID orderId;
        private final PaymentIntent.Purpose purpose;

        public IntentExpired(UUID intentId, UUID orderId, PaymentIntent.Purpose purpose) {
            this.intentId = intentId;
            this.orderId = orderId;
            this.purpose = purpose;
        }
    }
}
