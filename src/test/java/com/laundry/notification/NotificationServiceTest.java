package com.laundry.notification;

import com.laundry.order.Order;
import com.laundry.order.QrCodes;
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
    final QrCodes qr = new QrCodes("secret");
    final com.laundry.order.BookingSupport booking = mock(com.laundry.order.BookingSupport.class);
    final NotificationService service = new NotificationService(repository, jdbc, JsonMapper.builder().build(),
            Clock.fixed(NOW, ZoneOffset.UTC), email, qr, mock(com.laundry.user.UserRepository.class),
            mock(com.laundry.realtime.RealtimePublisher.class), booking);

    /** Email đến hạn {@code n}, như DeliveryJob lấy ra gửi từng thư. */
    private void due(Notification n) {
        when(repository.dueIds(eq(Notification.Channel.EMAIL), any(Instant.class))).thenReturn(List.of(n.getId()));
        when(repository.findById(n.getId())).thenReturn(java.util.Optional.of(n));
    }

    private void deliverDue() {
        service.deliverInApp();
        for (UUID id : service.dueEmails()) service.deliverEmail(id);
    }

    /** L7-01: thư nhắc của đơn đang giữ vì máy lỗi thì chờ, của đơn đã đóng thì bỏ; tin khác không bị xét. */
    @Test
    void remindersOfHeldOrClosedOrdersAreNotMailed() {
        Notification n = emailRow();
        n.setOrderId(UUID.randomUUID());
        n.setType(Notification.Type.REMIND_BEFORE_START);
        due(n);
        when(booking.reminder(n.getOrderId())).thenReturn(com.laundry.order.BookingSupport.Reminder.WAIT);
        deliverDue();
        assertThat(n.getStatus()).isEqualTo(Notification.Status.PENDING);
        assertThat(n.getAttempts()).isZero();
        when(booking.reminder(n.getOrderId())).thenReturn(com.laundry.order.BookingSupport.Reminder.DROP);
        deliverDue();
        assertThat(n.getStatus()).isEqualTo(Notification.Status.CANCELLED);
        verify(email, never()).send(anyString(), any(EmailContent.class));
    }

    /** G50: tin trong app có giao dịch riêng, không đi qua máy chủ thư. */
    @Test
    void inAppMessagesAreShownWithoutTouchingTheMailServer() {
        Notification n = emailRow();
        n.setChannel(Notification.Channel.IN_APP);
        when(repository.due(Notification.Channel.IN_APP, NOW)).thenReturn(Collections.singletonList(n));
        assertThat(service.deliverInApp()).isEqualTo(1);
        assertThat(n.getStatus()).isEqualTo(Notification.Status.SENT);
        verify(email, never()).send(anyString(), any(EmailContent.class));
    }

    /** G50: máy chủ thư treo ở thư đầu thì tin trong app các lần sau vẫn hiện, và không chạy hai lượt gửi thư một lúc. */
    @Test
    void aStuckMailServerDoesNotHoldBackInAppMessages() throws Exception {
        NotificationService stuck = mock(NotificationService.class);
        java.util.concurrent.CountDownLatch mailServer = new java.util.concurrent.CountDownLatch(1);
        UUID first = UUID.randomUUID(), second = UUID.randomUUID();
        when(stuck.dueEmails()).thenReturn(List.of(first, second));
        org.mockito.Mockito.doAnswer(inv -> {
            mailServer.await();
            throw new IllegalStateException("smtp");
        }).when(stuck).deliverEmail(first);
        NotificationController.DeliveryJob job = new NotificationController.DeliveryJob(stuck);
        job.deliver();
        job.deliver();
        job.deliver();
        verify(stuck, times(3)).deliverInApp();
        mailServer.countDown();
        verify(stuck, org.mockito.Mockito.timeout(5000)).deliverEmail(second); // một thư lỗi không chặn thư sau
        verify(stuck, times(1)).dueEmails();
    }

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

    /** UAT CU2-11: khách biết đã trả bao nhiêu, còn bao nhiêu; trả đủ và check-in có tin riêng. */
    @Test
    void customerIsToldAboutPaymentsAndCheckIn() {
        Order o = new Order();
        o.setCode("9MMWSW");
        o.setCustomerId(UUID.randomUUID());
        o.setChannel(Order.Channel.APP);
        o.setScheduledStartAt(NOW);
        o.setTotalAmount(30000);
        o.setPaidAmount(6000);
        service.confirmed(o);
        assertThat(payload("order:" + o.getId() + ":ORDER_CONFIRMED")).contains("Đã nhận 6.000 đ, còn 24.000 đ.");

        o.setPaidAmount(30000);
        service.paidInFull(o);
        assertThat(payload("order:" + o.getId() + ":PAID_IN_FULL:30000")).contains("Đơn 9MMWSW: đã nhận đủ 30.000 đ.");

        service.checkedIn(o, "W-004", NOW.plusSeconds(180));
        assertThat(payload("order:" + o.getId() + ":CHECKED_IN")).contains("máy W-004 đã sẵn sàng, bấm START trước 10:03.");
        // Check-in không gửi email.
        verify(jdbc, never()).update(anyString(), any(), any(), any(), any(), any(), any(), any(),
                eq("order:" + o.getId() + ":CHECKED_IN:email"));
    }

    private String payload(String dedupeKey) {
        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(startsWith("insert into notifications"), any(), any(), any(), any(), eq("IN_APP"), json.capture(), any(),
                eq(dedupeKey));
        return json.getValue();
    }

    @Test
    void walkInAndGuestOrdersGetNoCheckInNotice() {
        Order walkIn = new Order();
        walkIn.setChannel(Order.Channel.KIOSK);
        walkIn.setCustomerId(UUID.randomUUID());
        service.checkedIn(walkIn, "W-004", NOW);
        Order guest = new Order();
        guest.setChannel(Order.Channel.APP);
        service.checkedIn(guest, "W-004", NOW);
        verifyNoInteractions(jdbc);
    }

    @Test
    void openingTheInboxReadsOnlyWhatWasShown() {
        UUID user = UUID.randomUUID();
        Instant newestShown = NOW.minusSeconds(30);
        service.markAllRead(user, newestShown);
        verify(repository).markAllRead(user, newestShown, NOW);
    }

    @Test
    @SuppressWarnings("unchecked")
    void emailIsSentToTheAccountAddress() {
        Notification n = emailRow();
        due(n);
        when(jdbc.query(anyString(), any(RowMapper.class), eq(n.getUserId())))
                .thenReturn(Collections.singletonList(new String[]{"a@example.com", "An"}));
        when(email.send(eq("a@example.com"), any(EmailContent.class))).thenReturn(true);

        deliverDue();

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
        due(n);
        when(jdbc.query(anyString(), any(RowMapper.class), eq(n.getUserId())))
                .thenReturn(Collections.singletonList(new String[]{"a@example.com", "An"}));
        when(email.send(anyString(), any(EmailContent.class))).thenReturn(false);

        deliverDue();
        assertThat(n.getStatus()).isEqualTo(Notification.Status.PENDING);
        assertThat(n.getScheduledAt()).isEqualTo(NOW.plusSeconds(60 * NotificationService.RETRY_MINUTES));

        deliverDue();
        deliverDue();
        assertThat(n.getAttempts()).isEqualTo(NotificationService.MAX_EMAIL_ATTEMPTS);
        assertThat(n.getStatus()).isEqualTo(Notification.Status.FAILED);
        verify(email, times(3)).send(anyString(), any(EmailContent.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void inactiveAccountCancelsTheEmail() {
        Notification n = emailRow();
        due(n);
        when(jdbc.query(anyString(), any(RowMapper.class), eq(n.getUserId()))).thenReturn(List.of());

        deliverDue();

        verify(email, never()).send(anyString(), any(EmailContent.class));
        assertThat(n.getStatus()).isEqualTo(Notification.Status.CANCELLED);
    }

    /** Gửi một thư ORDER_CONFIRMED cho đơn {@code row} (mã, dịch vụ, kênh, id vé tủ); null = đơn không còn CONFIRMED. */
    @SuppressWarnings("unchecked")
    private EmailContent confirmedEmail(UUID orderId, Notification.Type type, String[] row) {
        Notification n = emailRow();
        n.setType(type);
        n.setOrderId(orderId);
        due(n);
        when(jdbc.query(anyString(), any(RowMapper.class), eq(n.getUserId())))
                .thenReturn(Collections.singletonList(new String[]{"a@example.com", "An"}));
        when(jdbc.query(anyString(), any(RowMapper.class), eq(orderId)))
                .thenReturn(row == null ? List.of() : Collections.singletonList(row));
        when(email.send(anyString(), any(EmailContent.class))).thenReturn(true);
        deliverDue();
        ArgumentCaptor<EmailContent> sent = ArgumentCaptor.forClass(EmailContent.class);
        verify(email).send(anyString(), sent.capture());
        assertThat(n.getStatus()).isEqualTo(Notification.Status.SENT);
        return sent.getValue();
    }

    @Test
    void bookingEmailCarriesTheCheckInTicketTheKioskAccepts() throws Exception {
        UUID order = UUID.randomUUID();
        EmailContent e = confirmedEmail(order, Notification.Type.ORDER_CONFIRMED, new String[]{"U6J3PH", "WASH", "APP", null});
        assertThat(QrImageTest.read(e.getTicket().getPng())).isEqualTo(qr.orderToken(order));
        assertThat(e.getHtml()).contains("Vé check-in").contains("U6J3PH").contains("src=\"cid:laundryos-ticket\"");
        // Mã vé chỉ nằm trong ảnh, không lộ ở chữ hay log.
        assertThat(e.getHtml() + e.getText() + e).doesNotContain(qr.orderToken(order));
    }

    @Test
    void laundryEmailCarriesTheLockerTicketInstead() throws Exception {
        UUID assignment = UUID.randomUUID();
        EmailContent e = confirmedEmail(UUID.randomUUID(), Notification.Type.ORDER_CONFIRMED,
                new String[]{"U6J3PH", "LAUNDRY", "APP", assignment.toString()});
        assertThat(QrImageTest.read(e.getTicket().getPng())).isEqualTo(qr.lockerTicketToken(assignment));
        assertThat(e.getHtml()).contains("Vé gửi đồ");
    }

    @Test
    void laundryBookedAtTheKioskHasNoTicket() {
        assertThat(confirmedEmail(UUID.randomUUID(), Notification.Type.ORDER_CONFIRMED,
                new String[]{"U6J3PH", "LAUNDRY", "KIOSK", UUID.randomUUID().toString()}).getTicket()).isNull();
    }

    @Test
    void cancelledOrderHasNoTicket() {
        EmailContent e = confirmedEmail(UUID.randomUUID(), Notification.Type.ORDER_CONFIRMED, null);
        assertThat(e.getTicket()).isNull();
        assertThat(e.getHtml()).doesNotContain("cid:");
    }

    @Test
    void otherEmailsHaveNoTicket() {
        assertThat(confirmedEmail(UUID.randomUUID(), Notification.Type.CYCLE_DONE,
                new String[]{"U6J3PH", "WASH", "APP", null}).getTicket()).isNull();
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
