package com.laundry.order;

import com.laundry.device.DeviceCommandService.Link;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineReservation;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** UAT G3: máy mất kết nối thì giữ đơn đã trả tiền, không hủy ngay; khách đặt sau vẫn giữ đúng giờ. */
class OfflineMachineFlowTest extends OrderFlowTestBase {

    @Autowired
    CheckInService checkIn;
    @Autowired
    OrderJobs.OfflineReassigner job;

    private void link(Machine m, Link link) {
        when(devices.link(m.getId())).thenReturn(link);
        when(devices.isOnline(m.getId())).thenReturn(link == Link.ONLINE);
    }

    /** Cả cửa hàng mất mạng. */
    private void allDown(Link link) {
        when(devices.link(any())).thenReturn(link);
        when(devices.isOnline(any())).thenReturn(false);
    }

    private void allUp() {
        when(devices.link(any())).thenReturn(Link.ONLINE);
        when(devices.isOnline(any())).thenReturn(true);
    }

    /** Đơn đã trả đủ, chưa đến; giờ bắt đầu 5 phút trước, hạn check-in còn {@code deadline} phút. */
    private Order paid(int deadline) {
        Order o = order(Order.Service.WASH, in(deadline));
        o.setStatus(Order.Status.CONFIRMED);
        o.setCheckedInAt(null);
        return orders.saveAndFlush(o);
    }

    private CheckInService.Result scan(Order o) {
        orders.flush();
        legs.flush();
        return checkIn.staffActivate(o.getId(), "Kiểm thử G3");
    }

    private long holdNotices(Order o) {
        return jdbc.queryForObject("select count(*) from notifications where order_id = ? and channel = 'IN_APP'"
                + " and payload->>'title' like '%đang mất kết nối'", Long.class, o.getId());
    }

    @Test
    void scanningDuringAShortDropKeepsTheOrderAndOpensTheMachineOnTheNextScan() {
        Order o = paid(5);
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.SCHEDULED, -5, 60);
        link(w1, Link.RECONNECTING);
        CheckInService.Result r = scan(o);
        assertThat(r.getOutcome()).isEqualTo(CheckInService.Outcome.MACHINE_PROBLEM);
        assertThat(r.getMessage()).contains("đang kết nối lại");
        assertThat(o.getStatus()).isEqualTo(Order.Status.CONFIRMED);
        assertThat(l.getMachineId()).isEqualTo(w1.getId());

