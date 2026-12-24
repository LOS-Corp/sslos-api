package com.laundry.order;

import com.laundry.device.DeviceEvents;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineReservation;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** UAT G4: mất điện, bo khởi động lại hay nhân viên dừng máy không phải là khách tự dừng; khách được chạy lại miễn phí. */
class InterruptedMachineFlowTest extends OrderFlowTestBase {

    @Autowired
    EntityManager em;
    @Autowired
    StaffOrderService staff;

    /** Lượt giặt chạy từ 20 phút trước, giữ máy tới {@code holdTo}; lần cuối báo đang chạy {@code lastReport} phút trước. */
    private OrderLeg running(Order o, int expectedEnd, int lastReport, int holdTo) {
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.RUNNING, -20, holdTo);
        l.setStartedAt(in(-20));
        l.setExpectedEndAt(in(expectedEnd));
        legs.saveAndFlush(l);
        jdbc.update("update order_legs set updated_at = ? where id = ?", Timestamp.from(in(-lastReport)), l.getId());
        em.refresh(l);
        return l;
    }

    private void idle(Machine m, long uptimeSeconds) {
        runs.onSnapshot(new DeviceEvents.Snapshot("ESP-TEST", m.getId(), null, "status", JsonMapper.builder().build().readTree(
                "{\"status\":\"AVAILABLE\",\"phase\":\"IDLE\",\"running\":false,\"runId\":\"\",\"uptimeSeconds\":" + uptimeSeconds + "}")));
        legs.flush();
    }

    private static final long BOOTED_LONG_AGO = 100_000;

    private long notices(Order o, String title) {
        return jdbc.queryForObject("select count(*) from notifications where order_id = ? and channel = 'IN_APP'"
                + " and payload->>'title' = ?", Long.class, o.getId(), title);
    }

    /** Khách được mời chạy lại trên máy này. Nhân viên thấy cùng các máy, thêm chính máy cũ khi nó dùng được (HT6-02). */
    private boolean offered(Order o, Machine m) {
        boolean customerSees = false;
        for (MachineSwitchService.Option x : switches.options(o.getId(), 1, com.laundry.order.MachineSwitch.Reason.BROKEN, who)) {
            customerSees |= x.getMachineId().equals(m.getId());
        }
        boolean staffSees = false;
        for (StaffOrderService.SwitchOption x : staff.rerunOptions(o.getId(), 1)) staffSees |= x.getMachineId().equals(m.getId()) && x.getBlockedReason() == null;
        if (!m.getId().equals(w1.getId())) assertThat(staffSees).isEqualTo(customerSees);
        return customerSees;
    }

    @Test
    void aPowerCutInterruptsTheLegAndTheSameMachineCanRunItAgain() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = running(o, 10, 1, 60);
        idle(w1, 20);
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.INTERRUPTED);
        assertThat(l.isStoppedByCustomer()).isFalse();
        assertThat(o.getStatus()).isEqualTo(Order.Status.IN_PROGRESS);
        assertThat(notices(o, "Máy đã xong")).isZero();
        assertThat(notices(o, "Máy G1W1 dừng giữa chừng")).isEqualTo(1);
        assertThat(support.reservation(l).isActive()).isTrue();
        assertThat(offered(o, w1)).isTrue();

        switches.change(o.getId(), 1, w1.getId(), MachineSwitch.Reason.BROKEN, false, who);
        assertThat(l.getMachineId()).isEqualTo(w1.getId());
        assertThat(l.getStartedAt()).isNull();
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.ACTIVATED);
    }

    @Test
    void aLongPowerCutIsNotTakenForAFinishedCycle() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = running(o, -5, 15, 30);
        idle(w1, 20);
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.INTERRUPTED);
    }

    @Test
    void anIdleMachineAtTheExpectedEndIsFinished() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = running(o, 0, 1, 30);
        idle(w1, BOOTED_LONG_AGO);
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.AWAITING_UNLOAD);
        assertThat(notices(o, "Máy đã xong")).isEqualTo(1);
    }

    @Test
    void aStaffStopFromTheMachinePageLetsTheCustomerRerunElsewhereOnly() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = running(o, 10, 1, 60);
        idle(w1, BOOTED_LONG_AGO);
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.INTERRUPTED);
        assertThat(offered(o, w1)).isFalse();
        assertThat(offered(o, w2)).isTrue();
    }

    @Test
    void theDryerStaysClosedUntilTheWashIsRunAgain() {
        Order o = order(Order.Service.WASH_DRY, in(-40));
        running(o, 10, 1, 30);
        OrderLeg dry = leg(o, 2, d1, OrderLeg.Status.SCHEDULED, 10, 80);
        idle(w1, 20);
        assertThat(dry.getStatus()).isEqualTo(OrderLeg.Status.SCHEDULED);
        assertThat(dry.getActivatedAt()).isNull();
    }

    @Test
    void theNextCustomerKeepsTheirTimeAndStaffCheckTheDrumWhenTheHoldEnds() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = running(o, -10, 18, -1);
        MachineReservation next = support.reserve(w1.getId(), in(5), in(65));
        idle(w1, 20);
        assertThat(offered(o, w1)).isFalse();
        List<UUID> over = legs.interruptedHoldOver(now);
        assertThat(over).contains(l.getId());
        runs.interruptedHoldOver(l.getId());
        legs.flush();
        assertThat(support.reservation(l).isActive()).isFalse();
        assertThat(legs.machinesAwaitingDrumCheck(List.of(w1.getId()))).containsExactly(w1.getId());
        assertThat(legs.interruptedHoldOver(now)).doesNotContain(l.getId());
        assertThat(reservations.findById(next.getId()).get().getStartsAt()).isEqualTo(in(5));
        // Vẫn còn quyền chạy lại ở máy khác.
        assertThat(offered(o, w2)).isTrue();
    }

    @Test
    void droppingTheLegAsksStaffToCheckTheDrum() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = running(o, 10, 1, 60);
        idle(w1, 20);
        switches.cancelInterrupted(o.getId(), 1, who);
        legs.flush();
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.CANCELLED);
        assertThat(support.reservation(l).isActive()).isFalse();
        assertThat(legs.machinesAwaitingDrumCheck(List.of(w1.getId()))).containsExactly(w1.getId());
        assertThat(o.getCancellationKind()).isEqualTo(Order.CancellationKind.STORE_FAULT);
    }
}
