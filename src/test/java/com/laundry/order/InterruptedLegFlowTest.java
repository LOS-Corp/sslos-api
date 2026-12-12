package com.laundry.order;

import com.laundry.common.error.BusinessException;
import com.laundry.device.DeviceCommandService;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.machine.MachineReservation;
import com.laundry.machine.MachineReservationRepository;
import com.laundry.user.User;
import com.laundry.user.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * UAT G1 trên PostgreSQL thật: máy hỏng giữa chừng rồi bỏ lượt / chạy lại lỡ START thì khách không bị tính "không đến",
 * và khách đặt sau luôn giữ đúng giờ. Cần một PostgreSQL trống như {@link com.laundry.ApplicationContextTest}; mỗi test
 * tự hoàn tác dữ liệu.
 */
@SpringBootTest(properties = {"app.mqtt.enabled=false", "app.jobs.enabled=false"})
@Transactional
class InterruptedLegFlowTest {

    /** check-in sớm 15, ân hạn 10, bấm START 3, lấy đồ 15, dọn 5, chuyển đồ 5, giữ thêm 10. */
    static final OrderPolicy POLICY = new OrderPolicy(15, 10, 3, 15, 5, 5, 10, 20, 1000, 60, 30);

    @MockitoBean
    DeviceCommandService devices;
    @Autowired
    OrderRepository orders;
    @Autowired
    OrderLegRepository legs;
    @Autowired
    MachineRepository machines;
    @Autowired
    MachineReservationRepository reservations;
    @Autowired
    UserRepository users;
    @Autowired
    BookingSupport support;
    @Autowired
    BookingService booking;
    @Autowired
    MachineRunService runs;
    @Autowired
    MachineSwitchService switches;
    @Autowired
    ReassignmentService reassignment;
    @Autowired
    JdbcTemplate jdbc;

    final Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    UUID customer;
    MachineSwitchService.Requester who;
    Machine w1, w2, d1;

    @BeforeEach
    void setup() {
        when(devices.isOnline(any())).thenReturn(true);
        when(devices.trySend(any(), any())).thenReturn(true);
        User u = new User();
        u.setEmail("g1-" + UUID.randomUUID() + "@test.local");
        u.setFullName("Khách G1");
        u.setPhone("+8490" + (1_000_000 + new java.util.Random().nextInt(8_999_999)));
        u.setPasswordHash("x");
        customer = users.saveAndFlush(u).getId();
        who = new MachineSwitchService.Requester(customer, null);
        w1 = machine("G1W1", Machine.Type.WASHER, 30);
        w2 = machine("G1W2", Machine.Type.WASHER, 30);
        d1 = machine("G1D1", Machine.Type.DRYER, 40);
    }

    private Machine machine(String code, Machine.Type type, int cycle) {
        Machine m = new Machine();
        m.setCode(code);
        m.setMachineType(type);
        m.setCapacityKg(new BigDecimal("8"));
        m.setCycleMinutes(cycle);
        m.setPriceVnd(30_000L);
        m.setDeploymentStatus(Machine.DeploymentStatus.ACTIVE);
        return machines.saveAndFlush(m);
    }

    private Instant in(int minutes) {
        return now.plus(Duration.ofMinutes(minutes));
    }

    /** Đơn app đã trả đủ, đã check-in; hạn check-in {@code deadline}. */
    private Order order(Order.Service service, Instant deadline) {
        Order o = new Order();
        o.setCode(com.laundry.common.Tokens.orderCode());
        o.setQrTokenHash(UUID.randomUUID().toString());
        o.setChannel(Order.Channel.APP);
        o.setService(service);
        o.setCustomerId(customer);
        o.setStatus(Order.Status.IN_PROGRESS);
        o.setScheduledStartAt(in(-60));
        o.setCheckinOpensAt(in(-75));
        o.setCheckinDeadlineAt(deadline);
        o.setCheckedInAt(in(-50));
        o.setPolicySnapshot(support.json(POLICY));
        o.setTotalAmount(30_000);
        o.setPaidAmount(30_000);
        return orders.saveAndFlush(o);
    }

