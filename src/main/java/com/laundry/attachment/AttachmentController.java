package com.laundry.attachment;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.time.Instant;
import java.util.UUID;

/**
 * Tệp đính kèm chung, chỉ cho Chủ cửa hàng: tệp mở theo id gồm cả chứng từ hoàn tiền và rút ví. Ảnh đồ giặt hộ và biên lai
 * rút ví của khách có đường riêng, tự kiểm quyền rồi gọi {@link #stream}.
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "Tệp đính kèm")
public class AttachmentController {

    private final AttachmentService service;

    /** {@code url}: đọc trực tiếp ngắn hạn (R2 presigned), {@code null} thì đọc qua API tải xuống. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class AttachmentView {
        private final UUID id;
        private final String ownerType;
        private final UUID ownerId;
        private final String purpose;
        private final String note;
        private final String contentType;
        private final long sizeBytes;
        private final Instant createdAt;
        private final String url;

        public AttachmentView(UUID id, String ownerType, UUID ownerId, String purpose, String note, String contentType, long sizeBytes, Instant createdAt, String url) {
            this.id = id;
            this.ownerType = ownerType;
            this.ownerId = ownerId;
            this.purpose = purpose;
            this.note = note;
            this.contentType = contentType;
            this.sizeBytes = sizeBytes;
            this.createdAt = createdAt;
            this.url = url;
        }

        public static AttachmentView of(Attachment a, String url) {
            return new AttachmentView(a.getId(), a.getOwnerType(), a.getOwnerId(), a.getPurpose(), a.getNote(),
                    a.getContentType(), a.getSizeBytes(), a.getCreatedAt(), url);
        }
    }

    @PostMapping(value = "/api/staff/attachments", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Chủ cửa hàng tải tệp lên (ảnh ≤ 10 MB hoặc PDF) cho một đối tượng")
    public AttachmentView upload(@RequestParam String ownerType, @RequestParam UUID ownerId,
                                 @RequestParam String purpose, @RequestParam MultipartFile file) {
        requireOwner();
        Attachment a = service.store(ownerType, ownerId, purpose, file);
        return AttachmentView.of(a, service.directUrl(a));
    }

    @GetMapping("/api/staff/attachments/{id}")
    @Operation(summary = "Chủ cửa hàng mở một tệp đã lưu (chứng từ hoàn tiền, bồi thường, rút ví)")
    public ResponseEntity<Resource> download(@PathVariable UUID id) {
        requireOwner();
        return stream(service, service.get(id));
    }

    private static void requireOwner() {
        if (!Actor.user().has(Role.OWNER)) throw new BusinessException(ErrorCode.FORBIDDEN);
    }

    /** Trả nội dung tệp (đĩa hoặc R2) qua API, đã kiểm quyền ở tầng gọi. */
    public static ResponseEntity<Resource> stream(AttachmentService service, Attachment a) {
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(a.getContentType()))
                .contentLength(a.getSizeBytes())
                .header(HttpHeaders.CACHE_CONTROL, "private, max-age=300")
                .body(new InputStreamResource(service.open(a)));
    }
}
