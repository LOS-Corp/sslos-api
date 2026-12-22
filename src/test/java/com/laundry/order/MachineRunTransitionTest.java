package com.laundry.order;

import com.laundry.audit.AuditService;
import com.laundry.device.DeviceCommand;
import com.laundry.device.DeviceCommandService;
import com.laundry.device.DeviceEvents;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.machine.MachineReservation;
import com.laundry.notification.NotificationService;
import com.laundry.realtime.RealtimePublisher;
import com.laundry.store.StoreService;
import com.laundry.store.StoreSettings;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Chặng máy theo tín hiệu của máy (SM-02): máy báo đã START thì RUNNING, báo xong chu trình thì chờ lấy đồ, báo lỗi
 * thì INTERRUPTED và máy bị đưa ra khỏi hoạt động; tín hiệu từ bo mạch khác bị bỏ qua.
 */
class MachineRunTransitionTest {

    static final Instant NOW = Instant.parse("2026-12-05T03:00:00Z");
    static final JsonMapper JSON = JsonMapper.builder().build();

    final OrderRepository orders = mock(OrderRepository.class);
    final OrderLegRepository legs = mock(OrderLegRepository.class);
    final MachineRepository machines = mock(MachineRepository.class);
    final BookingSupport support = mock(BookingSupport.class);
    final DeviceCommandService commands = mock(DeviceCommandService.class);
    final StoreService store = mock(StoreService.class);
    final ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
    final ReassignmentService reassignment = mock(ReassignmentService.class);
    final NotificationService notifications = mock(NotificationService.class);
    final OrderEventLog events = mock(OrderEventLog.class);
    final MachineRunService runs = new MachineRunService(orders, legs, machines, support, mock(BookingService.class),
            mock(ActivationService.class), reassignment, commands, notifications,
            events, mock(AuditService.class), store, publisher,
            mock(RealtimePublisher.class), Clock.fixed(NOW, ZoneOffset.UTC));

    final Machine washer = new Machine();
    final Order o = new Order();
    final OrderLeg leg = new OrderLeg();
    final UUID authorizationId = UUID.randomUUID();

    MachineRunTransitionTest() {
        washer.setCode("W01");
        washer.setMachineType(Machine.Type.WASHER);
        washer.setDeploymentStatus(Machine.DeploymentStatus.ACTIVE);
        o.setCode("FFFFFF");
        o.setService(Order.Service.WASH);
        o.setStatus(Order.Status.IN_PROGRESS);
        leg.setOrderId(o.getId());
        leg.setLegNo(1);
        leg.setMachineId(washer.getId());
        leg.setMachineType(Machine.Type.WASHER);
        leg.setCycleMinutes(30);
        MachineReservation r = new MachineReservation();
        r.setStartsAt(NOW.minusSeconds(120));
        r.setEndsAt(NOW.plusSeconds(3600));
        DeviceCommand auth = new DeviceCommand();
        auth.setDeviceId("board-w01");
        auth.setCommandType("AUTHORIZE_START");
        auth.setOrderLegId(leg.getId());
        when(commands.find(authorizationId)).thenReturn(auth);
        when(orders.lock(o.getId())).thenReturn(Optional.of(o));
        when(legs.findById(leg.getId())).thenReturn(Optional.of(leg));
        when(legs.lock(leg.getId())).thenReturn(Optional.of(leg));
        when(legs.onMachine(any(), any())).thenReturn(List.of(leg));
        when(legs.lockOnMachine(any(), any())).thenReturn(List.of(leg));
        when(legs.findByOrderIdOrderByLegNo(o.getId())).thenReturn(List.of(leg));
        when(machines.findById(washer.getId())).thenReturn(Optional.of(washer));
        when(machines.lock(washer.getId())).thenReturn(Optional.of(washer));
        when(support.policy(o)).thenReturn(new OrderPolicy(10, 3, 15, 5, 5, 10, 20, 1000, 60, 30));
        when(support.reservation(leg)).thenReturn(r);
        when(store.settings()).thenReturn(new StoreSettings());
    }

