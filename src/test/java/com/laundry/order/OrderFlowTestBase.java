package com.laundry.order;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.laundry.device.DeviceCommandService;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.machine.MachineReservation;
import com.laundry.machine.MachineReservationRepository;
import com.laundry.user.User;
import com.laundry.user.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.slf4j.LoggerFactory;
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
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * Nền cho test luồng đơn trên PostgreSQL thật (chỉ giả lập bo điều khiển); mỗi test tự hoàn tác dữ liệu.
 * DB có sẵn máy của cửa hàng cũng chạy được: máy không do {@link #machine} tạo thì mất kết nối, nên không bao giờ được
 * chọn làm máy thay thế.
 */
@SpringBootTest(properties = {"app.mqtt.enabled=false", "app.jobs.enabled=false"})
@Transactional
abstract class OrderFlowTestBase {

    /** ân hạn 10, bấm START 3, lấy đồ 15, dọn 5, chuyển đồ 5, giữ thêm 10. */
    static final OrderPolicy POLICY = new OrderPolicy(10, 3, 15, 5, 5, 10, 20, 1000, 60, 30);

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
    private final Set<UUID> ownMachines = new HashSet<>();

    @BeforeEach
    void setup() {
        ownMachinesOnline();
        when(devices.trySend(any(), any())).thenReturn(true);
        customer = anotherCustomer();
        who = new MachineSwitchService.Requester(customer, null);
        w1 = machine("G1W1", Machine.Type.WASHER, 30);
        w2 = machine("G1W2", Machine.Type.WASHER, 30);
        d1 = machine("G1D1", Machine.Type.DRYER, 40);
    }

    /** Chỉ máy do test tạo là có kết nối; máy có sẵn trong DB thì không. */
    void ownMachinesOnline() {
        when(devices.isOnline(any())).thenAnswer(i -> ownMachines.contains(i.<UUID>getArgument(0)));
        when(devices.link(any())).thenAnswer(i -> ownMachines.contains(i.<UUID>getArgument(0))
                ? DeviceCommandService.Link.ONLINE : DeviceCommandService.Link.LOST);
        // Đọc gộp theo đúng những gì từng test đặt cho link().
        org.mockito.Mockito.doAnswer(i -> {
            Map<UUID, DeviceCommandService.Link> links = new HashMap<>();
            for (UUID id : i.<Collection<UUID>>getArgument(0)) links.put(id, devices.link(id));
            return links;
        }).when(devices).links(any());
    }

    UUID anotherCustomer() {
        User u = new User();
        u.setEmail("g1-" + UUID.randomUUID() + "@test.local");
        u.setFullName("Khách G1");
        u.setPhone("+8490" + (1_000_000 + new java.util.Random().nextInt(8_999_999)));
        u.setPasswordHash("x");
        return users.saveAndFlush(u).getId();
    }

    Machine machine(String code, Machine.Type type, int cycle) {
        Machine m = new Machine();
        m.setCode(code);
        m.setMachineType(type);
        m.setCapacityKg(new BigDecimal("8"));
        m.setCycleMinutes(cycle);
        m.setPriceVnd(30_000L);
        m.setDeploymentStatus(Machine.DeploymentStatus.ACTIVE);
        Machine saved = machines.saveAndFlush(m);
        ownMachines.add(saved.getId());
        return saved;
    }

    Instant in(int minutes) {
        return now.plus(Duration.ofMinutes(minutes));
    }

    /** Đơn app đã trả đủ, đã check-in; hạn check-in {@code deadline}. */
    Order order(Order.Service service, Instant deadline) {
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

    OrderLeg leg(Order o, int no, Machine m, OrderLeg.Status status, int from, int to) {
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

    Boolean violation(Order o) {
        orders.flush();
        return jdbc.queryForObject("select counts_as_violation from orders where id = ?", Boolean.class, o.getId());
    }

    /** Các câu SQL chạy trong {@code work}, của cả Hibernate lẫn JdbcTemplate, đọc qua log DEBUG của chúng. */
    static List<String> sqlOf(Runnable work) {
        ListAppender<ILoggingEvent> log = new ListAppender<>();
        log.start();
        List<Logger> loggers = List.of((Logger) LoggerFactory.getLogger("org.hibernate.SQL"),
                (Logger) LoggerFactory.getLogger(JdbcTemplate.class));
        List<Level> before = new ArrayList<>();
        for (Logger l : loggers) {
            before.add(l.getLevel());
            l.setLevel(Level.DEBUG);
            l.addAppender(log);
        }
        try {
            work.run();
        } finally {
            for (int i = 0; i < loggers.size(); i++) {
                loggers.get(i).detachAppender(log);
                loggers.get(i).setLevel(before.get(i));
            }
        }
        // JdbcTemplate ghi hai dòng cho một câu có tham số ("Executing prepared SQL query", "... statement [...]").
        List<String> sql = new ArrayList<>();
        for (ILoggingEvent e : log.list) {
            if (e.getLoggerName().equals("org.hibernate.SQL") || e.getFormattedMessage().contains("[")) sql.add(e.getFormattedMessage());
        }
        if (sql.isEmpty()) throw new AssertionError("không đếm được câu SQL nào");
        return sql;
    }
}
