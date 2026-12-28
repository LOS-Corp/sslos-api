package com.laundry.attachment;

import com.laundry.common.AfterCommit;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.security.Actor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Ảnh và chứng từ. Nội dung nằm ở {@link FileStorage} ({@code STORAGE_TYPE}: {@code local} = đĩa máy chủ,
 * {@code r2} = Cloudflare R2); DB lưu khóa, backend, loại, kích thước, SHA-256. Tệp cũ vẫn đọc đúng backend đã lưu.
 */
@Service
@Slf4j
public class AttachmentService {

    static final Set<String> OWNER_TYPES = Set.of("LAUNDRY_JOB", "FOUND_ITEM", "WITHDRAWAL", "ISSUE_COMPENSATION");
    static final Set<String> PURPOSES = Set.of("INTAKE_PHOTO", "DAMAGE_PHOTO", "ITEM_PHOTO", "RETURN_PHOTO",
            "TRANSFER_PROOF", "EVIDENCE");
    static final Set<String> IMAGE_TYPES = Set.of("image/jpeg", "image/png", "image/webp");
    private static final Set<String> CONTENT_TYPES = Set.of("image/jpeg", "image/png", "image/webp", "application/pdf");
    static final long MAX_BYTES = 10L * 1024 * 1024;
    /** Hạn URL presigned (R2) trả cho web / app. */
    static final Duration URL_TTL = Duration.ofMinutes(10);

    private final AttachmentRepository repository;
    private final Map<FileStorage.Backend, FileStorage> storages = new EnumMap<>(FileStorage.Backend.class);
    private final FileStorage primary;

    public AttachmentService(AttachmentRepository repository, List<FileStorage> available,
                             @Value("${app.storage.type:local}") String type) {
        this.repository = repository;
        for (FileStorage s : available) {
            storages.put(s.backend(), s);
        }
        FileStorage.Backend wanted = "r2".equalsIgnoreCase(type.trim()) ? FileStorage.Backend.R2 : FileStorage.Backend.LOCAL;
        this.primary = storages.get(wanted);
        if (primary == null) throw new IllegalStateException("Không có backend lưu trữ " + wanted);
    }

    @Transactional
    public Attachment store(String ownerType, UUID ownerId, String purpose, MultipartFile file) {
        return store(ownerType, ownerId, purpose, null, file, false);
    }