    private static JsonNode json(String s) {
        return JSON.readTree(s);
    }

    /** TR-14: máy báo đã bấm START cho đúng lệnh cho phép thì chặng ACTIVATED sang RUNNING, có giờ xong dự kiến. */
    @Test
    void startReportedByTheMachineRunsTheLeg() {
        leg.setStatus(OrderLeg.Status.ACTIVATED);
        runs.started(new DeviceEvents.Auth("board-w01", washer.getId(), null, "STARTED", json("{}")), authorizationId);
        assertThat(leg.getStatus()).isEqualTo(OrderLeg.Status.RUNNING);
        assertThat(leg.getStartedAt()).isEqualTo(NOW);
        assertThat(leg.getExpectedEndAt()).isEqualTo(NOW.plusSeconds(30 * 60));
    }

    /** Tín hiệu START từ một bo mạch khác với bo đã nhận lệnh bị bỏ qua. */
    @Test
    void startFromAnotherBoardIsIgnored() {
        leg.setStatus(OrderLeg.Status.ACTIVATED);
        runs.started(new DeviceEvents.Auth("board-other", washer.getId(), null, "STARTED", json("{}")), authorizationId);
        assertThat(leg.getStatus()).isEqualTo(OrderLeg.Status.ACTIVATED);
    }

    /** TR-15: máy báo xong chu trình thì chặng RUNNING sang AWAITING_UNLOAD. */
    @Test
    void completedCycleWaitsForTheCustomerToUnload() {
        leg.setStatus(OrderLeg.Status.RUNNING);
        leg.setStartedAt(NOW.minusSeconds(1800));
        runs.onEvent(new DeviceEvents.Event("board-w01", washer.getId(), null, "STATE_CHANGED",
                json("{\"phase\":\"COMPLETED\",\"runId\":\"" + leg.getId() + "\"}")));
        assertThat(leg.getStatus()).isEqualTo(OrderLeg.Status.AWAITING_UNLOAD);
        assertThat(leg.getFinishedAt()).isEqualTo(NOW);
        assertThat(leg.isStoppedByCustomer()).isFalse();
    }

    /** TR-17: máy báo lỗi khi đang chạy thì chặng INTERRUPTED kèm lý do, máy chuyển ERROR và phải tự kiểm tra lại. */
    @Test
    void machineErrorInterruptsTheLegAndTakesTheMachineOutOfService() {
        leg.setStatus(OrderLeg.Status.RUNNING);
        leg.setStartedAt(NOW.minusSeconds(600));
        runs.onSnapshot(new DeviceEvents.Snapshot("board-w01", washer.getId(), null, "status",
                json("{\"status\":\"ERROR\",\"error\":\"Cửa mở khi đang quay\"}")));
        assertThat(leg.getStatus()).isEqualTo(OrderLeg.Status.INTERRUPTED);
        assertThat(leg.getInterruptionReason()).contains("Cửa mở khi đang quay");
        assertThat(washer.getAdminStatus()).isEqualTo(Machine.AdminStatus.ERROR);
    }

    private void stillRunning(boolean running, String status) {
        when(legs.lockOnMachine(any(), any())).thenReturn(leg.getStatus() == OrderLeg.Status.RUNNING ? List.of(leg) : List.of());
        runs.onSnapshot(new DeviceEvents.Snapshot("board-w01", washer.getId(), null, "status",
                json("{\"status\":\"" + status + "\",\"running\":" + running + ",\"runId\":\"" + leg.getId() + "\",\"machineId\":\"W01\"}")));
    }

