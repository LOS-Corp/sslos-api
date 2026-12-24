package com.laundry.issue;

import com.laundry.audit.AuditLog;
import com.laundry.audit.AuditLogRepository;
import com.laundry.audit.AuditService;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.kiosk.KioskRepository;
import com.laundry.machine.MachineRepository;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import com.laundry.order.OrderRepository;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import com.laundry.user.UserRepository;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** V9 (UAT ADM-14): Quản trị viên và chủ cửa hàng chuyển ticket đang mở cho nhau, nơi mới nhận lại từ đầu. */
class IssueForwardTest {
    private final IssueReportRepository issues = mock(IssueReportRepository.class);
    private final NotificationService notifications = mock(NotificationService.class);
    private final AuditService audit = mock(AuditService.class);
    private final AuditLogRepository logs = mock(AuditLogRepository.class);
    private final IssueControllers.IssueWorkflow workflow = new IssueControllers.IssueWorkflow(issues, notifications, audit, Clock.systemUTC());
    private final IssueControllers.IssueViews views = new IssueControllers.IssueViews(mock(MachineRepository.class),
            mock(OrderRepository.class), mock(UserRepository.class), mock(KioskRepository.class), logs, mock(IssueCompensationRepository.class), new ObjectMapper(), mock(IssueCompensationService.class),
            mock(com.laundry.order.OrderLegRepository.class));

