package com.laundry.order;

import com.laundry.assisted.LaundryJob;
import com.laundry.assisted.LaundryMachineRun;
import com.laundry.assisted.LaundryMachineRunRepository;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceAdminService;
import com.laundry.device.DeviceCommand;
import com.laundry.device.DeviceCommandRepository;
import com.laundry.device.DeviceCommandService;
import com.laundry.device.DeviceInbound;
import com.laundry.device.MachineDeploymentService;
import com.laundry.device.link.DeviceLinkHub;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineDtos;
import com.laundry.machine.MachineReservation;
import com.laundry.machine.MachineService;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import jakarta.persistence.EntityManager;
import org.assertj.core.api.ThrowableAssert;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Limit;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** G27, G43, G44, G47, G48, G75: thiết bị, trạng thái máy và lệnh dừng trên PostgreSQL thật (chỉ giả lập đường tới bo). */
class DeviceSafetyFlowTest extends OrderFlowTestBase {

    private static final String BOARD = "ESP-AAAAAAAAAA01";
    private static final String LOCKER_BOARD = "ESP-AAAAAAAAAA02";

    @MockitoBean
    DeviceLinkHub hub;
    @Autowired
    DeviceAdminService admin;
    @Autowired
    MachineDeploymentService deployment;
    @Autowired
    MachineService machineService;
    @Autowired
    DeviceInbound inbound;
    @Autowired
    DeviceCommandRepository commandRepository;
    @Autowired
    LaundryMachineRunRepository laundryRuns;
    @Autowired
    EntityManager em;