    /** SC-26: lượt đã dừng / đã xong mà máy vẫn chạy đúng lượt đó (lệnh STOP thất lạc) thì gửi STOP lại. */
    @Test
    void machineStillRunningAnEndedLegIsStoppedAgain() {
        for (OrderLeg.Status s : List.of(OrderLeg.Status.AWAITING_UNLOAD, OrderLeg.Status.DONE,
                OrderLeg.Status.INTERRUPTED, OrderLeg.Status.CANCELLED)) {
            clearInvocations(commands);
            leg.setStatus(s);
            stillRunning(true, "RUNNING");
            verify(commands).trySend(any(), argThat(x -> "STOP".equals(x.getType()) && leg.getId().equals(x.getOrderLegId())));
            assertThat(leg.getStatus()).isEqualTo(s);
        }
    }

    /** SC-26: lượt đang chạy, hoặc vừa có STOP trong 30 giây, thì không gửi; máy đã đứng sau khi xong cũng không. */
    @Test
    void runningLegsAndFreshStopsAreLeftAlone() {
        leg.setStatus(OrderLeg.Status.RUNNING);
        leg.setStartedAt(NOW.minusSeconds(600));
        stillRunning(true, "RUNNING");
        leg.setStatus(OrderLeg.Status.AWAITING_UNLOAD);
        stillRunning(false, "COMPLETED");
        stillRunning(false, "ERROR");
        assertThat(washer.getAdminStatus()).isEqualTo(Machine.AdminStatus.ACTIVE);
        when(commands.stopSentSince(any(), any())).thenReturn(true);
        stillRunning(true, "RUNNING");
        verify(commands, never()).trySend(any(), any());
    }

    /** SC-26: máy đang khởi động (tin STARTED chưa tới) không bị STOP nhầm; lượt chuyển sang đang chạy như trước. */
    @Test
    void aStartingMachineIsNotStopped() {
        leg.setStatus(OrderLeg.Status.ACTIVATED);
        stillRunning(true, "RUNNING");
        verify(commands, never()).trySend(any(), any());
        assertThat(leg.getStatus()).isEqualTo(OrderLeg.Status.RUNNING);
    }

    /** KIO-16: máy sấy xong thì báo "lượt kết thúc" để đóng phiếu mua thêm phút đang chờ trả. */
    @Test
    void finishedDryerClosesPendingExtensions() {
        leg.setMachineType(Machine.Type.DRYER);
        leg.setStatus(OrderLeg.Status.RUNNING);
        leg.setStartedAt(NOW.minusSeconds(1800));
        runs.onEvent(new DeviceEvents.Event("board-w01", washer.getId(), null, "STATE_CHANGED",
                json("{\"phase\":\"COMPLETED\",\"runId\":\"" + leg.getId() + "\"}")));
        assertThat(leg.getStatus()).isEqualTo(OrderLeg.Status.AWAITING_UNLOAD);
        verify(publisher).publishEvent(isA(MachineRunService.RunEnded.class));
    }

    /** KIO-16: máy sấy lỗi giữa chừng cũng đóng phiếu mua thêm phút. */
    @Test
    void interruptedDryerClosesPendingExtensions() {
        leg.setMachineType(Machine.Type.DRYER);
        leg.setStatus(OrderLeg.Status.RUNNING);
        leg.setStartedAt(NOW.minusSeconds(600));
        runs.onSnapshot(new DeviceEvents.Snapshot("board-w01", washer.getId(), null, "status",
                json("{\"status\":\"ERROR\",\"error\":\"Quá nhiệt\"}")));
        assertThat(leg.getStatus()).isEqualTo(OrderLeg.Status.INTERRUPTED);
        verify(publisher).publishEvent(isA(MachineRunService.RunEnded.class));
    }

    /** Máy giặt xong: không có phiếu mua thêm phút, không phát sự kiện. */
    @Test
    void finishedWasherPublishesNoRunEnded() {
        leg.setStatus(OrderLeg.Status.RUNNING);
        leg.setStartedAt(NOW.minusSeconds(1800));
        runs.onEvent(new DeviceEvents.Event("board-w01", washer.getId(), null, "STATE_CHANGED",
                json("{\"phase\":\"COMPLETED\",\"runId\":\"" + leg.getId() + "\"}")));
        verify(publisher, never()).publishEvent(isA(MachineRunService.RunEnded.class));
    }

