package com.laundry.notification;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;

/** Một email: tiêu đề, bản chữ thường (ứng dụng thư không hiện HTML, bản xem trước) và bản HTML. */
@Getter
@EqualsAndHashCode
@ToString
public final class EmailContent {

    private final String subject;
    private final String text;
    private final String html;
    /** Vé QR gắn trong thư; null khi thư không có vé. */
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private final EmailTicket ticket;

    public EmailContent(String subject, String text, String html) {
        this(subject, text, html, null);
    }

    public EmailContent(String subject, String text, String html, EmailTicket ticket) {
        this.subject = subject;
        this.text = text;
        this.html = html;
        this.ticket = ticket;
    }
}
