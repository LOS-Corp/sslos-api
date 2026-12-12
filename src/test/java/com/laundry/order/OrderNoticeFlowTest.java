package com.laundry.order;

import com.laundry.machine.Machine;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** UAT G2: một đơn có nhiều sự việc cùng loại tin thì khách nhận đủ, cùng một sự việc gọi lại thì không trùng. */
class OrderNoticeFlowTest extends OrderFlowTestBase {

    @Autowired
    NotificationService notifications;
    @Autowired
    DrumCheckService drums;

    private List<String> titles(Order o, Notification.Channel channel) {
        return jdbc.queryForList("select payload->>'title' from notifications where order_id = ? and channel = ?"
                + " and status = 'PENDING' order by scheduled_at", String.class, o.getId(), channel.name());
    }

    private long count(Order o, String title) {
        long app = titles(o, Notification.Channel.IN_APP).stream().filter(title::equals).count();
        assertThat(titles(o, Notification.Channel.EMAIL).stream().filter(title::equals).count()).isEqualTo(app);
        return app;
    }

    private OrderLeg running(Order o, int no, Machine m, int from, int to) {
        OrderLeg l = leg(o, no, m, OrderLeg.Status.RUNNING, from, to);
        l.setStartedAt(in(from));
        return legs.saveAndFlush(l);
    }

    @Test
    void washThenDryTellsTheCustomerToMoveTheLaundryAndWhenTheDryerIsDone() {
        Order o = order(Order.Service.WASH_DRY, in(-40));
        OrderLeg wash = running(o, 1, w1, -30, 25);
        OrderLeg dry = leg(o, 2, d1, OrderLeg.Status.SCHEDULED, 0, 75);
        runs.finish(wash, false);
        runs.finish(wash, false);
        assertThat(dry.getStatus()).isEqualTo(OrderLeg.Status.ACTIVATED);
        assertThat(count(o, "Máy đã xong")).isEqualTo(1);
        assertThat(count(o, "Mời chuyển đồ sang máy sấy")).isEqualTo(1);

        dry.setStatus(OrderLeg.Status.RUNNING);
        dry.setStartedAt(Instant.now());
        runs.finish(dry, false);
        assertThat(count(o, "Máy đã xong")).isEqualTo(2);
    }

    @Test
    void anEmptyDrumIsReportedAfterTheOverdueNotice() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = running(o, 1, w1, -30, 25);
        runs.finish(l, false);
        runs.unloadTimedOut(l.getId());
        legs.flush();
        drums.confirmEmpty(w1.getId());
        drums.confirmEmpty(w1.getId());
        assertThat(count(o, "Đã hết giờ lấy đồ")).isEqualTo(1);
        assertThat(count(o, "Lồng máy G1W1 đã được kiểm tra")).isEqualTo(1);
    }

    @Test
    void everyMachineChangeIsReported() {
        Order o = order(Order.Service.WASH, in(20));
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 5, 70);
        assertThat(reassignment.reassign(o, l, "Máy G1W1 báo lỗi")).isTrue();
        assertThat(reassignment.reassign(o, l, "Máy mới báo lỗi")).isTrue();
        assertThat(count(o, "Đổi máy")).isEqualTo(2);
    }

    @Test
    void waivingAViolationIsReportedAfterTheNoShowNotice() {
        Order o = order(Order.Service.WASH, in(-1));
        o.setStatus(Order.Status.CONFIRMED);
        o.setCheckedInAt(null);
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, -11, 60);
        booking.noShow(o.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.NO_SHOW);
        booking.waiveViolation(o.getId(), "Kiosk mất điện lúc khách đến");
        assertThat(count(o, "Đơn " + o.getCode() + " đã kết thúc")).isEqualTo(1);
        assertThat(count(o, "Đơn " + o.getCode() + " được miễn vi phạm")).isEqualTo(1);
    }

    @Test
    void reschedulingTellsTheNewTimeAndKeepsRemindersWhenMovedBackToTheOldTime() {
        Order o = order(Order.Service.WASH, in(130));
        o.setStatus(Order.Status.CONFIRMED);
        o.setCheckedInAt(null);
        notifications.confirmed(at(o, 120));
        notifications.confirmed(o);
        assertThat(count(o, "Đặt lượt thành công")).isEqualTo(1);

        move(o, 240);
        move(o, 120);
        notifications.rescheduled(o);
        assertThat(count(o, "Đã đổi giờ")).isEqualTo(2);
        assertThat(titles(o, Notification.Channel.IN_APP)).containsOnlyOnce("Còn 30 phút", "Đến giờ rồi", "Sắp hết giờ check-in");
    }

    private Order at(Order o, int minutes) {
        o.setScheduledStartAt(in(minutes));
        o.setCheckinDeadlineAt(in(minutes + 10));
        return orders.saveAndFlush(o);
    }

    private void move(Order o, int minutes) {
        o.setRescheduleCount(o.getRescheduleCount() + 1);
        notifications.cancelReminders(o.getId());
        notifications.rescheduled(at(o, minutes));
    }
}