    /**
     * Lưu tệp rồi ghi dòng DB. Transaction rollback thì xóa tệp vừa lưu (không để tệp mồ côi).
     *
     * @param imagesOnly chỉ nhận ảnh (ảnh giặt hộ), không nhận PDF
     */
    @Transactional
    public Attachment store(String ownerType, UUID ownerId, String purpose, String note, MultipartFile file,
                            boolean imagesOnly) {
        if (!OWNER_TYPES.contains(ownerType) || !PURPOSES.contains(purpose)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Loại tệp đính kèm không hợp lệ");
        }
        if (file == null || file.isEmpty() || file.getSize() > MAX_BYTES) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Tệp rỗng hoặc lớn hơn 10 MB");
        }
        String contentType = file.getContentType();
        if (contentType == null || !(imagesOnly ? IMAGE_TYPES : CONTENT_TYPES).contains(contentType)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    imagesOnly ? "Chỉ nhận ảnh JPEG/PNG/WebP" : "Chỉ nhận ảnh JPEG/PNG/WebP hoặc PDF");
        }
        String cleanNote = note == null || note.isBlank() ? null : note.strip();
        if (cleanNote != null && cleanNote.length() > 300) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Chú thích ảnh tối đa 300 ký tự");
        }
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read upload", e);
        }
        // Lưu loại theo nội dung, không theo đuôi tệp trình duyệt gửi (TC-01).
        contentType = detectType(bytes);
        if (contentType == null || !(imagesOnly ? IMAGE_TYPES : CONTENT_TYPES).contains(contentType)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, imagesOnly
                    ? "Tệp này không phải ảnh JPEG, PNG hoặc WebP. Vui lòng chọn ảnh khác"
                    : "Tệp này không phải ảnh JPEG, PNG, WebP hoặc PDF. Vui lòng chọn tệp khác");
        }
        UUID id = UUID.randomUUID();
        String key = ownerType.toLowerCase() + "/" + LocalDate.now() + "/" + id;
        primary.put(key, bytes, contentType);
        FileStorage written = primary;
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status != STATUS_COMMITTED) deleteQuietly(written, key);
                }
            });
        }
        Attachment a = new Attachment();
        a.setId(id);
        a.setOwnerType(ownerType);
        a.setOwnerId(ownerId);
        a.setPurpose(purpose);
        a.setNote(cleanNote);
        a.setStorageKey(key);
        a.setStorageBackend(primary.backend());
        a.setContentType(contentType);
        a.setSizeBytes(bytes.length);
        a.setSha256(sha256(bytes));
        a.setUploadedBy(Actor.userIdOrNull());
        return repository.saveAndFlush(a);
    }

    /** Loại tệp theo chữ ký đầu tệp; null khi không phải loại nào đang nhận. */
    static String detectType(byte[] bytes) {
        String head = new String(bytes, 0, Math.min(bytes.length, 12), StandardCharsets.ISO_8859_1);
        if (head.startsWith("\u00FF\u00D8\u00FF")) return "image/jpeg";
        if (head.startsWith("\u0089PNG\r\n\u001A\n")) return "image/png";
        if (head.startsWith("RIFF") && head.startsWith("WEBP", 8)) return "image/webp";
        if (head.startsWith("%PDF-")) return "application/pdf";
        return null;
    }

    public Attachment get(UUID id) {
        Optional<Attachment> found = repository.findById(id);
        if (!found.isPresent()) {
            throw BusinessException.notFound("tệp đính kèm");
        }
        return found.get();
    }

    public List<Attachment> of(String ownerType, UUID ownerId) {
        return repository.findByOwnerTypeAndOwnerIdOrderByCreatedAt(ownerType, ownerId);
    }

    /** Như {@link #of(String, UUID)} cho nhiều đối tượng. */
    public List<Attachment> of(String ownerType, java.util.Collection<UUID> ownerIds) {
        return repository.findByOwnerTypeAndOwnerIdInOrderByCreatedAt(ownerType, ownerIds);
    }

    /** Tệp phải thuộc đúng đối tượng (ví dụ chứng từ của đúng yêu cầu rút). */
    public void requireOwned(UUID attachmentId, String ownerType, UUID ownerId) {
        Attachment a = get(attachmentId);
        if (!a.getOwnerType().equals(ownerType) || !a.getOwnerId().equals(ownerId)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Tệp đính kèm không thuộc đối tượng này");
        }
    }

    /** Luồng đọc nội dung; người gọi đóng luồng. */
    public InputStream open(Attachment a) {
        return storage(a).open(a.getStorageKey());
    }

    /** URL đọc trực tiếp ngắn hạn (R2) hoặc {@code null} (đọc qua API). */
    public String directUrl(Attachment a) {
        try {
            return storage(a).presignedUrl(a.getStorageKey(), a.getContentType(), URL_TTL);
        } catch (RuntimeException e) {
            log.warn("[STORAGE] cannot presign {}: {}", a.getId(), e.getMessage());
            return null;
        }
    }

    /** Xóa tệp và dòng DB; nội dung chỉ bị xóa sau khi transaction commit. */
    @Transactional
    public void delete(Attachment a) {
        repository.delete(a);
        FileStorage s = storage(a);
        String key = a.getStorageKey();
        AfterCommit.run(new Runnable() {
            @Override
            public void run() {
                deleteQuietly(s, key);
            }
        });
    }

    private FileStorage storage(Attachment a) {
        FileStorage s = storages.get(a.getStorageBackend());
        if (s == null) {
            throw new BusinessException(ErrorCode.CONFLICT, "Tệp nằm ở " + a.getStorageBackend()
                    + " nhưng máy chủ chưa cấu hình backend này");
        }
        return s;
    }

    private static void deleteQuietly(FileStorage s, String key) {
        try {
            s.delete(key);
        } catch (RuntimeException e) {
            log.warn("[STORAGE] cannot delete {} on {}: {}", key, s.backend(), e.getMessage());
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