    /**
     * KIO-18: bản trạng thái của bo khóa thẳng các lượt đang chạy (không đọc thường rồi mới khóa), vẫn cập nhật giờ xong
     * theo số giây còn lại.
     */
    @Test
    void snapshotLocksRunningLegsDirectly() {
        leg.setStatus(OrderLeg.Status.RUNNING);
        leg.setStartedAt(NOW.minusSeconds(600));
        runs.onSnapshot(new DeviceEvents.Snapshot("board-w01", washer.getId(), null, "status",
                json("{\"status\":\"RUNNING\",\"running\":true,\"remainingSeconds\":900}")));
        assertThat(leg.getExpectedEndAt()).isEqualTo(NOW.plusSeconds(900));
        verify(legs).lockOnMachine(eq(washer.getId()), eq(List.of(OrderLeg.Status.RUNNING)));
        verify(legs, never()).onMachine(any(), any());
        verify(legs, never()).lock(any());
    }

    /** Hạ-3 H2: bo mất kết nối nhưng máy vẫn chạy (firmware không dừng máy khi mất mạng): lượt chờ tới giờ dự kiến xong. */
    @Test
    void lostLinkKeepsTheLegRunningUntilTheExpectedEnd() {
        leg.setStatus(OrderLeg.Status.RUNNING);
        leg.setStartedAt(NOW.minusSeconds(600));
        leg.setExpectedEndAt(NOW.plusSeconds(300));
        when(commands.link(washer.getId())).thenReturn(DeviceCommandService.Link.LOST);
        runs.linkLost(leg.getId());
        assertThat(leg.getStatus()).isEqualTo(OrderLeg.Status.RUNNING);
        assertThat(leg.getInterruptionReason()).isNull();
    }

    /** Vừa quá giờ dự kiến xong: còn trong ân hạn gửi lại tin xong, vẫn chờ. */
    @Test
    void lostLinkJustPastTheExpectedEndStillWaits() {
        leg.setStatus(OrderLeg.Status.RUNNING);
        leg.setStartedAt(NOW.minusSeconds(1860));
        leg.setExpectedEndAt(NOW.minusSeconds(MachineRunService.LINK_LOST_END_GRACE.getSeconds() - 1));
        when(commands.link(washer.getId())).thenReturn(DeviceCommandService.Link.LOST);
        runs.linkLost(leg.getId());
        assertThat(leg.getStatus()).isEqualTo(OrderLeg.Status.RUNNING);
    }

    /** Quá giờ dự kiến xong hết ân hạn mà bo vẫn im lặng: gián đoạn với lý do chưa xác nhận được máy đã xong. */
    @Test
    void lostLinkPastTheExpectedEndAndTheGraceInterruptsTheLeg() {
        leg.setStatus(OrderLeg.Status.RUNNING);
        leg.setStartedAt(NOW.minusSeconds(1920));
        leg.setExpectedEndAt(NOW.minusSeconds(MachineRunService.LINK_LOST_END_GRACE.getSeconds()));
        when(commands.link(washer.getId())).thenReturn(DeviceCommandService.Link.LOST);
        runs.linkLost(leg.getId());
        assertThat(leg.getStatus()).isEqualTo(OrderLeg.Status.INTERRUPTED);
        assertThat(leg.getInterruptionReason()).isEqualTo(MachineRunService.LINK_LOST);
        assertThat(leg.getFinishedAt()).isEqualTo(NOW);
    }

    /** Mới rớt mạng (đang nối lại) thì không đụng tới lượt, kể cả đã quá giờ dự kiến xong. */
    @Test
    void reconnectingLinkIsNotLost() {
        leg.setStatus(OrderLeg.Status.RUNNING);
        leg.setStartedAt(NOW.minusSeconds(3600));
        leg.setExpectedEndAt(NOW.minusSeconds(1800));
        when(commands.link(washer.getId())).thenReturn(DeviceCommandService.Link.RECONNECTING);
        runs.linkLost(leg.getId());
        assertThat(leg.getStatus()).isEqualTo(OrderLeg.Status.RUNNING);
    }

