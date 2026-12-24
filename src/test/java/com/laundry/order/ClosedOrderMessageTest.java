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

    /** L2-01: đơn chờ kiểm lồng nói giờ máy xong; không có thì mới dùng giờ đóng đơn. */
    @Test
    void anUncheckedDrumTellsWhenTheMachineFinished() {
        OrderLeg washer = new OrderLeg();
        washer.setFinishedAt(Instant.parse("2026-12-10T17:00:00Z"));
        OrderLeg dryer = new OrderLeg();
        dryer.setFinishedAt(Instant.parse("2026-12-10T18:07:00Z"));
        dryer.setDrumCheckDueAt(Instant.parse("2026-12-10T18:12:00Z"));
        Order o = order(Order.Status.COMPLETED);
        assertThat(CheckInService.closedMessage(o, java.util.List.of(washer, dryer), l -> false))
                .startsWith("Đơn 4WC6YT đã xong lúc 01:07 ngày 11/12, chưa xác nhận lấy đồ.");
        dryer.setFinishedAt(null);
        assertThat(CheckInService.closedMessage(o, java.util.List.of(washer, dryer), l -> false)).startsWith("Đơn 4WC6YT đã xong lúc 01:10 ngày 11/12");
    }

    /** HT1-14: nhân viên dừng máy khi gần xong thì không nói "đã xong". */
    @Test
    void aMachineStoppedByStaffIsNotCalledFinished() {
        OrderLeg washer = new OrderLeg();
        washer.setFinishedAt(Instant.parse("2026-12-10T17:00:00Z"));
        washer.setDrumCheckDueAt(Instant.parse("2026-12-10T17:15:00Z"));
        assertThat(CheckInService.closedMessage(order(Order.Status.COMPLETED), java.util.List.of(washer), l -> l == washer))
                .startsWith("Đơn 4WC6YT đã dừng lúc 00:00 ngày 11/12, chưa xác nhận lấy đồ.");
    }

    /** L1B-02: nơi công khai nói vì sao cửa hàng hủy đơn, không lộ lời nhân viên ghi. */
    @Test
    void theCloseHintExplainsAStoreFaultWithoutQuotingStaff() {
        Order o = order(Order.Status.CANCELLED);
        o.setCancellationKind(Order.CancellationKind.STORE_FAULT);
        o.setCancelReason("Máy W-1 tạm ngừng để kiểm tra, không có máy thay thế");
        assertThat(CancellationRules.closeHint(o)).isEqualTo("Máy của đơn không dùng được và cửa hàng không còn máy khác trống.");
        o.setCancelReason("Máy D-1 báo lỗi, không có máy thay thế. Bạn vẫn đặt được lượt giặt riêng");
        assertThat(CancellationRules.closeHint(o)).startsWith("Máy sấy của đơn không dùng được").endsWith("Bạn vẫn đặt được lượt giặt riêng.");
        o.setCancelReason("Máy mất kết nối trong giờ check-in");
        assertThat(CancellationRules.closeHint(o)).isEqualTo("Máy mất kết nối trong giờ check-in.");
        o.setCancelReason("Khách la lối, cho nghỉ");
        assertThat(CancellationRules.closeHint(o)).isEqualTo("Cửa hàng đã hủy đơn này vì sự cố phía cửa hàng.");
        o.setCancellationKind(Order.CancellationKind.CUSTOMER);
        assertThat(CancellationRules.closeHint(o)).isNull();
    }

    @Test
    void missingTimeIsLeftOut() {
        Order o = order(Order.Status.CANCELLED);
        o.setCancelledAt(null);
        assertThat(CheckInService.closedMessage(o)).isEqualTo("Đơn 4WC6YT đã bị huỷ.");
    }
}
