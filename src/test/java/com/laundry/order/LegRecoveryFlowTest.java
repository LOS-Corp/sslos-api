package com.laundry.order;

import com.laundry.common.error.BusinessException;
import com.laundry.device.DeviceCommand;
import com.laundry.device.DeviceCommandService;
import com.laundry.device.DeviceEvents;
import com.laundry.machine.Machine;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Các đường cứu lượt: dừng máy giặt, máy sấy từ chối / đổi máy, mất tin STARTED, thu quyền START cũ (UAT G6, G7, G15, G16, G24–G28, G67). */
class LegRecoveryFlowTest extends OrderFlowTestBase {

    @Autowired
    StaffOrderService staff;
    @Autowired
    CheckInService checkIn;
    @Autowired
    ActivationService activation;

    /** Giặt + sấy: máy giặt đang chạy, máy sấy giữ từ {@code dryFrom} tới {@code dryTo}. */
    private Order combo(int dryFrom, int dryTo) {
        Order o = order(Order.Service.WASH_DRY, in(-40));
        OrderLeg w = leg(o, 1, w1, OrderLeg.Status.RUNNING, -30, 20);
        w.setStartedAt(in(-30));
        w.setExpectedEndAt(in(0));
        legs.saveAndFlush(w);
        leg(o, 2, d1, OrderLeg.Status.SCHEDULED, dryFrom, dryTo);
        return o;
    }

    private OrderLeg legNo(Order o, int no) {
        return support.legs(o.getId()).get(no - 1);
    }

    /** Lệnh mở máy gần nhất của chặng, như bo đã nhận. */
    private DeviceCommand authorized(OrderLeg l, String deviceId) {
        DeviceCommand c = new DeviceCommand();
        c.setDeviceId(deviceId);
        c.setCommandType("AUTHORIZE_START");
        c.setOrderLegId(l.getId());
        when(devices.lastAuthorization(l.getId())).thenReturn(c);
        when(devices.find(c.getId())).thenReturn(c);
        when(devices.machineTarget(l.getMachineId())).thenReturn(new DeviceCommandService.Target(deviceId, "M"));
        return c;
    }

    private List<DeviceCommandService.Spec> sent(String type) {
        ArgumentCaptor<DeviceCommandService.Spec> specs = ArgumentCaptor.forClass(DeviceCommandService.Spec.class);
        verify(devices, atLeast(0)).trySend(any(), specs.capture());
        List<DeviceCommandService.Spec> out = new ArrayList<>();
        for (DeviceCommandService.Spec s : specs.getAllValues()) if (type.equals(s.getType())) out.add(s);
        return out;
    }

    private void refuse(OrderLeg l, DeviceCommand c) {
        runs.onAuth(new DeviceEvents.Auth(c.getDeviceId(), l.getMachineId(), null, "AUTH_ACK", JsonMapper.builder().build().readTree(
                "{\"authorizationId\":\"" + c.getId() + "\",\"success\":false,\"reason\":\"INVALID_OR_BUSY\"}")));
        legs.flush();
    }

    private void running(UUID machineId, UUID runId) {
        runs.onSnapshot(new DeviceEvents.Snapshot("ESP-TEST", machineId, null, "status", JsonMapper.builder().build().readTree(
                "{\"status\":\"RUNNING\",\"phase\":\"RUNNING\",\"running\":true,\"remainingSeconds\":600,\"runId\":\"" + runId + "\"}")));
        legs.flush();
    }

    @Test
    void stoppingTheWasherOpensTheDryerAndTellsTheCustomer() {
        Order o = combo(0, 70);
        staff.stop(o.getId(), 1, false, "Khách xin dừng sớm");
        assertThat(legNo(o, 1).getStatus()).isEqualTo(OrderLeg.Status.AWAITING_UNLOAD);
        assertThat(legNo(o, 1).getInterruptionReason()).isEqualTo("Khách xin dừng sớm");
        assertThat(legNo(o, 2).getStatus()).isEqualTo(OrderLeg.Status.ACTIVATED);
        assertThat(jdbc.queryForObject("select count(*) from notifications where order_id = ? and type = 'CYCLE_DONE'", Long.class,
                o.getId())).isPositive();
    }

    @Test
    void anInterruptedDryerKeepsTheOrderOpenWhenTheWasherIsUnloaded() {
        Order o = combo(0, 70);
        OrderLeg wash = legNo(o, 1);
        wash.setStatus(OrderLeg.Status.AWAITING_UNLOAD);
        wash.setFinishedAt(now);
        OrderLeg dry = legNo(o, 2);
        dry.setStatus(OrderLeg.Status.INTERRUPTED);
        dry.setStartedAt(in(-1));
        dry.setInterruptionReason("Máy báo lỗi: E1");
        legs.flush();
        runs.completeUnload(wash.getId());
        assertThat(wash.getStatus()).isEqualTo(OrderLeg.Status.DONE);
        assertThat(o.getStatus()).isEqualTo(Order.Status.IN_PROGRESS);

        switches.cancelInterrupted(o.getId(), 2, who);
        assertThat(o.getStatus()).isEqualTo(Order.Status.COMPLETED);
    }

    @Test
    void scanningAfterABrokenWashPointsToTheRerunScreen() {
        Order o = combo(0, 70);
        OrderLeg wash = legNo(o, 1);
        wash.setStatus(OrderLeg.Status.INTERRUPTED);
        wash.setInterruptionReason("Máy báo lỗi: E1");
        legs.flush();
        assertThatThrownBy(() -> checkIn.staffActivate(o.getId(), "Khách quay lại")).isInstanceOf(BusinessException.class)
                .hasMessageContaining("dừng giữa chừng");
    }