    /** Bo nối lại và gửi lại tin xong của lượt vẫn đang chờ: chặng xong bình thường, không gián đoạn. */
    @Test
    void completedResentAfterTheLinkReturnsFinishesTheWaitingLeg() {
        leg.setStatus(OrderLeg.Status.RUNNING);
        leg.setStartedAt(NOW.minusSeconds(1900));
        leg.setExpectedEndAt(NOW.minusSeconds(100));
        runs.onEvent(new DeviceEvents.Event("board-w01", washer.getId(), null, "STATE_CHANGED",
                json("{\"phase\":\"COMPLETED\",\"runId\":\"" + leg.getId() + "\"}")));
        assertThat(leg.getStatus()).isEqualTo(OrderLeg.Status.AWAITING_UNLOAD);
    }

    // ---------------------------------------------------------------------------------- Giặt + sấy (Hạ-4)

    final Machine dryerMachine = new Machine();

    /** Chặng sấy (chặng 2) của đơn giặt + sấy, máy D01 gắn bo board-d01. */
    private OrderLeg comboDryer(OrderLeg.Status status) {
        o.setService(Order.Service.WASH_DRY);
        dryerMachine.setCode("D01");
        dryerMachine.setMachineType(Machine.Type.DRYER);
        dryerMachine.setAdminStatus(Machine.AdminStatus.ACTIVE);
        dryerMachine.setDeploymentStatus(Machine.DeploymentStatus.ACTIVE);
        OrderLeg dryer = new OrderLeg();
        dryer.setOrderId(o.getId());
        dryer.setLegNo(2);
        dryer.setMachineId(dryerMachine.getId());
        dryer.setMachineType(Machine.Type.DRYER);
        dryer.setCycleMinutes(40);
        dryer.setStatus(status);
        MachineReservation r = new MachineReservation();
        r.setStartsAt(NOW.minusSeconds(60));
        r.setEndsAt(NOW.plusSeconds(7200));
        when(machines.findById(dryerMachine.getId())).thenReturn(Optional.of(dryerMachine));
        when(legs.findById(dryer.getId())).thenReturn(Optional.of(dryer));
        when(legs.lock(dryer.getId())).thenReturn(Optional.of(dryer));
        when(legs.findByOrderIdOrderByLegNo(o.getId())).thenReturn(List.of(leg, dryer));
        when(support.reservation(dryer)).thenReturn(r);
        return dryer;
    }

    private UUID authorize(OrderLeg l, String board) {
        UUID id = UUID.randomUUID();
        DeviceCommand c = new DeviceCommand();
        c.setDeviceId(board);
        c.setCommandType("AUTHORIZE_START");
        c.setOrderLegId(l.getId());
        when(commands.find(id)).thenReturn(c);
        return id;
    }

    private void assertWasherEmptied() {
        assertThat(leg.getStatus()).isEqualTo(OrderLeg.Status.DONE);
        assertThat(leg.getDoneAt()).isEqualTo(NOW);
        assertThat(leg.getDrumCheckDueAt()).isNull();
        verify(support).release(leg);
        verify(notifications).cancelUnloadReminders(o.getId());
        verify(events, never()).record(any(), eq("DRUM_CHECK_NEEDED"), any(), any(), any());
    }

    /** H2 combo ca 3-4: khách START máy sấy thì đồ đã rời máy giặt: chặng giặt xong, nhả máy, không việc kiểm lồng. */
    @Test
    void startingTheComboDryerEmptiesTheWasher() {
        leg.setStatus(OrderLeg.Status.AWAITING_UNLOAD);
        OrderLeg dryer = comboDryer(OrderLeg.Status.ACTIVATED);
        runs.started(new DeviceEvents.Auth("board-d01", dryerMachine.getId(), null, "STARTED", json("{}")),
                authorize(dryer, "board-d01"));
        assertThat(dryer.getStatus()).isEqualTo(OrderLeg.Status.RUNNING);
        assertWasherEmptied();
    }

