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

    public EmailContent(String subject, String text, String html) {
        this.subject = subject;
        this.text = text;
        this.html = html;
    }
}
