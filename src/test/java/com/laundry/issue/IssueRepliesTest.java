package com.laundry.issue;

import com.laundry.audit.AuditLog;
import com.laundry.audit.AuditLogRepository;
import com.laundry.audit.AuditService;
import com.laundry.kiosk.KioskRepository;
import com.laundry.machine.MachineRepository;
import com.laundry.notification.NotificationService;
import com.laundry.order.OrderRepository;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import com.laundry.user.UserRepository;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.PageImpl;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** UAT CU1-09: khách thấy đủ các câu trả lời kèm giờ; mỗi câu trả lời một thông báo; câu trả lời vừa cột nhật ký. */
class IssueRepliesTest {
    private final IssueReportRepository issues = mock(IssueReportRepository.class);
    private final AuditLogRepository logs = mock(AuditLogRepository.class);
    private final IssueControllers.IssueViews views = new IssueControllers.IssueViews(mock(MachineRepository.class),
            mock(OrderRepository.class), mock(UserRepository.class), mock(KioskRepository.class), logs, mock(IssueCompensationRepository.class), new ObjectMapper(), mock(IssueCompensationService.class),
            mock(com.laundry.order.OrderLegRepository.class));

    private static void login(UUID id, Role role) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new Actor.User(id, "Nam", Set.of(role)), null, List.of()));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private static AuditLog log(UUID issue, String at, String status, String reply) {
        AuditLog l = new AuditLog();
        l.setEntityId(issue.toString());
        l.setOccurredAt(Instant.parse(at));
        l.setAfterData("{\"status\": \"" + status + "\"}");
        l.setReason(reply);
        return l;
    }

    private static IssueReport report() {
        IssueReport r = new IssueReport();
        r.setId(UUID.randomUUID());
        r.setReporterId(UUID.randomUUID());
        r.setCategory(IssueReport.Category.APP);
        r.setDescription("x");
        return r;
    }

    @Test
    void customerSeesEveryReplyOldestFirst() {
        login(UUID.randomUUID(), Role.CUSTOMER);
        IssueReport answered = report();
        IssueReport waiting = report();
        when(issues.findByReporterIdOrderByCreatedAtDesc(any(), any())).thenReturn(new PageImpl<>(List.of(answered, waiting)));
        when(logs.findByEntityTypeAndActionAndEntityIdInOrderById("issue_report", "ISSUE_UPDATED",
                List.of(answered.getId().toString(), waiting.getId().toString()))).thenReturn(List.of(
                log(answered.getId(), "2026-12-09T17:26:36Z", "IN_PROGRESS", "Đang kiểm tra"),
                log(answered.getId(), "2026-12-09T17:26:57Z", "RESOLVED", "Đã xử lý xong")));

        List<IssueControllers.IssueView> mine = new IssueControllers.CustomerIssueController(issues, views,
                mock(MachineRepository.class), mock(OrderRepository.class),
                mock(IssueControllers.IssueWorkflow.class), mock(RefundTickets.class)).mine(0, 20).getItems();

        assertThat(mine.get(0).getReplies()).containsExactly(
                new IssueControllers.Reply(Instant.parse("2026-12-09T17:26:36Z"), IssueReport.Status.IN_PROGRESS, "Đang kiểm tra"),
                new IssueControllers.Reply(Instant.parse("2026-12-09T17:26:57Z"), IssueReport.Status.RESOLVED, "Đã xử lý xong"));
        assertThat(mine.get(1).getReplies()).isEmpty();
    }

    /** G77: nhật ký bắt buộc có lý do, nhận xử lý mà chưa trả lời vẫn phải lưu được và khách không thấy câu trả lời giả. */
    @Test
    void takingAnIssueWithoutAReplyIsAllowedAndShowsNoReply() {
        login(UUID.randomUUID(), Role.ADMIN);
        AuditService audit = mock(AuditService.class);
        IssueReport r = report();
        new IssueControllers.IssueWorkflow(issues, mock(NotificationService.class), audit, Clock.systemUTC())
                .update(r, IssueReport.Status.IN_PROGRESS, " ");
        ArgumentCaptor<String> reason = ArgumentCaptor.forClass(String.class);
        verify(audit).user(eq("ISSUE_UPDATED"), eq("issue_report"), anyString(), reason.capture(), any(), any());
        assertThat(reason.getValue()).isNotBlank();
        when(logs.findByEntityTypeAndActionAndEntityIdInOrderById(anyString(), anyString(), any())).thenReturn(List.of(
                log(r.getId(), "2026-12-09T17:26:36Z", "IN_PROGRESS", reason.getValue())));
        assertThat(views.replies(List.of(r))).isEmpty();
    }

    @Test
    void twoRepliesWithTheSameStatusNotifyTwice() {
        login(UUID.randomUUID(), Role.ADMIN);
        NotificationService notifications = mock(NotificationService.class);
        IssueReport r = report();
        // Như JPA @Version: mỗi lần lưu tăng một.
        when(issues.saveAndFlush(any())).thenAnswer(i -> {
            ReflectionTestUtils.setField(r, "version", r.getVersion() + 1);
            return r;
        });
        IssueControllers.IssueWorkflow workflow = new IssueControllers.IssueWorkflow(issues, notifications, mock(AuditService.class),
                Clock.systemUTC());
        workflow.update(r, IssueReport.Status.IN_PROGRESS, "Đang kiểm tra");
        workflow.update(r, IssueReport.Status.IN_PROGRESS, "Đã hẹn thợ");

        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(notifications, times(2)).enqueue(any(), any(), eq(r.getReporterId()), anyString(), anyString(), any(), key.capture());
        assertThat(key.getAllValues()).doesNotHaveDuplicates();
    }

    @Test
    void replyMustFitTheAuditColumn() {
        Validator validator = Validation.buildDefaultValidatorFactory().getValidator();
        assertThat(validator.validate(new IssueControllers.UpdateBody(IssueReport.Status.RESOLVED, "a".repeat(500)))).isEmpty();
        assertThat(validator.validate(new IssueControllers.UpdateBody(IssueReport.Status.RESOLVED, "a".repeat(501))))
                .extracting(v -> v.getMessage()).containsExactly("Câu trả lời tối đa 500 ký tự");
    }
}
