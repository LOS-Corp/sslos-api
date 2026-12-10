package com.laundry.assisted;

import com.laundry.attachment.Attachment;
import com.laundry.attachment.AttachmentService;
import com.laundry.audit.AuditService;
import com.laundry.common.Reasons;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import com.laundry.order.Order;
import com.laundry.order.OrderEventLog;
import com.laundry.order.OrderRepository;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Ảnh và tình trạng đồ giặt hộ, làm bằng chứng khi khách khiếu nại (§13; phần không dùng AI của mục 7):
 * <ul>
 *   <li>Nhân viên chụp lúc nhận đồ (INTAKE_PHOTO), hư hỏng / vết bẩn có sẵn (DAMAGE_PHOTO), món đặc biệt (ITEM_PHOTO),
 *       đồ sạch lúc cất vào ngăn trả đồ (RETURN_PHOTO); mỗi ảnh có chú thích.</li>
 *   <li>Ghi chú tình trạng đồ lúc nhận: khách xem được và được báo (khác ghi chú nội bộ).</li>
 *   <li>Khách xem ảnh của đơn mình; chỉ người tải lên hoặc Chủ cửa hàng / Quản trị viên xóa được ảnh, bắt buộc lý do.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class LaundryPhotoService {

    static final String OWNER_TYPE = "LAUNDRY_JOB";
    static final Set<String> PURPOSES = Set.of("INTAKE_PHOTO", "DAMAGE_PHOTO", "ITEM_PHOTO", "RETURN_PHOTO");
    /** Nhân viên đã cầm đồ: từ lúc lấy khỏi tủ tới khi khách nhận (sau đó vẫn chụp được để xử lý khiếu nại). */
    static final Set<LaundryJob.Stage> HANDLED = EnumSet.of(LaundryJob.Stage.RECEIVED, LaundryJob.Stage.QUOTED,
            LaundryJob.Stage.PROCESSING, LaundryJob.Stage.READY, LaundryJob.Stage.PICKED_UP, LaundryJob.Stage.UNCLAIMED);
    static final Set<LaundryJob.Stage> CONDITION_EDITABLE = EnumSet.of(LaundryJob.Stage.RECEIVED,
            LaundryJob.Stage.QUOTED, LaundryJob.Stage.PROCESSING, LaundryJob.Stage.READY);
    static final int MAX_PHOTOS = 30;

    private final OrderRepository orders;
    private final LaundryJobRepository jobs;
    private final AttachmentService attachments;
    private final NotificationService notifications;
    private final OrderEventLog events;
    private final AuditService audit;
    private final Clock clock;

    @Transactional
    public Attachment addPhoto(UUID orderId, String purpose, String note, MultipartFile file) {
        Order o = laundryOrder(orderId);
        LaundryJob j = jobs.locked(orderId);
        if (!PURPOSES.contains(purpose)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Loại ảnh không hợp lệ");
        }
        if (!HANDLED.contains(j.getStage())) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Chỉ chụp ảnh sau khi đã lấy đồ khỏi tủ");
        }
        if (attachments.of(OWNER_TYPE, orderId).size() >= MAX_PHOTOS) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Mỗi đơn tối đa " + MAX_PHOTOS + " ảnh");
        }
        Attachment a = attachments.store(OWNER_TYPE, orderId, purpose, note, file, true);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("photoId", a.getId().toString());
        data.put("purpose", purpose);
        if (a.getNote() != null) data.put("note", a.getNote());
        events.record(o.getId(), "LAUNDRY_PHOTO_ADDED", o.getStatus(), o.getStatus(), data);
        return a;
    }

    @Transactional
    public void deletePhoto(UUID orderId, UUID photoId, String rawReason) {
        String reason = Reasons.require(rawReason);
        Order o = laundryOrder(orderId);
        Attachment a = photo(orderId, photoId);
        Actor.User user = Actor.user();
        boolean manager = user.has(Role.OWNER) || user.has(Role.ADMIN);
        if (!manager && !user.getId().equals(a.getUploadedBy())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "Chỉ người chụp hoặc Chủ cửa hàng xóa được ảnh");
        }
        attachments.delete(a);
        audit.user("LAUNDRY_PHOTO_DELETED", "attachment", photoId.toString(), reason,
                Map.of("orderId", orderId.toString(), "purpose", a.getPurpose(), "sha256", a.getSha256()), null);
        events.record(o.getId(), "LAUNDRY_PHOTO_DELETED", o.getStatus(), o.getStatus(),
                Map.of("photoId", photoId.toString(), "reason", reason));
    }

    /** Ghi tình trạng đồ lúc nhận (khách xem được); đổi nội dung thì báo khách. Bỏ trống = xóa ghi chú. */
    @Transactional
    public LaundryJob setCondition(UUID orderId, String rawNote) {
        return setCondition(orderId, rawNote, null);
    }

    /** {@code expectedVersion}: phiên bản đơn lúc mở ô ghi tình trạng; đơn đã đổi thì từ chối (UAT A7a). */
    @Transactional
    public LaundryJob setCondition(UUID orderId, String rawNote, Long expectedVersion) {
        Order o = laundryOrder(orderId);
        LaundryJob j = jobs.locked(orderId);
        LaundryService.ensureVersion(j, expectedVersion, "có thể người khác vừa ghi tình trạng đồ");
        if (!CONDITION_EDITABLE.contains(j.getStage())) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Chỉ ghi tình trạng đồ sau khi lấy đồ và trước khi khách nhận");
        }
        String note = rawNote == null || rawNote.isBlank() ? null : rawNote.strip();
        if (note != null && note.length() > 1000) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Ghi chú tình trạng tối đa 1000 ký tự");
        }
        if (java.util.Objects.equals(note, j.getConditionNote())) return j;
        String before = j.getConditionNote();
        j.setConditionNote(note);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("before", before);
        data.put("after", note);
        events.record(o.getId(), "LAUNDRY_CONDITION_NOTED", o.getStatus(), o.getStatus(), data);
        if (note != null) {
            Instant now = clock.instant();
            notifications.enqueue(Notification.Type.LAUNDRY_CONDITION_NOTED, o.getId(), o.getCustomerId(),
                    "Tình trạng đồ gửi giặt", "Đơn " + o.getCode() + ": " + note, null,
                    "laundry-condition:" + o.getId() + ":" + now.toEpochMilli());
        }
        return j;
    }

    @Transactional(readOnly = true)
    public List<Attachment> photos(UUID orderId) {
        List<Attachment> all = attachments.of(OWNER_TYPE, orderId);
        List<Attachment> result = new ArrayList<>();
        for (Attachment a : all) {
            if (PURPOSES.contains(a.getPurpose())) {
                result.add(a);
            }
        }
        return result;
    }

    /** Ảnh của đơn; khách chỉ xem đơn của mình ({@code customerId} khác null). */
    @Transactional(readOnly = true)
    public Attachment photoFor(UUID orderId, UUID photoId, UUID customerId) {
        Optional<Order> found = orders.findById(orderId);
        if (!found.isPresent() || found.get().getService() != Order.Service.LAUNDRY) {
            throw BusinessException.notFound("đơn giặt hộ");
        }
        Order o = found.get();
        if (customerId != null && !customerId.equals(o.getCustomerId())) throw BusinessException.notFound("đơn giặt hộ");
        return photo(orderId, photoId);
    }

    private Attachment photo(UUID orderId, UUID photoId) {
        Attachment a = attachments.get(photoId);
        if (!OWNER_TYPE.equals(a.getOwnerType()) || !orderId.equals(a.getOwnerId()) || !PURPOSES.contains(a.getPurpose())) {
            throw BusinessException.notFound("ảnh");
        }
        return a;
    }

    private Order laundryOrder(UUID orderId) {
        Optional<Order> found = orders.lock(orderId);
        if (!found.isPresent() || found.get().getService() != Order.Service.LAUNDRY) {
            throw BusinessException.notFound("đơn giặt hộ");
        }
        return found.get();
    }
}
