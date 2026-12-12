package com.laundry.order;

import com.laundry.notification.EmailContent;
import com.laundry.notification.EmailSender;
import com.laundry.notification.NotificationService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Thư đặt lượt / đổi giờ trên PostgreSQL: có vé khi đơn còn hiệu lực, không có vé khi đơn đã hủy. */
class TicketEmailFlowTest extends OrderFlowTestBase {

    @Autowired
    NotificationService notifications;
    @MockitoBean
    EmailSender email;

    private EmailContent delivered(Order o, String title) {
        when(email.send(anyString(), any(EmailContent.class))).thenReturn(true);
        orders.saveAndFlush(o);
        for (java.util.UUID id : notifications.dueEmails()) notifications.deliverEmail(id);
        ArgumentCaptor<EmailContent> sent = ArgumentCaptor.forClass(EmailContent.class);
        verify(email, atLeastOnce()).send(anyString(), sent.capture());
        return sent.getAllValues().stream()
                .filter(e -> e.getSubject().endsWith(title) && e.getHtml().contains(o.getCode())).findFirst().orElseThrow();
    }

    private Order booked() {
        Order o = order(Order.Service.WASH, in(120));
        o.setStatus(Order.Status.CONFIRMED);
        o.setCheckedInAt(null);
        return orders.saveAndFlush(o);
    }

    @Test
    void bookingAndReschedulingEmailsCarryTheTicket() {
        Order o = booked();
        notifications.confirmed(o);
        assertThat(delivered(o, "Đặt lượt thành công").getTicket().getOrderCode()).isEqualTo(o.getCode());
        o.setRescheduleCount(1);
        notifications.rescheduled(o);
        assertThat(delivered(o, "Đã đổi giờ").getTicket()).isNotNull();
    }

    @Test
    void orderNoLongerConfirmedGetsNoTicket() {
        Order o = booked();
        notifications.confirmed(o);
        o.setStatus(Order.Status.IN_PROGRESS);
        assertThat(delivered(o, "Đặt lượt thành công").getTicket()).isNull();
    }
}