    private OrderLeg leg(Order o, int no, Machine m, OrderLeg.Status status, int from, int to) {
        MachineReservation r = support.reserve(m.getId(), in(from), in(to));
        OrderLeg l = new OrderLeg();
        l.setOrderId(o.getId());
        l.setLegNo(no);
        l.setMachineType(m.getMachineType());
        l.setMachineId(m.getId());
        l.setReservationId(r.getId());
        l.setPriceAmount(30_000);
        l.setCycleMinutes(m.getCycleMinutes());
        l.setCapacityKg(m.getCapacityKg());
        l.setPlannedStartAt(in(from));
        l.setStatus(status);
        if (no == 1) l.setStartDeadlineAt(o.getCheckinDeadlineAt());
        return legs.saveAndFlush(l);
    }

    /** Lượt giặt chạy được một lúc thì máy hỏng; máy đã được nhả như MachineRunService.deviceFault. */
    private OrderLeg interruptedWash(Order o) {
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.INTERRUPTED, -60, 40);
        l.setStartedAt(in(-20));
        l.setInterruptionReason("Máy báo lỗi: DOOR_OPEN");
        support.release(l);
        w1.setAdminStatus(Machine.AdminStatus.ERROR);
        w1.setStatusReason("Máy tự báo lỗi");
        machines.saveAndFlush(w1);
        return legs.saveAndFlush(l);
    }

    private List<String> offered(Order o, OrderLeg l) {
        List<String> codes = new ArrayList<>();
        for (MachineSwitchService.Option x : switches.options(o.getId(), l.getLegNo(), MachineSwitch.Reason.BROKEN, who)) {
            if (x.getCode().startsWith("G1")) codes.add(x.getCode());
        }
        return codes;
    }

    private Boolean violation(Order o) {
        orders.flush();
        return jdbc.queryForObject("select counts_as_violation from orders where id = ?", Boolean.class, o.getId());
    }

    @Test
    void droppingTheOnlyBrokenLegClosesTheOrderAsStoreFaultNotNoShow() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = interruptedWash(o);
        switches.cancelInterrupted(o.getId(), l.getLegNo(), who);
        booking.noShow(o.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.CANCELLED);
        assertThat(o.getCancellationKind()).isEqualTo(Order.CancellationKind.STORE_FAULT);
        assertThat(violation(o)).isFalse();
    }

    @Test
    void missedRerunFreesTheMachineAndCanBePickedAgainEvenAfterSomeoneElseTookIt() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = interruptedWash(o);
        switches.change(o.getId(), 1, w2.getId(), MachineSwitch.Reason.BROKEN, false, who);
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.ACTIVATED);
        assertThat(l.getMachineId()).isEqualTo(w2.getId());

        // Vừa hết hạn vài giây: STARTED có thể đang trên đường tới, chưa nhả máy và không thành "không đến".
        l.setStartDeadlineAt(Instant.now().minusSeconds(3));
        l.setActivationExpiresAt(Instant.now().minusSeconds(3));
        booking.noShow(o.getId());
        runs.expireActivation(l.getId());
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.ACTIVATED);

        l.setActivationExpiresAt(Instant.now().minusSeconds(60));
        booking.noShow(o.getId());
        runs.expireActivation(l.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.IN_PROGRESS);
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.INTERRUPTED);
        assertThat(support.reservation(l).isActive()).isFalse();
        assertThat(offered(o, l)).containsExactly("G1W2");

        // Khách khác giữ W2 ngay sau đó: không còn được chọn, và giữ chỗ của họ không bị đụng.
        MachineReservation other = support.reserve(w2.getId(), in(1), in(60));
        assertThat(offered(o, l)).isEmpty();
        assertThatThrownBy(() -> switches.change(o.getId(), 1, w2.getId(), MachineSwitch.Reason.BROKEN, false, who))
                .isInstanceOf(BusinessException.class);
        // Có máy khác trống: chạy lại được dù khoảng giữ cũ (W2) đã thuộc về khách kia.
        Machine w3 = machine("G1W3", Machine.Type.WASHER, 30);
        switches.change(o.getId(), 1, w3.getId(), MachineSwitch.Reason.BROKEN, false, who);
        assertThat(l.getMachineId()).isEqualTo(w3.getId());
        assertThat(support.reservation(l).isActive()).isTrue();
        assertThat(reservations.findById(other.getId()).get().getStartsAt()).isEqualTo(in(1));
    }

    @Test
    void switchingNearTheDeadlineExtendsItOnlyWhenTheNextCustomerKeepsTheirSlot() {
        // Hạn còn 1 phút, khoảng giữ tới phút 54 = 1 + 3 + 30 + 15 + 5. Gia hạn START thì cần W2 trống tới phút 56.
        Order o = order(Order.Service.WASH, in(1));
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.ACTIVATED, -9, 54);
        l.setActivationExpiresAt(in(2));
        MachineReservation next = support.reserve(w2.getId(), in(54), in(120));
        assertThat(offered(o, l)).isEmpty();

        support.release(legOf(next));
        support.reserve(w2.getId(), in(58), in(120));
        assertThat(offered(o, l)).containsExactly("G1W2");
        switches.change(o.getId(), 1, w2.getId(), MachineSwitch.Reason.BROKEN, false, who);
        assertThat(l.getStartDeadlineAt()).isAfterOrEqualTo(in(3));
        assertThat(support.reservation(l).getEndsAt()).isAfterOrEqualTo(in(56)).isBefore(in(58));
    }

    /** Bọc một khoảng giữ để dùng BookingSupport.release. */
    private static OrderLeg legOf(MachineReservation r) {
        OrderLeg l = new OrderLeg();
        l.setReservationId(r.getId());
        return l;
    }

    @Test
    void droppingTheBrokenWashOpensThePaidDryer() {
        Order o = order(Order.Service.WASH_DRY, in(-40));
        interruptedWash(o);
        OrderLeg dry = leg(o, 2, d1, OrderLeg.Status.SCHEDULED, 10, 75);
        switches.cancelInterrupted(o.getId(), 1, who);
        assertThat(o.getStatus()).isEqualTo(Order.Status.IN_PROGRESS);
        assertThat(dry.getStatus()).isEqualTo(OrderLeg.Status.ACTIVATED);
        booking.noShow(o.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.IN_PROGRESS);

        // Khách không dùng máy sấy: hết cả lần giữ thêm thì đơn đóng là lỗi cửa hàng.
        dry.setActivationCount(2);
        dry.setActivationExpiresAt(Instant.now().minusSeconds(1));
        runs.expireActivation(dry.getId());
        assertThat(o.getCancellationKind()).isEqualTo(Order.CancellationKind.STORE_FAULT);
        assertThat(violation(o)).isFalse();
    }

    @Test
    void droppingTheBrokenWashClosesTheOrderWhenTheDryerNoLongerFitsBeforeTheNextCustomer() {
        Order o = order(Order.Service.WASH_DRY, in(-40));
        interruptedWash(o);
        // Giờ sấy đã trôi qua 30 phút; khách sau giữ D1 ngay khi khoảng này hết.
        OrderLeg dry = leg(o, 2, d1, OrderLeg.Status.SCHEDULED, -30, 35);
        MachineReservation next = support.reserve(d1.getId(), in(35), in(100));
        switches.cancelInterrupted(o.getId(), 1, who);
        assertThat(dry.getStatus()).isEqualTo(OrderLeg.Status.CANCELLED);
        assertThat(o.getStatus()).isEqualTo(Order.Status.CANCELLED);
        assertThat(o.getCancellationKind()).isEqualTo(Order.CancellationKind.STORE_FAULT);
        MachineReservation kept = reservations.findById(next.getId()).get();
        assertThat(kept.isActive()).isTrue();
        assertThat(kept.getStartsAt()).isEqualTo(in(35));
    }

    @Test
    void aBrokenMachineReassignedNearTheDeadlineGivesTheCheckedInCustomerTimeToStart() {
        Order o = order(Order.Service.WASH, in(1));
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.ACTIVATED, -9, 54);
        assertThat(reassignment.reassign(o, l, "Máy G1W1 báo lỗi")).isTrue();
        assertThat(l.getStartDeadlineAt()).isAfterOrEqualTo(in(3));

        // Khách chưa đến (chưa check-in) thì giữ nguyên hạn, quá hạn vẫn là "không đến".
        Order absent = order(Order.Service.WASH, in(1));
        absent.setCheckedInAt(null);
        Machine w4 = machine("G1W4", Machine.Type.WASHER, 30);
        machine("G1W5", Machine.Type.WASHER, 30);
        OrderLeg a = leg(absent, 1, w4, OrderLeg.Status.SCHEDULED, -9, 54);
        assertThat(reassignment.reassign(absent, a, "Máy G1W4 báo lỗi")).isTrue();
        assertThat(a.getStartDeadlineAt()).isEqualTo(in(1));
        absent.setCheckinDeadlineAt(in(-1));
        a.setStartDeadlineAt(in(-1));
        booking.noShow(absent.getId());
        assertThat(absent.getStatus()).isEqualTo(Order.Status.NO_SHOW);
        assertThat(violation(absent)).isTrue();
    }
}