        link(w1, Link.ONLINE);
        assertThat(scan(o).getOutcome()).isEqualTo(CheckInService.Outcome.ACTIVATED);
    }

    @Test
    void aMachineLostForLongIsReplacedWhenAnotherIsFree() {
        Order o = paid(5);
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.SCHEDULED, -5, 60);
        link(w1, Link.LOST);
        assertThat(scan(o).getOutcome()).isEqualTo(CheckInService.Outcome.ACTIVATED);
        assertThat(l.getMachineId()).isEqualTo(w2.getId());
    }

    @Test
    void aWholeStoreOutageHoldsOrdersAndClosesThemAsStoreFaultOnlyAfterTheDeadline() {
        Order o = paid(5);
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.SCHEDULED, -5, 60);
        allDown(Link.RECONNECTING);
        job.reassign(l.getId());
        assertThat(holdNotices(o)).isZero();
        allDown(Link.LOST);
        job.reassign(l.getId());
        job.reassign(l.getId());
        assertThat(scan(o).getMessage()).contains("Đơn vẫn được giữ");
        assertThat(o.getStatus()).isEqualTo(Order.Status.CONFIRMED);
        assertThat(support.reservation(l).isActive()).isTrue();
        assertThat(holdNotices(o)).isEqualTo(1);

        o.setCheckinDeadlineAt(Instant.now().minusSeconds(31));
        l.setStartDeadlineAt(o.getCheckinDeadlineAt());
        booking.noShow(o.getId());
        assertThat(o.getCancellationKind()).isEqualTo(Order.CancellationKind.STORE_FAULT);
        assertThat(violation(o)).isFalse();
    }

    @Test
    void theDeadlineWaitsForAShortDropAndARealNoShowStillCounts() {
        Order o = paid(-1);
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, -11, 60);
        link(w1, Link.RECONNECTING);
        booking.noShow(o.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.CONFIRMED);
        link(w1, Link.ONLINE);
        booking.noShow(o.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.NO_SHOW);
        assertThat(violation(o)).isTrue();
    }

    @Test
    void aCustomerWhoScannedDuringTheDropIsNotANoShow() {
        Order o = paid(5);
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.SCHEDULED, -5, 60);
        link(w1, Link.RECONNECTING);
        scan(o);
        link(w1, Link.ONLINE);
        o.setCheckinDeadlineAt(Instant.now().minusSeconds(31));
        l.setStartDeadlineAt(o.getCheckinDeadlineAt());
        booking.noShow(o.getId());
        assertThat(o.getCancellationKind()).isEqualTo(Order.CancellationKind.STORE_FAULT);
    }

    private OrderLeg washDone(Order o, int dryerTo) {
        OrderLeg wash = leg(o, 1, w1, OrderLeg.Status.RUNNING, -30, 25);
        wash.setStartedAt(in(-30));
        OrderLeg dry = leg(o, 2, d1, OrderLeg.Status.SCHEDULED, 0, dryerTo);
        runs.finish(wash);
        return dry;
    }

    @Test
    void aDryerThatDropsWhenTheWashEndsIsOpenedLaterWithAFullTransferTime() {
        Order o = order(Order.Service.WASH_DRY, in(-40));
        link(d1, Link.LOST);
        OrderLeg dry = washDone(o, 65);
        assertThat(dry.getStatus()).isEqualTo(OrderLeg.Status.SCHEDULED);
        assertThat(holdNotices(o)).isEqualTo(1);

        // Mất mạng lâu hơn cả thời gian chuyển đồ: vẫn giữ, quét vé không báo hết giờ.
        dry.setStartDeadlineAt(in(-2));
        runs.activateDryerIfDue(dry.getId());
        assertThat(dry.getStatus()).isEqualTo(OrderLeg.Status.SCHEDULED);
        link(d1, Link.ONLINE);
        runs.activateDryerIfDue(dry.getId());
        assertThat(dry.getStatus()).isEqualTo(OrderLeg.Status.ACTIVATED);
        assertThat(dry.getStartDeadlineAt()).isAfterOrEqualTo(in(POLICY.getTransferMinutes()));
        assertThat(support.reservation(dry).getEndsAt()).isAfterOrEqualTo(in(65));
    }

    @Test
    void anOfflineDryerIsGivenUpBeforeItWouldDelayTheNextCustomer() {
        Order o = order(Order.Service.WASH_DRY, in(-40));
        link(d1, Link.LOST);
        OrderLeg dry = washDone(o, 60);
        // Giặt xong thì khoảng giữ được nới cho đủ giờ chuyển đồ; giả lập vài phút đã trôi qua: chỉ còn tới phút 60.
        assertThat(support.tryResize(dry, support.reservation(dry).getStartsAt(), in(60))).isTrue();
        MachineReservation next = support.reserve(d1.getId(), in(60), in(120));
        dry.setStartDeadlineAt(in(-1));
        runs.activateDryerIfDue(dry.getId());
        assertThat(dry.getStatus()).isEqualTo(OrderLeg.Status.CANCELLED);
        assertThat(o.getStatus()).isNotEqualTo(Order.Status.NO_SHOW);
        MachineReservation kept = reservations.findById(next.getId()).get();
        assertThat(kept.isActive()).isTrue();
        assertThat(kept.getStartsAt()).isEqualTo(in(60));
    }

    @Test
    void ordersComingUpAfterARestartAreNotTouchedUntilBoardsHadTimeToReconnect() {
        Order o = paid(20);
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 10, 70);
        allDown(Link.RECONNECTING);
        job.reassign(l.getId());
        allUp();
        job.reassign(l.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.CONFIRMED);
        assertThat(l.getMachineId()).isEqualTo(w1.getId());
    }
}