    /** Tin STARTED của máy sấy bị mất, gói trạng thái cho thấy máy đang chạy đúng lượt: chặng giặt cũng được đóng. */
    @Test
    void aLostDryerStartStillEmptiesTheWasher() {
        leg.setStatus(OrderLeg.Status.AWAITING_UNLOAD);
        OrderLeg dryer = comboDryer(OrderLeg.Status.ACTIVATED);
        runs.onSnapshot(new DeviceEvents.Snapshot("board-d01", dryerMachine.getId(), null, "status",
                json("{\"status\":\"RUNNING\",\"running\":true,\"runId\":\"" + dryer.getId() + "\"}")));
        assertThat(dryer.getStatus()).isEqualTo(OrderLeg.Status.RUNNING);
        assertWasherEmptied();
    }

    /** START máy giặt (chặng 1) của đơn giặt + sấy không đụng chặng nào khác. */
    @Test
    void startingTheComboWasherLeavesTheDryerAlone() {
        OrderLeg dryer = comboDryer(OrderLeg.Status.SCHEDULED);
        leg.setStatus(OrderLeg.Status.ACTIVATED);
        runs.started(new DeviceEvents.Auth("board-w01", washer.getId(), null, "STARTED", json("{}")), authorizationId);
        assertThat(leg.getStatus()).isEqualTo(OrderLeg.Status.RUNNING);
        assertThat(dryer.getStatus()).isEqualTo(OrderLeg.Status.SCHEDULED);
        verify(notifications, never()).cancelUnloadReminders(any());
        verify(support, never()).release(any());
    }

    /** Đơn không phải combo: lượt bắt đầu không đóng chặng nào. */
    @Test
    void startingANonComboLegClosesNothing() {
        leg.setStatus(OrderLeg.Status.ACTIVATED);
        runs.started(new DeviceEvents.Auth("board-w01", washer.getId(), null, "STARTED", json("{}")), authorizationId);
        verify(notifications, never()).cancelUnloadReminders(any());
        verify(events, never()).record(any(), eq("UNLOADED_BY_CUSTOMER"), any(), any(), any());
    }

    /** Khách không START máy sấy: hết giờ lấy đồ ở máy giặt combo vẫn để việc kiểm lồng như cũ. */
    @Test
    void comboWasherTimingOutWithoutADryerStartStillNeedsADrumCheck() {
        comboDryer(OrderLeg.Status.ACTIVATED);
        leg.setStatus(OrderLeg.Status.AWAITING_UNLOAD);
        runs.unloadTimedOut(leg.getId());
        assertThat(leg.getStatus()).isEqualTo(OrderLeg.Status.DONE);
        assertThat(leg.getDrumCheckDueAt()).isNotNull();
        verify(support, never()).release(any());
        verify(events).record(eq(o.getId()), eq("DRUM_CHECK_NEEDED"), any(), any(), any());
    }

    /** H2 combo ca 4: máy sấy vừa mất kết nối lúc giặt xong, lượt còn giữ được: báo khách (một lần, xem ReassignmentService). */
    @Test
    void anOfflineComboDryerHeldForTheCustomerIsAnnounced() {
        leg.setStatus(OrderLeg.Status.AWAITING_UNLOAD);
        OrderLeg dryer = comboDryer(OrderLeg.Status.SCHEDULED);
        dryer.setStartDeadlineAt(NOW.plusSeconds(120));
        when(commands.link(dryerMachine.getId())).thenReturn(DeviceCommandService.Link.RECONNECTING);
        runs.activateDryerIfDue(dryer.getId());
        runs.activateDryerIfDue(dryer.getId());
        assertThat(dryer.getStatus()).isEqualTo(OrderLeg.Status.SCHEDULED);
        verify(reassignment, org.mockito.Mockito.times(2)).announceOfflineHold(o, dryer);
        verify(reassignment, never()).reassign(any(), any(), anyString());
    }
}
