package com.laundry.order;

import com.laundry.common.error.BusinessException;
import com.laundry.device.DeviceCommandService;
import com.laundry.device.DeviceEvents;
import com.laundry.machine.Machine;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Timestamp;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** UAT G5: bo chết hẳn khi máy đang chạy thì lượt không kẹt ở "Đang chạy"; khách chạy lại, cửa hàng sửa được máy. */
class LostMachineFlowTest extends OrderFlowTestBase {

    @Autowired
    EntityManager em;
    @Autowired
    StaffOrderService staff;

    private OrderLeg running(Order o, int expectedEnd, int lastReport) {
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.RUNNING, -20, 30);
        l.setStartedAt(in(-20));
        l.setExpectedEndAt(in(expectedEnd));
        legs.saveAndFlush(l);
        jdbc.update("update order_legs set updated_at = ? where id = ?", Timestamp.from(in(-lastReport)), l.getId());
        em.refresh(l);
        return l;
    }

    private void link(Machine m, DeviceCommandService.Link link) {
        when(devices.link(m.getId())).thenReturn(link);
        when(devices.isOnline(m.getId())).thenReturn(link == DeviceCommandService.Link.ONLINE);
    }

    private void snapshot(Machine m, String body) {
        runs.onSnapshot(new DeviceEvents.Snapshot("ESP-TEST", m.getId(), null, "status",
                JsonMapper.builder().build().readTree(body)));
        legs.flush();
    }

    private long notices(Order o, String title) {
        return jdbc.queryForObject("select count(*) from notifications where order_id = ? and channel = 'IN_APP'"
                + " and payload->>'title' = ?", Long.class, o.getId(), title);
    }

    private List<OrderLeg> blocking() {
        return legs.onMachine(w1.getId(), List.of(OrderLeg.Status.ACTIVATED, OrderLeg.Status.RUNNING,
                OrderLeg.Status.AWAITING_UNLOAD));
    }

    @Test
    void aShortDropChangesNothing() {
        OrderLeg l = running(order(Order.Service.WASH, in(-40)), 10, 1);
        link(w1, DeviceCommandService.Link.RECONNECTING);
        runs.linkLost(l.getId());
        link(w1, DeviceCommandService.Link.ONLINE);
        runs.linkLost(l.getId());
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.RUNNING);
    }

    @Test
    void aLostMachineInterruptsTheLegAndTheCustomerRerunsElsewhere() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = running(o, 10, 3);
        link(w1, DeviceCommandService.Link.LOST);
        runs.linkLost(l.getId());
        legs.flush();
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.INTERRUPTED);
        assertThat(l.canRerunOnSameMachine()).isFalse();
        assertThat(notices(o, "Máy G1W1 dừng giữa chừng")).isEqualTo(1);
        assertThat(blocking()).isEmpty();

        switches.change(o.getId(), 1, w2.getId(), MachineSwitch.Reason.BROKEN, false, who);
        assertThat(l.getMachineId()).isEqualTo(w2.getId());
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.ACTIVATED);
    }

    @Test
    void aMachineLostInItsLastMinuteCountsAsFinished() {
        OrderLeg l = running(order(Order.Service.WASH, in(-40)), -2, 3);
        link(w1, DeviceCommandService.Link.LOST);
        runs.linkLost(l.getId());
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.AWAITING_UNLOAD);
    }

    @Test
    void aMachineLostEarlyIsInterruptedEvenAfterItsExpectedEnd() {
        OrderLeg l = running(order(Order.Service.WASH, in(-40)), -2, 15);
        link(w1, DeviceCommandService.Link.LOST);
        runs.linkLost(l.getId());
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.INTERRUPTED);
    }

    @Test
    void theDryerStaysClosedWhenTheWasherIsLost() {
        Order o = order(Order.Service.WASH_DRY, in(-40));
        OrderLeg l = running(o, 10, 3);
        OrderLeg dry = leg(o, 2, d1, OrderLeg.Status.SCHEDULED, 10, 80);
        link(w1, DeviceCommandService.Link.LOST);
        runs.linkLost(l.getId());
        assertThat(dry.getStatus()).isEqualTo(OrderLeg.Status.SCHEDULED);
        assertThat(dry.getActivatedAt()).isNull();
    }

    @Test
    void staffRecordAStoreFaultWhileTheMachineIsOffline() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = running(o, 10, 1);
        link(w1, DeviceCommandService.Link.RECONNECTING);
        assertThatThrownBy(() -> staff.stop(o.getId(), 1, false, "Khách nhờ dừng"))
                .isInstanceOf(BusinessException.class).hasMessageContaining("mất kết nối");
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.RUNNING);

        staff.stop(o.getId(), 1, true, "Cháy bo");
        legs.flush();
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.INTERRUPTED);
        assertThat(notices(o, "Máy G1W1 dừng giữa chừng")).isEqualTo(1);
        assertThat(blocking()).isEmpty();
        verify(devices, never()).send(any(), any());
    }

    @Test
    void aMachineStillRunningAnInterruptedLegIsStoppedOnceItIsBack() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = running(o, 10, 1);
        link(w1, DeviceCommandService.Link.RECONNECTING);
        staff.stop(o.getId(), 1, true, "Rò nước");
        legs.flush();
        link(w1, DeviceCommandService.Link.ONLINE);
        String body = "{\"machineId\":\"G1W1\",\"status\":\"WASHING\",\"phase\":\"WASHING\",\"running\":true,\"remainingSeconds\":500,"
                + "\"runId\":\"" + l.getId() + "\"}";
        snapshot(w1, body);
        ArgumentCaptor<DeviceCommandService.Spec> sent = ArgumentCaptor.forClass(DeviceCommandService.Spec.class);
        verify(devices).trySend(any(), sent.capture());
        assertThat(sent.getValue().getType()).isEqualTo("STOP");
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.INTERRUPTED);

        when(devices.stopSentSince(any(), any())).thenReturn(true);
        snapshot(w1, body);
        verify(devices).trySend(any(), any());
    }

    @Test
    void aBoardThatComesBackWithAnErrorTakesTheMachineOutOfService() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = running(o, 10, 3);
        link(w1, DeviceCommandService.Link.LOST);
        runs.linkLost(l.getId());
        legs.flush();
        link(w1, DeviceCommandService.Link.ONLINE);
        snapshot(w1, "{\"status\":\"ERROR\",\"phase\":\"ERROR\",\"running\":false,\"error\":\"LINK_LOST\",\"runId\":\""
                + l.getId() + "\"}");
        assertThat(w1.getAdminStatus()).isEqualTo(Machine.AdminStatus.ERROR);
        assertThat(l.getInterruptionReason()).isEqualTo("Máy mất kết nối khi đang chạy");
        assertThat(notices(o, "Máy G1W1 dừng giữa chừng")).isEqualTo(1);
    }
}
