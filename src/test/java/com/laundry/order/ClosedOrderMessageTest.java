package com.laundry.order;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** UAT B8e: tra đơn đã kết thúc thì nói rõ trạng thái và giờ, không báo chung "Mã QR đã hết hiệu lực". */
class ClosedOrderMessageTest {

    private static Order order(Order.Status status) {
        Order o = new Order();
        o.setCode("4WC6YT");
        o.setStatus(status);
        // 17:52 UTC ngày 10/12 = 00:52 ngày 11/12 giờ Việt Nam.
        o.setCancelledAt(Instant.parse("2026-12-10T17:52:00Z"));
        o.setCompletedAt(Instant.parse("2026-12-10T18:10:00Z"));
        return o;
    }

    @Test
    void eachClosedStatusHasItsOwnMessage() {
        assertThat(CheckInService.closedMessage(order(Order.Status.CANCELLED)))
                .isEqualTo("Đơn 4WC6YT đã bị huỷ lúc 00:52 ngày 11/12.");
        assertThat(CheckInService.closedMessage(order(Order.Status.COMPLETED)))
                .isEqualTo("Đơn 4WC6YT đã hoàn tất lúc 01:10 ngày 11/12. Nếu còn quên đồ, vui lòng gặp nhân viên hoặc chọn Gặp sự cố.");
        assertThat(CheckInService.closedMessage(order(Order.Status.NO_SHOW)))
                .isEqualTo("Đơn 4WC6YT đã kết thúc lúc 00:52 ngày 11/12 vì quá giờ check-in.");
        assertThat(CheckInService.closedMessage(order(Order.Status.EXPIRED)))
                .isEqualTo("Đơn 4WC6YT đã hết hạn thanh toán lúc 00:52 ngày 11/12.");
    }

    @Test
    void missingTimeIsLeftOut() {
        Order o = order(Order.Status.CANCELLED);
        o.setCancelledAt(null);
        assertThat(CheckInService.closedMessage(o)).isEqualTo("Đơn 4WC6YT đã bị huỷ.");
    }
}
