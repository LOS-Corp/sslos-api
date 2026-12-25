package com.laundry.order;

import com.laundry.common.error.BusinessException;
import com.laundry.device.DeviceCommandService;
import com.laundry.device.DeviceEvents;
import com.laundry.machine.Machine;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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

/**
 * UAT G5: bo chết hẳn khi máy đang chạy thì lượt không kẹt ở "Đang chạy"; khách chạy lại, cửa hàng sửa được máy. Bo không
 * dừng máy khi mất mạng (Hạ-3 H2): lượt chờ tới giờ dự kiến xong cộng {@link MachineRunService#LINK_LOST_END_GRACE}.
 */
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
        OrderLeg l = running(order(Order.Service.WASH, in(-40)), -3, 1);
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
        // Máy vẫn đang chạy ngoài tầm liên lạc: chưa báo khách, máy chưa nhường cho ai.
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.RUNNING);
        assertThat(notices(o, "Máy G1W1 dừng giữa chừng")).isZero();
        assertThat(blocking()).containsExactly(l);

        l.setExpectedEndAt(in(-3));
        runs.linkLost(l.getId());
        legs.flush();
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.INTERRUPTED);
        assertThat(l.getInterruptionReason()).isEqualTo(MachineRunService.LINK_LOST);
        assertThat(l.canRerunOnSameMachine()).isFalse();
        assertThat(notices(o, "Máy G1W1 dừng giữa chừng")).isEqualTo(1);
        assertThat(blocking()).isEmpty();

        switches.change(o.getId(), 1, w2.getId(), MachineSwitch.Reason.BROKEN, false, who);
        assertThat(l.getMachineId()).isEqualTo(w2.getId());
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.ACTIVATED);
    }

    @Test
    void aMachineLostInItsLastMinuteCountsAsFinishedOnceItsBoardReportsBack() {
        OrderLeg l = running(order(Order.Service.WASH, in(-40)), -1, 3);
        link(w1, DeviceCommandService.Link.LOST);
        runs.linkLost(l.getId());
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.RUNNING);

        link(w1, DeviceCommandService.Link.ONLINE);
        snapshot(w1, "{\"status\":\"COMPLETED\",\"phase\":\"COMPLETED\",\"running\":false,\"runId\":\"" + l.getId() + "\"}");
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.AWAITING_UNLOAD);
    }

    @Test
    void aMachineLostEarlyIsInterruptedEvenAfterItsExpectedEnd() {
        OrderLeg l = running(order(Order.Service.WASH, in(-40)), -2, 15);
        link(w1, DeviceCommandService.Link.LOST);
        runs.linkLost(l.getId());
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.INTERRUPTED);
    }

    private Order linkLost(int expectedEnd) {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = running(o, expectedEnd, 15);
        link(w1, DeviceCommandService.Link.LOST);
        runs.linkLost(l.getId());
        legs.flush();
        link(w1, DeviceCommandService.Link.ONLINE);
        return o;
    }

    private OrderLeg only(Order o) {
        return legs.findByOrderIdOrderByLegNo(o.getId()).get(0);
    }

    private static final String IDLE = "{\"status\":\"AVAILABLE\",\"phase\":\"IDLE\",\"running\":false,\"runId\":\"\",\"uptimeSeconds\":%d}";

    /** HT6-02: mất điện lâu bị ghi mất kết nối; bo khởi động lại thì khách tự chạy lại trên chính máy. */
    @Test
    void aLongPowerCutBecomesARestartOnceTheBoardIsBack() {
        Order o = linkLost(-3);
        assertThat(only(o).canRerunOnSameMachine()).isFalse();
        snapshot(w1, IDLE.formatted(20));
        assertThat(only(o).getInterruptionReason()).isEqualTo(OrderLeg.RESTARTED);
        switches.change(o.getId(), 1, w1.getId(), MachineSwitch.Reason.BROKEN, false, who);
        assertThat(only(o).getMachineId()).isEqualTo(w1.getId());
        assertThat(only(o).getStatus()).isEqualTo(OrderLeg.Status.ACTIVATED);
    }

    /** HT6-02: bo chỉ rớt mạng (không khởi động lại) thì khách không tự chạy lại ở đó; nhân viên kiểm tra máy rồi mới chạy. */
    @Test
    void staffRerunOnTheSameMachineOnlyAfterCheckingIt() {
        Order o = linkLost(-3);
        snapshot(w1, IDLE.formatted(90_000));
        assertThat(only(o).getInterruptionReason()).isEqualTo(MachineRunService.LINK_LOST);
        assertThat(switches.options(o.getId(), 1, MachineSwitch.Reason.BROKEN, who))
                .noneMatch(x -> x.getMachineId().equals(w1.getId()));
        assertThat(staff.rerunOptions(o.getId(), 1)).filteredOn(x -> x.getMachineId().equals(w1.getId()))
                .singleElement().satisfies(x -> assertThat(x.isSameMachine()).isTrue());
        assertThat(staff.rerunOptions(o.getId(), 1)).filteredOn(x -> x.getMachineId().equals(w2.getId()))
                .singleElement().satisfies(x -> assertThat(x.isSameMachine()).isFalse());

        assertThatThrownBy(() -> staff.rerun(o.getId(), 1, w1.getId(), false, "Máy chạy lại được"))
                .hasMessageContaining("Xác nhận đã kiểm tra máy G1W1");
        staff.rerun(o.getId(), 1, w1.getId(), true, "Máy chạy lại được");
        assertThat(only(o).getStatus()).isEqualTo(OrderLeg.Status.ACTIVATED);
        assertThat(only(o).getMachineId()).isEqualTo(w1.getId());
        assertThat(jdbc.queryForObject("select after_data->>'machineChecked' from audit_logs where action = 'ORDER_LEG_RERUN'"
                + " and entity_id = ?", String.class, o.getId().toString())).isEqualTo("true");
    }

    @Test
    void aBrokenOrOfflineOrBlockedMachineIsRefusedWithTheReason() {
        Order o = linkLost(-3);
        link(w1, DeviceCommandService.Link.LOST);
        assertThat(blocked(o)).contains("đang mất kết nối").doesNotContain("bảo trì");
        assertThatThrownBy(() -> staff.rerun(o.getId(), 1, w1.getId(), true, "Thử lại")).hasMessageContaining("đang mất kết nối");
        link(w1, DeviceCommandService.Link.ONLINE);
        w1.setDrumItemsReportedAt(now);
        machines.saveAndFlush(w1);
        assertThatThrownBy(() -> staff.rerun(o.getId(), 1, w1.getId(), true, "Thử lại")).hasMessageContaining("còn đồ của khách trước");
        w1.setDrumItemsReportedAt(null);
        w1.setAdminStatus(Machine.AdminStatus.ERROR);
        w1.setStatusReason("Máy tự báo lỗi: mã E1");
        machines.saveAndFlush(w1);
        assertThatThrownBy(() -> staff.rerun(o.getId(), 1, w1.getId(), true, "Thử lại")).hasMessageContaining("Hoàn tất bảo trì");
        assertThat(blocked(o)).isEqualTo("Máy G1W1 đang báo lỗi. Hoàn tất bảo trì máy trước, hoặc chọn máy khác");
        w1.setAdminStatus(Machine.AdminStatus.ACTIVE);
        machines.saveAndFlush(w1);
        assertThat(blocked(o)).isNull();
        support.reserve(w1.getId(), in(40), in(90));
        assertThat(blocked(o)).contains("có khách khác giữ giờ");
        assertThatThrownBy(() -> staff.rerun(o.getId(), 1, w1.getId(), true, "Thử lại"))
                .isInstanceOf(com.laundry.common.error.BusinessException.class);
        assertThat(only(o).getStatus()).isEqualTo(OrderLeg.Status.INTERRUPTED);
    }

    /** HT6-02: chính máy cũ luôn có trong danh sách, kèm đúng một lý do khi chưa chạy lại được. */
    private String blocked(Order o) {
        List<StaffOrderService.SwitchOption> same = staff.rerunOptions(o.getId(), 1).stream()
                .filter(StaffOrderService.SwitchOption::isSameMachine).toList();
        assertThat(same).hasSize(1);
        return same.get(0).getBlockedReason();
    }

    private long eventCount(Order o, String type) {
        return jdbc.queryForObject("select count(*) from order_events where order_id = ? and event_type = ?", Long.class, o.getId(), type);
    }

    /** L4-11: nhân viên dừng máy từ đơn thì lịch sử chỉ có dòng nhân viên dừng, không có "máy chạy xong". */
    @Test
    void aStaffStopFromTheOrderIsOneLineInTheHistory() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = running(o, 1, 0);
        when(devices.machineTarget(w1.getId())).thenReturn(new DeviceCommandService.Target("ESP-TEST", "G1W1"));
        staff.stop(o.getId(), 1, false, "Khách nhờ dừng");
        legs.flush();
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.AWAITING_UNLOAD);
        assertThat(eventCount(o, "LEG_FINISHED")).isZero();
        assertThat(eventCount(o, "LEG_STOPPED_BY_STAFF")).isEqualTo(1);
        assertThat(jdbc.queryForObject("select (data->>'remainingSeconds')::int from order_events where order_id = ?"
                + " and event_type = 'LEG_STOPPED_BY_STAFF'", Integer.class, o.getId())).isBetween(1, 60);
        assertThat(notices(o, "Cửa hàng đã dừng máy")).isEqualTo(1);
        assertThat(notices(o, "Máy đã xong")).isZero();
    }

    /** L4-04: chu trình dài, bo khởi động lại khi còn nhiều phút thì là gián đoạn, không phải "chạy xong". */
    @Test
    void aRestartInTheMiddleOfALongCycleIsAnInterruption() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = running(o, 10, 1);
        snapshot(w1, IDLE.formatted(20));
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.INTERRUPTED);
        assertThat(l.getInterruptionReason()).isEqualTo(OrderLeg.RESTARTED);
        assertThat(eventCount(o, "LEG_FINISHED")).isZero();
    }

    // ---------------------------------------------------------------- HT1-14: dừng máy từ trang Máy khi gần xong

    private void staffStop(com.laundry.device.DeviceCommand.Status status) {
        com.laundry.device.DeviceCommand c = new com.laundry.device.DeviceCommand();
        c.setCommandType("STOP");
        c.setReason("Máy kêu to");
        c.setStatus(status);
        // Như DeviceCommandService: chỉ staffStopAskedSince tính cả lệnh bo từ chối.
        if (status != com.laundry.device.DeviceCommand.Status.FAILED) when(devices.staffStopSince(w1.getId(), in(-20))).thenReturn(c);
        when(devices.staffStopAskedSince(w1.getId(), in(-20))).thenReturn(c);
    }

    private long stops(Order o) {
        return jdbc.queryForObject("select count(*) from order_events where order_id = ? and event_type = 'LEG_STOPPED_BY_STAFF'"
                + " and data->>'reason' = 'Máy kêu to' and data->>'legNo' = '1'", Long.class, o.getId());
    }

    @Autowired
    OrderEventLog log;

    @Test
    void aStaffStopInTheLastMinuteIsAnEarlyStopNotAFinishedCycle() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = running(o, 0, 0);
        staffStop(com.laundry.device.DeviceCommand.Status.SENT);
        snapshot(w1, IDLE.formatted(90_000));
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.AWAITING_UNLOAD);
        assertThat(stops(o)).isEqualTo(1);
        assertThat(eventCount(o, "LEG_FINISHED")).isZero();
        assertThat(log.stoppedByStaff(l)).isTrue();
    }

    @Test
    void aCycleTheBoardReportsCompleteIsOnlyAStopWhenTheBoardTookTheCommand() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = running(o, 0, 0);
        staffStop(com.laundry.device.DeviceCommand.Status.TIMEOUT);
        snapshot(w1, "{\"status\":\"COMPLETED\",\"phase\":\"COMPLETED\",\"running\":false,\"runId\":\"" + l.getId() + "\"}");
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.AWAITING_UNLOAD);
        assertThat(stops(o)).isZero();
        assertThat(log.stoppedByStaff(l)).isFalse();
    }

    private long stopsAtMachine(Order o) {
        return jdbc.queryForObject("select count(*) from order_events where order_id = ? and event_type = 'LEG_STOPPED_BY_STAFF'"
                + " and data->>'atMachine' = 'true'", Long.class, o.getId());
    }

    /** VN-08: bo từ chối lệnh dừng, nhân viên ra dừng tại máy khi còn nhiều phút: nhân viên dừng, khách không được chạy lại. */
    @Test
    void aStopAtTheMachineAfterTheBoardRefusedIsNotAStoreFault() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = running(o, 10, 1);
        staffStop(com.laundry.device.DeviceCommand.Status.FAILED);
        snapshot(w1, IDLE.formatted(90_000));
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.AWAITING_UNLOAD);
        assertThat(l.getInterruptionReason()).isEqualTo("Máy kêu to");
        assertThat(stops(o)).isEqualTo(1);
        assertThat(stopsAtMachine(o)).isEqualTo(1);
        assertThat(eventCount(o, "LEG_INTERRUPTED")).isZero();
        assertThat(eventCount(o, "LEG_FINISHED")).isZero();
    }

    /** VN-08: rút điện để dừng thì bo khởi động lại, vẫn là nhân viên dừng. */
    @Test
    void aStopByCuttingThePowerAfterTheBoardRefusedIsAlsoAStaffStop() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = running(o, 10, 1);
        staffStop(com.laundry.device.DeviceCommand.Status.FAILED);
        snapshot(w1, IDLE.formatted(20));
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.AWAITING_UNLOAD);
        assertThat(stopsAtMachine(o)).isEqualTo(1);
    }

    @Test
    void aRemoteStopTheBoardTookIsNotMarkedAsAtTheMachine() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = running(o, 10, 1);
        staffStop(com.laundry.device.DeviceCommand.Status.ACKED);
        snapshot(w1, IDLE.formatted(90_000));
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.AWAITING_UNLOAD);
        assertThat(stops(o)).isEqualTo(1);
        assertThat(stopsAtMachine(o)).isZero();
    }

    /** VN-08: bo từ chối rồi máy vẫn chạy hết chu trình thì là máy chạy xong. */
    @Test
    void aFullCycleAfterARefusedStopIsFinished() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = running(o, 0, 0);
        staffStop(com.laundry.device.DeviceCommand.Status.FAILED);
        snapshot(w1, "{\"status\":\"COMPLETED\",\"phase\":\"COMPLETED\",\"running\":false,\"runId\":\"" + l.getId() + "\"}");
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.AWAITING_UNLOAD);
        assertThat(stops(o)).isZero();
        assertThat(eventCount(o, "LEG_FINISHED")).isEqualTo(1);
    }

    private void completedSnapshot(OrderLeg l) {
        snapshot(w1, "{\"status\":\"COMPLETED\",\"phase\":\"COMPLETED\",\"running\":false,\"runId\":\"" + l.getId() + "\"}");
    }

    private void completedEvent(OrderLeg l) {
        runs.onEvent(new DeviceEvents.Event("ESP-TEST", w1.getId(), null, "STATE_CHANGED", JsonMapper.builder().build()
                .readTree("{\"phase\":\"COMPLETED\",\"runId\":\"" + l.getId() + "\"}")));
        legs.flush();
    }

    /** VN-08: bo lắp thêm báo COMPLETED ngay khi nhân viên dừng tại máy (firmware RETROFIT, RUN_SIGNAL_OFF). */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anEarlyCompletionAfterARefusedStopIsAStopAtTheMachine(boolean byEvent) {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = running(o, 10, 1);
        staffStop(com.laundry.device.DeviceCommand.Status.FAILED);
        if (byEvent) completedEvent(l);
        else completedSnapshot(l);
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.AWAITING_UNLOAD);
        assertThat(stops(o)).isEqualTo(1);
        assertThat(stopsAtMachine(o)).isEqualTo(1);
        assertThat(eventCount(o, "LEG_FINISHED")).isZero();
    }

    /** Quanh giờ dự kiến xong (trong một phút) hoặc không rõ giờ xong thì vẫn là máy chạy xong. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aCompletionOnTimeOrWithoutAnExpectedEndAfterARefusedStopIsFinished(boolean unknownEnd) {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = running(o, 1, 0);
        if (unknownEnd) l.setExpectedEndAt(null);
        staffStop(com.laundry.device.DeviceCommand.Status.FAILED);
        completedEvent(l);
        assertThat(stops(o)).isZero();
        assertThat(eventCount(o, "LEG_FINISHED")).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anEarlyCompletionWithoutAStopCommandIsFinished(boolean byEvent) {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = running(o, 10, 1);
        if (byEvent) completedEvent(l);
        else completedSnapshot(l);
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.AWAITING_UNLOAD);
        assertThat(eventCount(o, "LEG_STOPPED_BY_STAFF")).isZero();
        assertThat(eventCount(o, "LEG_FINISHED")).isEqualTo(1);
    }

    /** VN-01: tin máy quá giờ lấy đồ mở đúng đơn. */
    @Test
    void theOverdueMachineNoticeOpensItsOrder() {
        jdbc.update("insert into user_roles (user_id, role) values (?, 'STAFF') on conflict do nothing", anotherCustomer());
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = running(o, 0, 0);
        runs.finish(l);
        runs.unloadTimedOut(l.getId());
        em.flush();
        assertThat(jdbc.queryForList("select distinct payload->>'link' from notifications where type = 'LOCKER_OVERDUE_STORE'"
                + " and dedupe_key like ?", String.class, "%" + o.getId() + "%")).containsExactly("/orders?order=" + o.getId());
    }

    @Test
    void theDryerStaysClosedWhenTheWasherIsLost() {
        Order o = order(Order.Service.WASH_DRY, in(-40));
        OrderLeg l = running(o, -3, 3);
        OrderLeg dry = leg(o, 2, d1, OrderLeg.Status.SCHEDULED, 10, 80);
        link(w1, DeviceCommandService.Link.LOST);
        runs.linkLost(l.getId());
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.INTERRUPTED);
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
        OrderLeg l = running(o, -3, 3);
        link(w1, DeviceCommandService.Link.LOST);
        runs.linkLost(l.getId());
        legs.flush();
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.INTERRUPTED);
        link(w1, DeviceCommandService.Link.ONLINE);
        snapshot(w1, "{\"status\":\"ERROR\",\"phase\":\"ERROR\",\"running\":false,\"error\":\"LINK_LOST\",\"runId\":\""
                + l.getId() + "\"}");
        assertThat(w1.getAdminStatus()).isEqualTo(Machine.AdminStatus.ERROR);
        assertThat(l.getInterruptionReason()).isEqualTo(MachineRunService.LINK_LOST);
        assertThat(notices(o, "Máy G1W1 dừng giữa chừng")).isEqualTo(1);
    }
}
