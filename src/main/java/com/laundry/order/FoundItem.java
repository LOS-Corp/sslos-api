package com.laundry.order;

import com.laundry.common.AssignedIdEntity;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.Instant;
import java.util.UUID;

/**
 * Đồ bỏ quên (§10.2, bảng found_items): khách lượt trước để quên đồ trong lồng, nhân viên trực lấy ra, bỏ túi dán mã đơn,
 * cất kệ và ghi nhận ở đây. Chỉ nhân viên được đụng vào đồ. Ghi nhận ở đây cũng mở khóa máy mà khách báo còn đồ ({@link DrumCheckService}).
 */
@Entity
@Table(name = "found_items")
@Getter
@Setter
public class FoundItem extends AssignedIdEntity<UUID> {

    public enum Status { STORED, RETURNED, DISPOSED }

    public enum DisposalMethod { SOLD, DONATED, DISCARDED }

    /** Nhân viên đối chiếu người nhận bằng gì trước khi trả đồ (HT5-14). */
    public enum ReturnCheck {
        /** 4 số cuối điện thoại khách đọc. */
        PHONE,
        /** Mã đơn khách đưa. */
        ORDER_CODE,
        /** Khách đã tự mở ngăn tủ lấy, nhân viên xem ngăn thấy trống. */
        LOCKER_EMPTY
    }

    /** Loại đồ nhân viên chọn nhanh khi ghi nhận; mô tả được ghép từ các loại + số lượng + ghi chú. */
    public enum Category {
        CLOTHES("Quần áo"), TOWEL("Khăn"), UNDERWEAR("Đồ lót, tất"), BEDDING("Chăn, gối"), LAUNDRY_BAG("Túi giặt"),
        /** Ví, điện thoại, chìa khóa...: cất riêng, dễ tranh chấp nhất. */
        PERSONAL("Vật dụng cá nhân");

        public final String label;

        Category(String label) {
            this.label = label;
        }
    }

    @Id
    private UUID id = UUID.randomUUID();
    /** Đơn của khách để quên; null khi nhân viên không xác định được chủ đồ. */
    private UUID orderId;
    /** Máy lấy đồ ra; null khi tìm thấy ở chỗ khác trong cửa hàng ({@link #foundPlace}). */
    private UUID machineId;
    /** Chỗ tìm thấy khi không phải trong máy (vd. "Ngăn 3 của tủ T1", "Ghế chờ"); chỉ nhân viên thấy. */
    private String foundPlace;
    private String description;
    /** Có vật dụng cá nhân (ví, điện thoại, chìa khóa...): cất riêng, nhân viên thấy nổi bật (V26). */
    private boolean valuables;
    /** Chỗ cất (vd. "Kệ A, túi 3"). */
    private String storageLocation;
    /** Ngăn tủ giữ món này ({@link FoundItemLocker}); còn ở trong tủ khi phiếu giữ ngăn còn hiệu lực. Null = cất kệ. */
    private UUID lockerAssignmentId;
    /** Nhân viên bấm "Đã bỏ đồ": từ đây khách mở được ngăn ở kiosk. Null khi đang cất. */
    private Instant lockerStoredAt;
    /** Khách đã mở ngăn ở kiosk mà chưa xác nhận đã lấy. */
    private Instant customerOpenedAt;
    /** Nhân viên đã gọi khách vãng lai (không có tài khoản nên không nhận được thông báo). */
    private Instant calledAt;
    private UUID calledBy;
    @Enumerated(EnumType.STRING)
    private Status status = Status.STORED;
    private Instant foundAt;
    private UUID foundBy;
    /** Cửa hàng không tính phí giữ đồ: luôn bằng {@link #disposeAfter} (cột có từ V1). */
    private Instant freeUntil;
    /** Quá lúc này cửa hàng được thanh lý (store_settings.lost_item_dispose_days). */
    private Instant disposeAfter;
    /** Số thông báo đã gửi khách (lần báo đầu + các lần nhắc). */
    private int noticeCount;
    private Instant lastNoticeAt;
    /** Không dùng: cửa hàng không tính phí giữ đồ (cột có từ V1, luôn 0). */
    private long storageFeeAmount;
    private Instant returnedAt;
    private UUID returnedBy;
    @Enumerated(EnumType.STRING)
    private ReturnCheck returnCheck;
    private Instant disposedAt;
    @Enumerated(EnumType.STRING)
    private DisposalMethod disposalMethod;
    private String note;
    @CreationTimestamp
    private Instant createdAt;
    @UpdateTimestamp
    private Instant updatedAt;
}
