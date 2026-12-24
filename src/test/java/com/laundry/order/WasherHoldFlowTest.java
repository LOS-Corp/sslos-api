package com.laundry.order;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;

import com.laundry.machine.Machine;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** HT5-21: đồ còn ở máy giặt tới khi chuyển sang máy sấy; HT3-01, HT3-08: từng lần mua thêm phút sấy. */
class WasherHoldFlowTest extends OrderFlowTestBase {

    @Autowired
    OrderViews views;
    @Autowired
    DryerExtensionRepository extensions;

    private Order o;
    private OrderLeg wash;
    private OrderLeg dry;

    /** Giặt xong, máy sấy {@code d1} còn khách trước thêm {@code dryerFreeIn} phút nên hạn chuyển đồ lùi theo. */
    private void washDone(int dryerFreeIn) {
        for (Machine m : machinesOf(d1)) support.reserve(m.getId(), in(-5), in(300));
        support.reserve(d1.getId(), in(-30), in(dryerFreeIn));
        o = order(Order.Service.WASH_DRY, in(-40));
        wash = leg(o, 1, w1, OrderLeg.Status.RUNNING, -30, 5);
        wash.setStartedAt(in(-30));
        dry = leg(o, 2, d1, OrderLeg.Status.SCHEDULED, dryerFreeIn, dryerFreeIn + 65);
        legs.flush();
        runs.finish(wash);
        legs.flush();
    }

    private java.util.List<Machine> machinesOf(Machine keep) {
        java.util.List<Machine> others = new java.util.ArrayList<>();
        for (Machine m : machines.findByMachineTypeOrderByDisplayOrderAscCodeAsc(keep.getMachineType())) {
            if (!m.getId().equals(keep.getId())) others.add(m);
        }
        return others;
    }

    private OrderViews.LegView washer() {
        return views.view(o, false).getLegs().get(0);
    }

    private long notices() {
        orders.flush();
        return jdbc.queryForObject("select count(*) from notifications where order_id = ? and channel = 'IN_APP'"
                + " and payload->>'title' like 'Lấy đồ khỏi máy giặt trước%'", Long.class, o.getId());
    }

    @Test
    void theWasherIsHeldUntilTheTransferDeadline() {
        washDone(30);
        Instant by = dry.getStartDeadlineAt();
        assertThat(by).isAfter(in(30));
        assertThat(support.reservation(wash).getEndsAt()).isEqualTo(by.plus(Duration.ofMinutes(5)));
        assertThat(washer().getUnloadDeadlineAt()).isEqualTo(by);
        assertThat(washer().getNextCustomerAt()).isNull();
        assertThat(notices()).isZero();
    }

    @Test
    void theNextBookingIsNeverPushedAndTheCustomerIsTold() {
        support.reserve(w1.getId(), in(25), in(90));
        washDone(30);
        assertThat(support.reservation(wash).getEndsAt()).isEqualTo(in(25));
        assertThat(washer().getNextCustomerAt()).isEqualTo(in(25));
        assertThat(washer().getUnloadDeadlineAt()).isEqualTo(in(25));
        runs.holdWasherForTransfer(o.getId());
        assertThat(notices()).as("báo một lần").isEqualTo(1);
        java.time.format.DateTimeFormatter hhmm = java.time.format.DateTimeFormatter.ofPattern("HH:mm").withZone(java.time.ZoneId.of("Asia/Ho_Chi_Minh"));
        assertThat(jdbc.queryForObject("select payload->>'body' from notifications where order_id = ? and channel = 'IN_APP'"
                + " and payload->>'title' like 'Lấy đồ khỏi máy giặt trước%'", String.class, o.getId()))
                .containsSubsequence("Lấy đồ ra trước", hhmm.format(in(25)), "bỏ vào máy sấy và bấm START trước", hhmm.format(dry.getStartDeadlineAt()));
    }

    @Test
    void aLaterDeadlineMovesTheHoldAndStartingTheDryerFreesTheWasher() {
        washDone(30);
        dry.setStartDeadlineAt(in(50));
        legs.flush();
        assertThat(legs.washersAwaitingTransfer()).contains(o.getId());
        runs.holdWasherForTransfer(o.getId());
        assertThat(support.reservation(wash).getEndsAt()).isEqualTo(in(55));
        dry.setStatus(OrderLeg.Status.ACTIVATED);
        legs.flush();
        runs.unloadedByCustomer(o.getId());
        assertThat(support.reservation(wash).isActive()).isFalse();
    }

    @Test
    void everyPaidExtraIsListedSoTheReceiptAddsUp() {
        o = order(Order.Service.DRY, in(-40));
        dry = leg(o, 1, d1, OrderLeg.Status.RUNNING, -10, 60);
        dry.setStartedAt(in(-10));
        extra(10, 8_000, DryerExtension.Status.APPLIED);
        extra(10, 8_000, DryerExtension.Status.FAILED);
        extra(20, 15_000, DryerExtension.Status.EXPIRED);
        o.setTotalAmount(46_000);
        orders.flush();
        OrderViews.OrderView v = views.view(o, false);
        assertThat(v.getLegs().get(0).getExtras()).extracting(OrderViews.ExtraMinutesView::isApplied).containsExactly(true, false);
        long lines = v.getLegs().get(0).getPriceAmount();
        for (OrderViews.ExtraMinutesView e : v.getLegs().get(0).getExtras()) lines += e.getPriceAmount();
        assertThat(lines).isEqualTo(v.getTotalAmount());
    }

    private void extra(int minutes, long price, DryerExtension.Status status) {
        DryerExtension e = new DryerExtension();
        e.setOrderLegId(dry.getId());
        e.setMinutes(minutes);
        e.setPriceAmount(price);
        e.setStatus(status);
        extensions.saveAndFlush(e);
    }
}