    @BeforeEach
    void boards() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new Actor.User(customer, "owner@t.local", Set.of(Role.OWNER)), null, List.of()));
        when(hub.isConnected(any())).thenReturn(true);
        jdbc.update("insert into devices (id, device_type, public_key, key_fingerprint, link_state, machine_id)"
                + " values (?, 'WASHER', 'x', 'A1B2-C3D4', 'BOUND', ?)", BOARD, w1.getId());
    }

    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }

    private BusinessException refused(ThrowableAssert.ThrowingCallable call) {
        em.flush();
        BusinessException e = catchThrowableOfType(BusinessException.class, call);
        assertThat(e).isNotNull();
        return e;
    }

    private Order laundryOrder() {
        Order o = order(Order.Service.LAUNDRY, null);
        jdbc.update("insert into laundry_jobs (order_id, stage, drop_off_deadline_at, price_per_kg, minimum_amount)"
                + " values (?, 'PROCESSING', now() + interval '1 hour', 20000, 60000)", o.getId());
        return o;
    }

    private LaundryMachineRun laundryRun(Order o, Machine m, LaundryMachineRun.Status status) {
        MachineReservation r = new MachineReservation();
        r.setMachineId(m.getId());
        r.setKind(MachineReservation.Kind.LAUNDRY_JOB);
        r.setStartsAt(in(-10));
        r.setEndsAt(in(30));
        reservations.saveAndFlush(r);
        LaundryMachineRun run = new LaundryMachineRun();
        run.setOrderId(o.getId());
        run.setStep(LaundryJob.Step.WASHING);
        run.setMachineId(m.getId());
        run.setReservationId(r.getId());
        run.setAuthorizationId(UUID.randomUUID());
        run.setCycleMinutes(30);
        run.setAuthorizedUntil(in(0));
        run.setStartedAt(in(-10));
        run.setExpectedEndAt(in(20));
        run.setStatus(status);
        return laundryRuns.saveAndFlush(run);
    }

    // ---- G43, G75 ----

    @Test
    void aLaundryRunBlocksUnbindUnpairMaintenanceStatusAndWifiReset() {
        Order o = laundryOrder();
        laundryRun(o, w1, LaundryMachineRun.Status.RUNNING);
        for (ThrowableAssert.ThrowingCallable call : List.<ThrowableAssert.ThrowingCallable>of(
                () -> admin.unbind(BOARD, "Gỡ bo"),
                () -> deployment.unpair("G1W1"),
                () -> deployment.startMaintenance("G1W1", "Sửa máy"),
                () -> admin.networkReset(BOARD, "Đổi Wi-Fi"),
                () -> machineService.setStatus(w1.getId(), Machine.AdminStatus.ERROR, "Máy kêu"))) {
            BusinessException e = refused(call);
            assertThat(e.code()).isEqualTo(ErrorCode.DEVICE_STATE);
            assertThat(e.getMessage()).contains("G1W1").contains("giặt hộ").contains(o.getCode());
        }
    }

    @Test
    void bookedOrdersBlockUnbindButNotReportingTheMachineBroken() {
        Order o = order(Order.Service.WASH, in(70));
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 60, 120);
        assertThat(refused(() -> admin.unbind(BOARD, "Gỡ bo")).getMessage()).contains("đơn đã đặt").contains(o.getCode());
        assertThat(refused(() -> admin.bind(BOARD, w2.getId(), null, "Chuyển bo")).getMessage()).contains(o.getCode());

        machineService.setStatus(w1.getId(), Machine.AdminStatus.ERROR, "Máy kêu");
        em.flush();
        assertThat(l.getMachineId()).isEqualTo(w2.getId());
    }

    @Test
    void aRunningCustomerBlocksStatusChange() {
        Order o = order(Order.Service.WASH, in(-40));
        leg(o, 1, w1, OrderLeg.Status.RUNNING, -10, 60);
        assertThat(refused(() -> machineService.setStatus(w1.getId(), Machine.AdminStatus.RETIRED, "Bỏ máy")).getMessage())
                .contains("đang có khách");
    }

    @Test
    void aLockerHoldingClothesCannotLoseItsBoard() {
        Order o = laundryOrder();
        UUID locker = UUID.randomUUID(), compartment = UUID.randomUUID();
        jdbc.update("insert into lockers (id, code) values (?, 'G1L1')", locker);
        jdbc.update("insert into locker_compartments (id, locker_id, compartment_no) values (?, ?, 3)", compartment, locker);
        jdbc.update("insert into devices (id, device_type, public_key, key_fingerprint, link_state, locker_id)"
                + " values (?, 'LOCKER', 'x', 'A1B2-C3D5', 'BOUND', ?)", LOCKER_BOARD, locker);
        jdbc.update("insert into locker_assignments (compartment_id, order_id, purpose, ticket_token_hash, valid_from, starts_at)"
                + " values (?, ?, 'PICK_UP', ?, now(), now())", compartment, o.getId(), UUID.randomUUID().toString());
        assertThat(refused(() -> admin.unbind(LOCKER_BOARD, "Gỡ bo tủ")).getMessage()).contains("G1L1").contains("ngăn 3");
        assertThat(refused(() -> admin.networkReset(LOCKER_BOARD, "Đổi Wi-Fi")).getMessage()).contains("ngăn 3");

        jdbc.update("update locker_assignments set active = false where order_id = ?", o.getId());
        admin.unbind(LOCKER_BOARD, "Gỡ bo tủ");
    }

    @Test
    void wifiResetOfAnIdleMachineIsWrittenToTheAuditLog() {
        admin.networkReset(BOARD, "Đổi Wi-Fi cửa hàng");
        em.flush();
        assertThat(jdbc.queryForObject("select reason from audit_logs where action = 'DEVICE_WIFI_RESET' and entity_id = ?",
                String.class, BOARD)).isEqualTo("Đổi Wi-Fi cửa hàng");
    }

    @Test
    void reusingTheCodeOfARetiredMachineSaysSo() {
        w2.setAdminStatus(Machine.AdminStatus.RETIRED);
        MachineDtos.CreateMachine same = new MachineDtos.CreateMachine("G1W2", Machine.Type.WASHER, new BigDecimal("8"), 30, false, 0, null);
        BusinessException e = refused(() -> machineService.create(same));
        assertThat(e.code()).isEqualTo(ErrorCode.CONFLICT);
        assertThat(e.details()).isEqualTo(Map.of("retiredMachineCode", "G1W2"));
    }

    // ---- G44 ----

    @Test
    void finishingMaintenanceEarlyReleasesTheRestOfTheWindow() {
        MachineReservation now1 = maintenance(-60, 180), later = maintenance(600, 660);
        w1.setDeploymentStatus(Machine.DeploymentStatus.TEST_PASSED);
        w1.setLastSelfTestPassed(true);
        em.flush();
        deployment.commission("G1W1");
        em.flush();
        assertThat(now1.isActive()).isFalse();
        assertThat(later.isActive()).isTrue();
        deployment.startScheduledMaintenance();
        assertThat(w1.getDeploymentStatus()).isEqualTo(Machine.DeploymentStatus.ACTIVE);
    }

    private MachineReservation maintenance(int from, int to) {
        MachineReservation r = new MachineReservation();
        r.setMachineId(w1.getId());
        r.setKind(MachineReservation.Kind.MAINTENANCE);
        r.setStartsAt(in(from));
        r.setEndsAt(in(to));
        r.setNote("Bảo trì");
        return reservations.saveAndFlush(r);
    }

    // ---- G27, G47 ----

    private void status(String json) {
        em.flush();
        em.clear();
        inbound.route(BOARD, "status", json);
        em.flush();
        em.clear();
    }

    private static final String FAULT = "{\"status\":\"ERROR\",\"phase\":\"ERROR\",\"running\":false,\"error\":\"DOOR_OPENED\",\"runId\":\"\"}";

    @Test
    void aBoardErrorOutsideACustomerCycleStopsSellingTheMachineOnce() {
        Order o = laundryOrder();
        LaundryMachineRun run = laundryRun(o, w1, LaundryMachineRun.Status.RUNNING);
        status(FAULT);
        status(FAULT);
        Machine m = machines.findById(w1.getId()).get();
        assertThat(m.getAdminStatus()).isEqualTo(Machine.AdminStatus.ERROR);
        assertThat(m.getDeploymentStatus()).isEqualTo(Machine.DeploymentStatus.MAINTENANCE);
        assertThat(m.sellable()).isFalse();
        assertThat(laundryRuns.findById(run.getId()).get().getStatus()).isEqualTo(LaundryMachineRun.Status.FAILED);
        assertThat(jdbc.queryForObject("select count(*) from audit_logs where action = 'MACHINE_STATUS_CHANGED' and entity_id = ?",
                Integer.class, w1.getId().toString())).isEqualTo(1);
    }

    @Test
    void aSelfTestAfterAFaultResetsTheBoardFirst() {
        jdbc.update("update devices set last_status = cast(? as jsonb) where id = ?", FAULT, BOARD);
        w1.setDeploymentStatus(Machine.DeploymentStatus.MAINTENANCE);
        em.flush();
        when(devices.machineTarget(w1.getId())).thenReturn(new DeviceCommandService.Target(BOARD, "G1W1"));
        DeviceCommand c = new DeviceCommand();
        c.setDeviceId(BOARD);
        when(devices.send(any(), any())).thenReturn(c);
        deployment.selfTest("G1W1");
        ArgumentCaptor<DeviceCommandService.Spec> first = ArgumentCaptor.forClass(DeviceCommandService.Spec.class);
        verify(devices, atLeastOnce()).trySend(any(), first.capture());
        assertThat(first.getValue().getType()).isEqualTo("RESET");
    }

    @Test
    void onlyRealStateChangesAreLogged() {
        String idle = "{\"status\":\"AVAILABLE\",\"phase\":\"IDLE\",\"error\":\"\",\"runId\":\"\",\"uptimeSeconds\":%d}";
        status(idle.formatted(1));
        status(idle.formatted(3));
        status(idle.formatted(5));
        status("{\"status\":\"RUNNING\",\"phase\":\"WASHING\",\"error\":\"\",\"runId\":\"r1\",\"remainingSeconds\":60}");
        status("{\"status\":\"RUNNING\",\"phase\":\"WASHING\",\"error\":\"\",\"runId\":\"r1\",\"remainingSeconds\":59}");
        assertThat(jdbc.queryForObject("select count(*) from device_messages where device_id = ?", Integer.class, BOARD)).isEqualTo(2);
    }

    // ---- G48 ----

    private UUID stopCommand(UUID legId) {
        DeviceCommand c = new DeviceCommand();
        c.setDeviceId(BOARD);
        c.setCommandType("STOP");
        c.setPayload("{}");
        c.setOrderLegId(legId);
        c.setSource(DeviceCommand.Source.STAFF);
        c.setRequestedBy(customer);
        c.setReason("Dừng máy");
        c.setStatus(DeviceCommand.Status.SENT);
        commandRepository.saveAndFlush(c);
        return c.getId();
    }

    private void ackStop(UUID id, boolean success) {
        em.flush();
        em.clear();
        inbound.route(BOARD, "command/ack", "{\"commandId\":\"" + id + "\",\"command\":\"STOP\",\"success\":" + success
                + ",\"reason\":\"" + (success ? "" : "STOP_AT_MACHINE") + "\"}");
        em.flush();
        em.clear();
    }

    @Test
    void aLaundryRunTheBoardCouldNotStopGoesBackToRunningAndKeepsTheMachine() {
        Order o = laundryOrder();
        LaundryMachineRun run = laundryRun(o, w1, LaundryMachineRun.Status.CANCELLED);
        run.setFinishedAt(Instant.now());
        MachineReservation r = reservations.findById(run.getReservationId()).get();
        r.setActive(false);
        MachineReservation next = support.reserve(w1.getId(), in(25), in(85));
        ackStop(stopCommand(null), false);

        LaundryMachineRun after = laundryRuns.findById(run.getId()).get();
        assertThat(after.getStatus()).isEqualTo(LaundryMachineRun.Status.RUNNING);
        assertThat(after.getFinishedAt()).isNull();
        assertThat(after.getFailureReason()).contains("tại máy");
        MachineReservation held = reservations.findById(run.getReservationId()).get();
        assertThat(held.isActive()).isTrue();
        assertThat(held.getEndsAt()).isEqualTo(next.getStartsAt());
        assertThat(jdbc.queryForObject("select count(*) from order_events where order_id = ? and event_type = 'MACHINE_STOP_REFUSED'",
                Integer.class, o.getId())).isEqualTo(1);
    }

    @Test
    void aCustomerLegTheBoardCouldNotStopGoesBackToRunning() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.AWAITING_UNLOAD, -10, 60);
        l.setStartedAt(in(-10));
        l.setFinishedAt(Instant.now());
        l.setInterruptionReason("Dừng máy");
        ackStop(stopCommand(l.getId()), false);
        OrderLeg after = legs.findById(l.getId()).get();
        assertThat(after.getStatus()).isEqualTo(OrderLeg.Status.RUNNING);
        assertThat(after.getFinishedAt()).isNull();
    }

    /** VN-08: lệnh bo từ chối vẫn là yêu cầu dừng của nhân viên; lệnh không gửi được tới bo và lệnh của hệ thống thì không. */
    @Test
    void aRefusedStopCountsAsAskedButAnUnsentOneDoesNot() {
        DeviceCommand unsent = commandRepository.findById(stopCommand(null)).get();
        unsent.setStatus(DeviceCommand.Status.FAILED);
        DeviceCommand system = commandRepository.findById(stopCommand(null)).get();
        system.setSource(DeviceCommand.Source.SYSTEM);
        em.flush();
        assertThat(commandRepository.staffStops(BOARD, in(-5), Limit.of(1))).isEmpty();
        UUID refused = stopCommand(null);
        ackStop(refused, false);
        assertThat(commandRepository.staffStops(BOARD, in(-5), Limit.of(1))).extracting(DeviceCommand::getId).containsExactly(refused);
        assertThat(commandRepository.staffStops(BOARD, in(5), Limit.of(1))).isEmpty();
    }

    /** Bản vá SC-26: nhân viên dừng làm khoảng giữ máy rút lại; bo từ chối thì khoảng giữ dài lại đủ cho lượt còn chạy. */
    @Test
    void aStoppedLegTheBoardCouldNotStopHoldsTheMachineUntilItReallyEnds() {
        OrderLeg l = stoppedLeg();
        ackStop(stopCommand(l.getId()), false);
        OrderLeg after = legs.findById(l.getId()).get();
        assertThat(after.getStatus()).isEqualTo(OrderLeg.Status.RUNNING);
        assertThat(support.reservation(after).getEndsAt()).isEqualTo(Timeline.endAfterStart(after.getStartedAt(),
                after.getCycleMinutes(), after.getExtraMinutes(), support.policy(orders.findById(after.getOrderId()).get())));
    }

    @Test
    void theNextBookingIsKeptWhenAStoppedLegRunsOn() {
        OrderLeg l = stoppedLeg();
        MachineReservation next = support.reserve(w1.getId(), in(20), in(80));
        ackStop(stopCommand(l.getId()), false);
        OrderLeg after = legs.findById(l.getId()).get();
        assertThat(after.getStatus()).isEqualTo(OrderLeg.Status.RUNNING);
        assertThat(support.reservation(after).getEndsAt()).isEqualTo(next.getStartsAt());
        assertThat(jdbc.queryForObject("select count(*) from order_events where order_id = ?"
                + " and event_type = 'MACHINE_RUNNING_INTO_NEXT_BOOKING'", Integer.class, l.getOrderId())).isEqualTo(1);
    }

    /** Lượt vừa bắt đầu 2 phút thì bị dừng: khoảng giữ còn tới 10 phút nữa. */
    private OrderLeg stoppedLeg() {
        Order o = order(Order.Service.WASH, in(-10));
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.AWAITING_UNLOAD, -10, 10);
        l.setStartedAt(in(-2));
        l.setFinishedAt(Instant.now());
        return l;
    }

    @Test
    void aStoreFaultLegStaysInterruptedButTheMachineStaysHeldAfterTheRerunMoved() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = leg(o, 1, w2, OrderLeg.Status.ACTIVATED, 0, 60);
        ackStop(stopCommand(l.getId()), false);
        assertThat(legs.findById(l.getId()).get().getStatus()).isEqualTo(OrderLeg.Status.ACTIVATED);
        assertThat(reservations.overlapping(w1.getId(), Instant.now(), in(3))).hasSize(1);
    }

    @Test
    void aStopTheBoardAcceptedChangesNothing() {
        Order o = laundryOrder();
        LaundryMachineRun run = laundryRun(o, w1, LaundryMachineRun.Status.CANCELLED);
        run.setFinishedAt(Instant.now());
        ackStop(stopCommand(null), true);
        assertThat(laundryRuns.findById(run.getId()).get().getStatus()).isEqualTo(LaundryMachineRun.Status.CANCELLED);
    }
}
