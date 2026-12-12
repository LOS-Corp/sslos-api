package com.laundry.notification;

import lombok.Getter;

/** Vé QR gắn trong email: ảnh đi kèm thư (không có liên kết công khai) và mã đơn để nhập tay khi không quét được. */
@Getter
public final class EmailTicket {

    /** Mã Content-ID, HTML trỏ tới ảnh bằng {@code cid:}. */
    static final String CONTENT_ID = "laundryos-ticket";

    private final String label;
    private final String orderCode;
    private final byte[] png;

    public EmailTicket(String label, String orderCode, byte[] png) {
        this.label = label;
        this.orderCode = orderCode;
        this.png = png;
    }
}
