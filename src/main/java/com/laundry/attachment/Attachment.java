package com.laundry.attachment;

import com.laundry.common.AssignedIdEntity;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "attachments")
@Getter
@Setter
public class Attachment extends AssignedIdEntity<UUID> {
    @Id
    private UUID id = UUID.randomUUID();
    /** LAUNDRY_JOB, FOUND_ITEM, WITHDRAWAL, ISSUE_COMPENSATION (chứng từ chuyển khoản hoàn / bồi thường, ownerId = id phiếu báo lỗi) */
    private String ownerType;
    private UUID ownerId;
    /** INTAKE_PHOTO, DAMAGE_PHOTO, ITEM_PHOTO, RETURN_PHOTO, TRANSFER_PROOF, EVIDENCE */
    private String purpose;
    /** Chú thích ảnh, tùy chọn. */
    private String note;
    private String storageKey;
    @Enumerated(EnumType.STRING)
    private FileStorage.Backend storageBackend = FileStorage.Backend.LOCAL;
    private String contentType;
    private long sizeBytes;
    private String sha256;
    private UUID uploadedBy;
    @CreationTimestamp
    private Instant createdAt;
}
