package com.laundry.assisted;

import com.laundry.order.Order;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** UAT A7c: tra mã đơn trên kiosk khi đồ đang ở cửa hàng báo trạng thái, không báo lỗi "vé locker". */
class LaundryKioskStatusTest {
    private static LaundryJob job(LaundryJob.Stage stage) {
        LaundryJob j = new LaundryJob();
        j.setStage(stage);
        j.setDueAt(Instant.parse("2026-12-11T05:00:00Z"));
        return j;
    }

    @Test
    void inStoreOrderShowsWashingStatus() {
        Order o = new Order();
        for (LaundryJob.Stage stage : new LaundryJob.Stage[] { LaundryJob.Stage.RECEIVED, LaundryJob.Stage.QUOTED, LaundryJob.Stage.PROCESSING }) {
            LaundryService.LockerScan r = LaundryService.withoutTicket(o, job(stage));
            assertThat(r.getOutcome()).isEqualTo(LaundryService.LockerOutcome.NOT_READY);
            assertThat(r.getMessage()).isEqualTo("Cửa hàng đang giặt đồ của bạn");
            assertThat(r.getUntil()).isEqualTo(Instant.parse("2026-12-11T05:00:00Z"));
            assertThat(r.getPayment()).isNull();
            assertThat(r.getCompartment()).isNull();
        }
    }

    @Test
    void finishedOrderSaysSo() {
        LaundryService.LockerScan r = LaundryService.withoutTicket(new Order(), job(LaundryJob.Stage.PICKED_UP));
        assertThat(r.getOutcome()).isEqualTo(LaundryService.LockerOutcome.USED);
        assertThat(r.getMessage()).isEqualTo("Đơn đã kết thúc");
    }
}