    @Test
    void aDryerThatRefusesIsReplacedAndNotCountedAsLate() {
        Machine d2 = machine("G1D2", Machine.Type.DRYER, 40);
        Order o = combo(0, 70);
        runs.finish(legNo(o, 1));
        OrderLeg dry = legNo(o, 2);
        assertThat(dry.getStatus()).isEqualTo(OrderLeg.Status.ACTIVATED);
        refuse(dry, authorized(dry, "ESP-D1"));
        assertThat(dry.getStatus()).isEqualTo(OrderLeg.Status.SCHEDULED);

        runs.activateDryerIfDue(dry.getId());
        assertThat(dry.getStatus()).as("thử lại sau 30 giây").isEqualTo(OrderLeg.Status.SCHEDULED);
        dry.setActivationExpiresAt(now.minusSeconds(31));
        legs.flush();
        runs.activateDryerIfDue(dry.getId());
        assertThat(dry.getStatus()).isEqualTo(OrderLeg.Status.ACTIVATED);
        assertThat(dry.getMachineId()).isEqualTo(d2.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.IN_PROGRESS);
    }

    @Test
    void aDryerMovedToAnotherMachineOpensByItself() {
        Machine d2 = machine("G1D2", Machine.Type.DRYER, 40);
        Order o = combo(0, 70);
        runs.finish(legNo(o, 1));
        OrderLeg dry = legNo(o, 2);
        DeviceCommand old = authorized(dry, "ESP-D1");
        staff.switchMachine(o.getId(), 2, d2.getId(), "Máy kêu lạ");
        assertThat(sent("REVOKE_START")).hasSize(1);
        assertThat(sent("REVOKE_START").get(0).getFields().get("authorizationId")).isEqualTo(old.getId().toString());
        assertThat(dry.getStatus()).isEqualTo(OrderLeg.Status.SCHEDULED);
        runs.activateDryerIfDue(dry.getId());
        assertThat(dry.getStatus()).isEqualTo(OrderLeg.Status.ACTIVATED);
        assertThat(dry.getMachineId()).isEqualTo(d2.getId());
    }

    @Test
    void aDryerThatNeverOpensIsClosedAfterTheExtraTime() {
        Order o = combo(0, 70);
        runs.finish(legNo(o, 1));
        OrderLeg dry = legNo(o, 2);
        for (int i = 0; i < 2; i++) {
            dry.setStatus(OrderLeg.Status.SCHEDULED);
            dry.setActivationExpiresAt(in(-1));
            dry.setStartDeadlineAt(in(-1));
            legs.flush();
            runs.activateDryerIfDue(dry.getId());
            assertThat(dry.getStatus()).isEqualTo(i == 0 ? OrderLeg.Status.ACTIVATED : OrderLeg.Status.CANCELLED);
        }
    }

    @Test
    void aRunningSnapshotReplacesALostStartedMessage() {
        Order o = order(Order.Service.WASH, in(5));
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.ACTIVATED, 0, 60);
        l.setActivationExpiresAt(in(1));
        legs.flush();
        running(w2.getId(), l.getId());
        assertThat(l.getStatus()).as("máy khác báo").isEqualTo(OrderLeg.Status.ACTIVATED);
        running(w1.getId(), l.getId());
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.RUNNING);
        assertThat(l.getExpectedEndAt()).isBetween(in(9), in(11));
    }

    @Test
    void aLateWashMovesTheDryerInsteadOfRunningIntoTheNextCustomer() {
        Machine d2 = machine("G1D2", Machine.Type.DRYER, 40);
        Order o = combo(-40, 10);
        support.reserve(d1.getId(), in(10), in(80));
        runs.finish(legNo(o, 1));
        OrderLeg dry = legNo(o, 2);
        assertThat(dry.getMachineId()).isEqualTo(d2.getId());
        assertThat(dry.getStatus()).isEqualTo(OrderLeg.Status.ACTIVATED);
        assertThat(support.reservation(dry).getEndsAt()).isAfterOrEqualTo(in(5 + 40 + 15 + 5));
    }

    @Test
    void scanningAgainSendsTheStartPermissionAgain() {
        Order o = order(Order.Service.WASH, in(10));
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.ACTIVATED, 0, 60);
        l.setActivatedAt(now.minusSeconds(60));
        l.setActivationExpiresAt(in(2));
        l.setActivationCount(1);
        legs.flush();
        DeviceCommand old = authorized(l, "ESP-W1");
        CheckInService.Result r = checkIn.staffActivate(o.getId(), "Khách bấm START không chạy");
        assertThat(r.getOutcome()).isEqualTo(CheckInService.Outcome.ALREADY_ACTIVATED);
        assertThat(sent("REVOKE_START").get(0).getFields().get("authorizationId")).isEqualTo(old.getId().toString());
        assertThat(sent("AUTHORIZE_START")).hasSize(1);
        assertThat(((Number) sent("AUTHORIZE_START").get(0).getFields().get("expiresInSeconds")).longValue()).isBetween(60L, 120L);
        assertThat(l.getActivationCount()).isEqualTo(1);
        checkIn.staffActivate(o.getId(), "Bấm lại ngay");
        assertThat(sent("AUTHORIZE_START")).as("vừa gửi xong thì không gửi nữa").hasSize(1);
    }

    @Test
    void staffCannotCancelAnOrderWhoseMachineIsRunning() {
        Order o = combo(0, 70);
        assertThatThrownBy(() -> booking.cancelByStaff(o.getId(), true, "Khách đòi hủy")).hasMessageContaining("Máy đang chạy");
        assertThat(o.getStatus()).isEqualTo(Order.Status.IN_PROGRESS);
    }
}
