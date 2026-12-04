package com.laundry.security;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;

import java.util.UUID;

/**
 * Mọi phiên của một tài khoản vừa bị chấm dứt (phiên bản token đã tăng). Phát trong transaction; người nghe xử lý sau
 * khi commit: {@link TokenGate} bỏ cache, kênh realtime đóng các kết nối đang mở của tài khoản đó.
 */
@Getter
@EqualsAndHashCode
@ToString
public final class SessionsEndedEvent {
    private final UUID userId;

    public SessionsEndedEvent(UUID userId) {
        this.userId = userId;
    }
}
