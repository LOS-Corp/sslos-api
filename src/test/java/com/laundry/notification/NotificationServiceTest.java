package com.laundry.notification;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Thông báo: không SMS; khách có tài khoản nhận trong app + email. */
class NotificationServiceTest {

    static final Instant NOW = Instant.parse("2026-12-04T03:00:00Z");

    final NotificationRepository repository = mock(NotificationRepository.class);
    final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    final EmailSender email = mock(EmailSender.class);
    final NotificationService service = new NotificationService(repository, jdbc, JsonMapper.builder().build(),
            Clock.fixed(NOW, ZoneOffset.UTC), email);

    @Test
    void guestWithoutAccountGetsNothing() {
        service.enqueue(Notification.Type.LAUNDRY_READY, UUID.randomUUID(), null, "Xong", "Đồ đã xong", null, "k");
        verifyNoInteractions(jdbc);
    }

    @Test
    void accountHolderGetsInAppAndEmail() {
        UUID user = UUID.randomUUID();
        service.enqueue(Notification.Type.ORDER_CONFIRMED, UUID.randomUUID(), user, "Đặt lượt thành công", "Đơn A",
                null, "order:1");
        verify(jdbc).update(startsWith("insert into notifications"), any(), eq(user), any(), eq("ORDER_CONFIRMED"),
                eq("IN_APP"), anyString(), any(), eq("order:1"));
        verify(jdbc).update(startsWith("insert into notifications"), any(), eq(user), any(), eq("ORDER_CONFIRMED"),
                eq("EMAIL"), anyString(), any(), eq("order:1:email"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void emailIsSentToTheAccountAddress() {
        Notification n = emailRow();
        when(repository.due(NOW)).thenReturn(Collections.singletonList(n));
        when(jdbc.query(anyString(), any(RowMapper.class), eq(n.getUserId())))
                .thenReturn(Collections.singletonList(new String[]{"a@example.com", "An"}));
        when(email.send(eq("a@example.com"), any(EmailContent.class))).thenReturn(true);

        service.deliverDue();

        ArgumentCaptor<EmailContent> sentEmail = ArgumentCaptor.forClass(EmailContent.class);
        verify(email).send(eq("a@example.com"), sentEmail.capture());
        assertThat(sentEmail.getValue().getSubject()).isEqualTo("LaundryOS - Máy đã xong");
        assertThat(sentEmail.getValue().getHtml()).contains("Chào An,").contains("Mời bạn lấy đồ");
        assertThat(n.getStatus()).isEqualTo(Notification.Status.SENT);
        assertThat(n.getSentAt()).isEqualTo(NOW);
    }

    @Test
    @SuppressWarnings("unchecked")
    void failedEmailIsRetriedThenMarkedFailed() {
        Notification n = emailRow();
        when(repository.due(any(Instant.class))).thenReturn(Collections.singletonList(n));
        when(jdbc.query(anyString(), any(RowMapper.class), eq(n.getUserId())))
                .thenReturn(Collections.singletonList(new String[]{"a@example.com", "An"}));
        when(email.send(anyString(), any(EmailContent.class))).thenReturn(false);

        service.deliverDue();
        assertThat(n.getStatus()).isEqualTo(Notification.Status.PENDING);
        assertThat(n.getScheduledAt()).isEqualTo(NOW.plusSeconds(60 * NotificationService.RETRY_MINUTES));

        service.deliverDue();
        service.deliverDue();
        assertThat(n.getAttempts()).isEqualTo(NotificationService.MAX_EMAIL_ATTEMPTS);
        assertThat(n.getStatus()).isEqualTo(Notification.Status.FAILED);
        verify(email, times(3)).send(anyString(), any(EmailContent.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void inactiveAccountCancelsTheEmail() {
        Notification n = emailRow();
        when(repository.due(NOW)).thenReturn(Collections.singletonList(n));
        when(jdbc.query(anyString(), any(RowMapper.class), eq(n.getUserId()))).thenReturn(List.of());

        service.deliverDue();

        verify(email, never()).send(anyString(), any(EmailContent.class));
        assertThat(n.getStatus()).isEqualTo(Notification.Status.CANCELLED);
    }

    private static Notification emailRow() {
        Notification n = new Notification();
        n.setUserId(UUID.randomUUID());
        n.setType(Notification.Type.CYCLE_DONE);
        n.setChannel(Notification.Channel.EMAIL);
        n.setPayload("{\"title\":\"Máy đã xong\",\"body\":\"Mời bạn lấy đồ\"}");
        n.setScheduledAt(NOW);
        return n;
    }
}
