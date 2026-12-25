package com.laundry.notification;

import com.laundry.attachment.AttachmentService;
import com.laundry.audit.AuditService;
import com.laundry.device.Device;
import com.laundry.device.DeviceRepository;
import com.laundry.device.link.DeviceLinkHub;
import com.laundry.issue.IssueControllers;
import com.laundry.issue.IssueReport;
import com.laundry.issue.IssueReportRepository;
import com.laundry.locker.LockerRepository;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.order.QrCodes;
import com.laundry.realtime.RealtimePublisher;
import com.laundry.report.InsightService;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import com.laundry.user.UserRepository;
import com.laundry.wallet.WalletService;
import com.laundry.wallet.WalletWithdrawal;
import com.laundry.wallet.WalletWithdrawalRepository;
import com.laundry.wallet.WithdrawalService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** P2: hộp thông báo cho nhân viên / chủ cửa hàng / quản trị viên (chỉ trong app, mỗi tài khoản một dòng). */
class StaffInboxTest {

    private static final Instant NOW = Instant.parse("2026-12-19T07:05:00Z");
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private final NotificationRepository repository = mock(NotificationRepository.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final UserRepository users = mock(UserRepository.class);
    private final RealtimePublisher realtime = mock(RealtimePublisher.class);
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final NotificationService service = new NotificationService(repository, jdbc, JSON, clock,
            mock(EmailSender.class), new QrCodes("secret"), users, realtime, mock(com.laundry.order.BookingSupport.class));

    /** Các lệnh insert đã chạy: tham số theo thứ tự trong câu SQL của notifyRoles. */
    private final List<Object[]> inserts = new ArrayList<>();

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    private void insertsReturn(int rows) {
        when(jdbc.update(anyString(), any(Object[].class))).thenAnswer(inv -> {
            Object[] raw = inv.getArguments();
            Object[] params = raw.length == 2 && raw[1] instanceof Object[] ? (Object[]) raw[1]
                    : Arrays.copyOfRange(raw, 1, raw.length);
            inserts.add(params);
            return rows;
        });
    }

    private void accounts(Object[]... rows) {
        when(users.activeWithRoles(any())).thenReturn(Arrays.asList(rows));
    }

    private static JsonNode payload(Object[] insert) {
        return JSON.readTree((String) insert[4]);
    }

    @Test
    void notifyRoleWritesOneInAppRowPerAccountAndNoEmail() {
        insertsReturn(1);
        UUID owner = UUID.randomUUID(), staff = UUID.randomUUID(), both = UUID.randomUUID();
        accounts(new Object[]{owner, Role.OWNER}, new Object[]{staff, Role.STAFF},
                new Object[]{both, Role.STAFF}, new Object[]{both, Role.OWNER});

        service.notifyRole(Set.of(Role.OWNER, Role.STAFF), Notification.Type.PAYMENT_REJECTED_STORE, "Tiền về chưa ghi nhận",
                "Biên nhận BN1", "/owner/payments/rejected", NotificationService.HIGH, "payment-rejected:p1");

        assertThat(inserts).hasSize(3);
        assertThat(inserts).extracting(i -> i[1]).containsExactlyInAnyOrder(owner, staff, both);
        for (Object[] i : inserts) {
            assertThat(i[2]).isEqualTo("PAYMENT_REJECTED_STORE");
            assertThat(i[3]).isEqualTo("IN_APP");
            assertThat(i[6]).isEqualTo("SENT");
            assertThat(i[8]).isEqualTo("payment-rejected:p1:" + i[1]);
            JsonNode p = payload(i);
            assertThat(p.path("title").asString()).isEqualTo("Tiền về chưa ghi nhận");
            assertThat(p.path("body").asString()).isEqualTo("Biên nhận BN1");
            assertThat(p.path("link").asString()).isEqualTo("/owner/payments/rejected");
            assertThat(p.path("severity").asString()).isEqualTo("HIGH");
        }
        verify(realtime).staffInbox("PAYMENT_REJECTED_STORE");
    }

    @Test
    void anAccountWithTwoRolesGetsTheLinkOfTheWiderRole() {
        insertsReturn(1);
        UUID both = UUID.randomUUID(), staff = UUID.randomUUID();
        accounts(new Object[]{both, Role.STAFF}, new Object[]{staff, Role.STAFF}, new Object[]{both, Role.OWNER});

        service.notifyRoles(NotificationService.machineLinks("W-2"), Notification.Type.MACHINE_FAULT, "Máy W-2 báo lỗi",
                "Bo mạch báo lỗi E12.", NotificationService.HIGH, "machine-fault:m:1");

        assertThat(inserts).hasSize(2);
        for (Object[] i : inserts) {
            assertThat(payload(i).path("link").asString())
                    .isEqualTo(i[1].equals(both) ? "/admin/machines/W-2" : "/operations/machines");
        }
    }

    @Test
    void nobodyToTellOrAlreadyToldPublishesNothing() {
        insertsReturn(0);
        accounts();
        service.notifyRole(Set.of(Role.ADMIN), Notification.Type.TICKET_FORWARDED, "t", "b", "/admin/support",
                NotificationService.MEDIUM, "ticket-forward:x:1");
        assertThat(inserts).isEmpty();

        accounts(new Object[]{UUID.randomUUID(), Role.ADMIN});
        service.notifyRole(Set.of(Role.ADMIN), Notification.Type.TICKET_FORWARDED, "t", "b", "/admin/support",
                NotificationService.MEDIUM, "ticket-forward:x:1");
        assertThat(inserts).hasSize(1);
        verify(realtime, never()).staffInbox(anyString());
    }

    @Test
    void onlyRequestedRolesAreLookedUp() {
        insertsReturn(1);
        accounts();
        service.notifyRole(Set.of(Role.OWNER), Notification.Type.WITHDRAWAL_REQUESTED, "t", "b", "/approvals",
                NotificationService.MEDIUM, "withdrawal:w");
        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<Collection<Role>> roles = org.mockito.ArgumentCaptor.forClass(Collection.class);
        verify(users).activeWithRoles(roles.capture());
        assertThat(roles.getValue()).containsExactly(Role.OWNER);
    }

    @Test
    void unreadCountIsForTheCallerUpToNow() {
        UUID me = UUID.randomUUID();
        when(repository.unread(me, NOW)).thenReturn(3L);
        assertThat(service.unreadCount(me)).isEqualTo(3L);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new Actor.User(me, "Nam", Set.of(Role.OWNER)), null, List.of()));
        assertThat(new NotificationController(service).unreadCount().getCount()).isEqualTo(3L);
    }

    // ---- Điểm phát ----

    @Test
    void aWithdrawalRequestTellsTheOwner() {
        NotificationService notifications = mock(NotificationService.class);
        WalletWithdrawalRepository withdrawals = mock(WalletWithdrawalRepository.class);
        WithdrawalService withdrawalService = new WithdrawalService(withdrawals, mock(WalletService.class),
                mock(AttachmentService.class), mock(AuditService.class), notifications, clock);

        WalletWithdrawal w = withdrawalService.request(UUID.randomUUID(),
                new WithdrawalService.Request(50_000, "970436", "Vietcombank", "0123456789", "nguyen van a"));

        verify(notifications).notifyRole(eq(Set.of(Role.OWNER)), eq(Notification.Type.WITHDRAWAL_REQUESTED),
                eq("Yêu cầu rút ví 50.000 đ"), anyString(), eq("/approvals"), eq(NotificationService.MEDIUM),
                eq("withdrawal:" + w.getId()));
    }

    private static IssueReport ticket(IssueReport.ReporterRole reporter, IssueReport.Target target, IssueReport.Category c) {
        IssueReport r = new IssueReport();
        r.setReporterId(UUID.randomUUID());
        r.setReporterRole(reporter);
        r.setCategory(c);
        r.setTarget(target);
        r.setStatus(IssueReport.Status.OPEN);
        r.setDescription("Máy W-2 không chạy");
        return r;
    }

    private static void login(Role role) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new Actor.User(UUID.randomUUID(), "Nam", Set.of(role)), null, List.of()));
    }

    @Test
    void aForwardedTicketTellsTheReceivingRole() {
        NotificationService notifications = mock(NotificationService.class);
        IssueReportRepository issues = mock(IssueReportRepository.class);
        IssueControllers.IssueWorkflow workflow = new IssueControllers.IssueWorkflow(issues, notifications,
                mock(AuditService.class), clock);
        IssueControllers.IssueViews views = new IssueControllers.IssueViews(mock(MachineRepository.class),
                mock(com.laundry.order.OrderRepository.class), users, mock(com.laundry.kiosk.KioskRepository.class),
                mock(com.laundry.audit.AuditLogRepository.class), mock(com.laundry.issue.IssueCompensationRepository.class), JSON,
                mock(com.laundry.issue.IssueCompensationService.class), mock(com.laundry.order.OrderLegRepository.class));

        login(Role.OWNER);
        IssueReport up = ticket(IssueReport.ReporterRole.CUSTOMER, IssueReport.Target.STORE, IssueReport.Category.PAYMENT);
        when(issues.lock(up.getId())).thenReturn(Optional.of(up));
        new IssueControllers.StaffIssueController(issues, views, workflow).forward(up.getId(),
                new IssueControllers.ForwardBody("Lỗi ứng dụng"));
        verify(notifications).notifyRole(eq(Set.of(Role.ADMIN)), eq(Notification.Type.TICKET_FORWARDED), anyString(),
                anyString(), eq("/admin/support"), eq(NotificationService.MEDIUM), eq("ticket-forward:" + up.getId() + ":0"));

        login(Role.ADMIN);
        IssueReport down = ticket(IssueReport.ReporterRole.STAFF, IssueReport.Target.ADMIN, IssueReport.Category.DEVICE);
        when(issues.lock(down.getId())).thenReturn(Optional.of(down));
        new IssueControllers.AdminTicketController(issues, views, workflow).forward(down.getId(),
                new IssueControllers.ForwardBody("Cửa hàng tự xử lý"));
        verify(notifications).notifyRole(eq(Set.of(Role.OWNER)), eq(Notification.Type.TICKET_FORWARDED), anyString(),
                anyString(), eq("/support"), eq(NotificationService.MEDIUM), anyString());

        IssueReport back = ticket(IssueReport.ReporterRole.CUSTOMER, IssueReport.Target.ADMIN, IssueReport.Category.PAYMENT);
        when(issues.lock(back.getId())).thenReturn(Optional.of(back));
        new IssueControllers.AdminTicketController(issues, views, workflow).forward(back.getId(),
                new IssueControllers.ForwardBody("Cửa hàng tự xử lý"));
        verify(notifications).notifyRole(eq(Set.of(Role.OWNER)), eq(Notification.Type.TICKET_FORWARDED), anyString(),
                anyString(), eq("/customer-issues?q=" + back.getId().toString().substring(0, 6).toUpperCase()),
                eq(NotificationService.MEDIUM), eq("ticket-forward:" + back.getId() + ":0"));
    }

    @Test
    void aNewCustomerIssueTellsWhoCanSeeIt() {
        NotificationService notifications = mock(NotificationService.class);
        IssueReportRepository issues = mock(IssueReportRepository.class);
        IssueControllers.IssueWorkflow workflow = new IssueControllers.IssueWorkflow(issues, notifications,
                mock(AuditService.class), clock);
        IssueControllers.KioskIssueController kiosk = new IssueControllers.KioskIssueController(issues,
                mock(MachineRepository.class), mock(com.laundry.order.OrderRepository.class), workflow,
                mock(com.laundry.issue.RefundTickets.class), mock(com.laundry.user.UserRepository.class),
                mock(com.laundry.assisted.LockerCodeThrottle.class));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new Actor.Kiosk(UUID.randomUUID(), "Kiosk 1"), null, List.of()));

        IssueControllers.KioskIssueController.Created machine = kiosk.create(new IssueControllers.KioskIssueController
                .CreateBody(IssueReport.Category.LOCKER, null, "Tủ không mở", null, null));
        kiosk.create(new IssueControllers.KioskIssueController.CreateBody(IssueReport.Category.SERVICE, null,
                "Nhân viên không có mặt", null, null));
        kiosk.create(new IssueControllers.KioskIssueController.CreateBody(IssueReport.Category.APP, null,
                "Ứng dụng không mở", null, null));

        verify(notifications).notifyRole(eq(Set.of(Role.STAFF, Role.OWNER)), eq(Notification.Type.CUSTOMER_ISSUE_NEW),
                eq("Yêu cầu mới: tủ đồ"), anyString(), eq("/customer-issues?q=" + machine.getId().toString().substring(0, 6).toUpperCase()),
                eq(NotificationService.MEDIUM), eq("issue-new:" + machine.getId()));
        verify(notifications).notifyRole(eq(Set.of(Role.OWNER)), eq(Notification.Type.CUSTOMER_ISSUE_NEW),
                eq("Yêu cầu mới: dịch vụ"), anyString(), anyString(), anyString(), anyString());
        // Ứng dụng / tài khoản tới Quản trị viên: không báo ai (Quản trị viên chỉ nhận ticket được chuyển tới).
        verify(notifications, never()).notifyRole(any(), any(), eq("Yêu cầu mới: ứng dụng"), anyString(), anyString(),
                anyString(), anyString());
    }

    @Test
    void aBoardOfflineLongerThanTheGraceTellsStaffAndOwnerOnce() {
        NotificationService notifications = mock(NotificationService.class);
        MachineRepository machines = mock(MachineRepository.class);
        DeviceLinkHub hub = mock(DeviceLinkHub.class);
        StaffAlertJobs jobs = new StaffAlertJobs(mock(DeviceRepository.class), hub, machines, mock(LockerRepository.class),
                mock(InsightService.class), mock(WalletWithdrawalRepository.class), notifications, clock);
        Machine m = new Machine();
        m.setCode("W-2");
        m.setAdminStatus(Machine.AdminStatus.ACTIVE);
        when(machines.findById(m.getId())).thenReturn(Optional.of(m));
        Device d = new Device();
        d.setId("esp32-w2");
        d.setLinkState(Device.LinkState.BOUND);
        d.setMachineId(m.getId());
        d.setOnline(false);

        d.setLastSeenAt(NOW.minusSeconds(60)); // mới rớt 1 phút: còn trong ngưỡng chờ nối lại
        jobs.boardOffline(d, NOW);
        verify(notifications, never()).notifyRoles(any(), any(), anyString(), anyString(), anyString(), anyString());

        d.setLastSeenAt(NOW.minusSeconds(180));
        jobs.boardOffline(d, NOW);
        verify(notifications).notifyRoles(eq(Map.of(Role.OWNER, "/admin/machines/W-2", Role.STAFF, "/operations/machines")),
                eq(Notification.Type.BOARD_OFFLINE), eq("Máy W-2 mất kết nối"), anyString(), eq(NotificationService.HIGH),
                eq("board-offline:esp32-w2:" + NOW.minusSeconds(180).getEpochSecond()));
    }

    /** VN-02: tin tủ mất kết nối mở trang tủ, không mở trang máy. */
    @Test
    void anOfflineLockerOpensTheLockerPage() {
        NotificationService notifications = mock(NotificationService.class);
        LockerRepository lockers = mock(LockerRepository.class);
        StaffAlertJobs jobs = new StaffAlertJobs(mock(DeviceRepository.class), mock(DeviceLinkHub.class), mock(MachineRepository.class),
                lockers, mock(InsightService.class), mock(WalletWithdrawalRepository.class), notifications, clock);
        com.laundry.locker.Locker l = new com.laundry.locker.Locker();
        l.setCode("L-02");
        when(lockers.findById(l.getId())).thenReturn(Optional.of(l));
        Device d = new Device();
        d.setId("esp32-l2");
        d.setLinkState(Device.LinkState.BOUND);
        d.setLockerId(l.getId());
        d.setOnline(false);
        d.setLastSeenAt(NOW.minusSeconds(180));
        jobs.boardOffline(d, NOW);
        verify(notifications).notifyRoles(eq(Map.of(Role.OWNER, "/owner/iot", Role.STAFF, "/lockers")),
                eq(Notification.Type.BOARD_OFFLINE), eq("Tủ L-02 mất kết nối"), anyString(), eq(NotificationService.HIGH), anyString());
    }
}
