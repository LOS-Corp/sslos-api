package com.laundry.auth;

import com.laundry.common.AssignedIdEntity;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;

import java.time.Instant;
import java.util.UUID;

/** Liên kết xác thực email gửi khi đăng ký; chỉ lưu SHA-256 của mã, dùng một lần. */
@Entity
@Table(name = "email_verification_tokens")
@Getter
@Setter
public class EmailVerificationToken extends AssignedIdEntity<UUID> {
    @Id
    private UUID id = UUID.randomUUID();
    private UUID userId;
    private String tokenHash;
    private Instant expiresAt;
    private Instant usedAt;
    @CreationTimestamp
    private Instant createdAt;
}
