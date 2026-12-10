package com.laundry.order;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** UAT A4: đơn "Hoàn tất" vì hết giờ lấy đồ vẫn báo khách là lồng đang chờ nhân viên xem. */
class DrumCheckPendingViewTest {
    @Test
    void pendingOnlyBetweenTimeoutAndStaffCheck() {
        OrderLeg leg = new OrderLeg();
        assertThat(OrderViews.drumCheckPending(leg)).isFalse();
        leg.setDrumCheckDueAt(Instant.parse("2026-12-10T01:44:00Z"));
        assertThat(OrderViews.drumCheckPending(leg)).isTrue();
        leg.setDrumCheckedAt(Instant.parse("2026-12-10T01:44:25Z"));
        assertThat(OrderViews.drumCheckPending(leg)).isFalse();
    }
}