    private static void login(Role role) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new Actor.User(UUID.randomUUID(), "Nam", Set.of(role)), null, List.of()));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private static IssueReport report(IssueReport.ReporterRole reporter, IssueReport.Target target, IssueReport.Status status) {
        IssueReport r = new IssueReport();
        r.setId(UUID.randomUUID());
        r.setReporterId(UUID.randomUUID());
        r.setReporterRole(reporter);
        r.setCategory(IssueReport.Category.MACHINE_ERROR);
        r.setTarget(target);
        r.setStatus(status);
        r.setHandledBy(UUID.randomUUID());
        r.setDescription("Máy W-001 không chạy");
        return r;
    }

    private static void assertError(ThrowingCallable call, ErrorCode code) {
        assertThatThrownBy(call).isInstanceOf(BusinessException.class).extracting("code").isEqualTo(code);
    }

    @Test
    void adminForwardsToTheStoreWhichTakesItFromTheStart() {
        login(Role.ADMIN);
        IssueReport r = report(IssueReport.ReporterRole.CUSTOMER, IssueReport.Target.ADMIN, IssueReport.Status.IN_PROGRESS);

        workflow.forward(r, IssueReport.Target.STORE, "  Lỗi máy, cửa hàng kiểm tra tại chỗ  ");

        assertThat(r.getTarget()).isEqualTo(IssueReport.Target.STORE);
        assertThat(r.getStatus()).isEqualTo(IssueReport.Status.OPEN);
        assertThat(r.getHandledBy()).isNull();
        verify(issues).saveAndFlush(r);
        verify(audit).user("ISSUE_FORWARDED", "issue_report", r.getId().toString(), "Lỗi máy, cửa hàng kiểm tra tại chỗ",
                Map.of("target", IssueReport.Target.ADMIN), Map.of("target", IssueReport.Target.STORE));
        // Khách được báo nơi xử lý mới; ghi chú giữa hai nơi xử lý không gửi cho khách.
        verify(notifications).enqueue(eq(Notification.Type.ISSUE_UPDATED), any(), eq(r.getReporterId()), anyString(),
                eq("Yêu cầu của bạn được chuyển tới cửa hàng để xử lý."), any(), anyString());
    }

    @Test
    void ownerForwardsToTheAdmin() {
        login(Role.OWNER);
        IssueReport r = report(IssueReport.ReporterRole.CUSTOMER, IssueReport.Target.STORE, IssueReport.Status.OPEN);
        workflow.forward(r, IssueReport.Target.ADMIN, "Lỗi ứng dụng, cửa hàng không sửa được");
        assertThat(r.getTarget()).isEqualTo(IssueReport.Target.ADMIN);
        verify(notifications).enqueue(any(), any(), any(), anyString(),
                eq("Yêu cầu của bạn được chuyển tới quản trị hệ thống để xử lý."), any(), anyString());
    }

    @Test
    void staffReportsAreForwardedWithoutACustomerNotification() {
        login(Role.ADMIN);
        IssueReport r = report(IssueReport.ReporterRole.STAFF, IssueReport.Target.ADMIN, IssueReport.Status.OPEN);
        workflow.forward(r, IssueReport.Target.STORE, "Máy tại cửa hàng");
        assertThat(r.getTarget()).isEqualTo(IssueReport.Target.STORE);
        verify(notifications, never()).enqueue(any(), any(), any(), anyString(), anyString(), any(), anyString());
    }

    @Test
    void closedTicketsSameTargetAndMissingNoteAreRejected() {
        login(Role.ADMIN);
        IssueReport closed = report(IssueReport.ReporterRole.CUSTOMER, IssueReport.Target.ADMIN, IssueReport.Status.RESOLVED);
        assertError(() -> workflow.forward(closed, IssueReport.Target.STORE, "Chuyển cửa hàng"), ErrorCode.ORDER_STATE);
        IssueReport atStore = report(IssueReport.ReporterRole.CUSTOMER, IssueReport.Target.STORE, IssueReport.Status.OPEN);
        assertError(() -> workflow.forward(atStore, IssueReport.Target.STORE, "Chuyển cửa hàng"), ErrorCode.VALIDATION_FAILED);
        IssueReport open = report(IssueReport.ReporterRole.CUSTOMER, IssueReport.Target.ADMIN, IssueReport.Status.OPEN);
        assertError(() -> workflow.forward(open, IssueReport.Target.STORE, " "), ErrorCode.REASON_REQUIRED);
        assertThat(open.getTarget()).isEqualTo(IssueReport.Target.ADMIN);
        verify(issues, never()).saveAndFlush(any());
        verifyNoInteractions(notifications);
    }

    @Test
    void onlyTheOwnerForwardsFromTheStoreAndOnlyStoreTickets() {
        IssueControllers.StaffIssueController store = new IssueControllers.StaffIssueController(issues, views, workflow);
        IssueReport r = report(IssueReport.ReporterRole.CUSTOMER, IssueReport.Target.STORE, IssueReport.Status.OPEN);
        when(issues.lock(r.getId())).thenReturn(Optional.of(r));
        login(Role.STAFF);
        assertError(() -> store.forward(r.getId(), new IssueControllers.ForwardBody("Chuyển quản trị")), ErrorCode.FORBIDDEN);
        login(Role.OWNER);
        IssueReport atAdmin = report(IssueReport.ReporterRole.CUSTOMER, IssueReport.Target.ADMIN, IssueReport.Status.OPEN);
        when(issues.lock(atAdmin.getId())).thenReturn(Optional.of(atAdmin));
        assertError(() -> store.forward(atAdmin.getId(), new IssueControllers.ForwardBody("Chuyển quản trị")), ErrorCode.NOT_FOUND);
        assertThat(store.forward(r.getId(), new IssueControllers.ForwardBody("Chuyển quản trị")).getTarget())
                .isEqualTo(IssueReport.Target.ADMIN);
    }

    /** Lý do chuyển hiện ở lịch sử của cửa hàng như ghi chú, không thành câu trả lời cho khách. */
    @Test
    void forwardShowsInStoreHistoryButNotAsACustomerReply() {
        IssueReport r = report(IssueReport.ReporterRole.CUSTOMER, IssueReport.Target.STORE, IssueReport.Status.OPEN);
        AuditLog log = new AuditLog();
        log.setAction("ISSUE_FORWARDED");
        log.setEntityId(r.getId().toString());
        log.setOccurredAt(Instant.parse("2026-12-17T03:00:00Z"));
        log.setBeforeData("{\"target\": \"ADMIN\"}");
        log.setAfterData("{\"target\": \"STORE\"}");
        log.setReason("Máy tại cửa hàng");
        when(logs.findByEntityTypeAndActionInAndEntityIdInOrderById(eq("issue_report"), any(), any())).thenReturn(List.of(log));

        List<IssueControllers.IssueView> store = views.storeViews(List.of(r));
        assertThat(store.get(0).getHistory()).extracting(IssueControllers.HistoryEntry::isNote, IssueControllers.HistoryEntry::getText)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(true, "Chuyển về cửa hàng: Máy tại cửa hàng"));
        assertThat(views.replies(List.of(r))).isEmpty();
    }
}
