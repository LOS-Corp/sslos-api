package com.laundry.assisted;

import com.laundry.common.AssignedIdEntity;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Đơn giặt hộ qua tủ locker (§4.2, §13): một dòng cho mỗi đơn {@code orders.service = LAUNDRY}, khóa chính = id đơn.
 * Khách gửi / nhận đồ bằng vé QR quét tại kiosk; nhân viên không nhận đồ trực tiếp từ khách.
 */
@Entity
@Table(name = "laundry_jobs")
@Getter
@Setter
public class LaundryJob extends AssignedIdEntity<UUID> {

    public enum Stage {
        /** Chờ khách bỏ đồ vào ngăn tủ. */
        AWAITING_DROP_OFF,
        /** Khách đã bỏ đồ và đóng cửa, chờ nhân viên lấy. */
        DROPPED_OFF,
        /** Nhân viên đã lấy đồ, đang kiểm và cân. */
        RECEIVED,
        /** Đã cân và báo giá cuối. */
        QUOTED,
        PROCESSING,
        /** Đồ sạch đã cất vào ngăn trả đồ. */
        READY,
        PICKED_UP,
        CANCELLED,
        /** Quá hạn lưu miễn phí, nhân viên đã chuyển đồ ra kho: ngăn nhả, phí dừng; chờ khách tới nhân viên nhận (UAT G35). */
        UNCLAIMED;

        public boolean terminal() {
            return this == PICKED_UP || this == CANCELLED;
        }
    }

    /** Bước đang làm trong giai đoạn {@link Stage#PROCESSING}. */
    /** Thứ tự các bước làm; IRONING (ủi) chỉ khi khách chọn ủi. */
    public enum Step { WASHING, DRYING, IRONING, FOLDING }

    @Id
    private UUID orderId;
    private boolean express;
    private boolean ironingRequested;
    private String customerNote;
    @Enumerated(EnumType.STRING)
    private Stage stage = Stage.AWAITING_DROP_OFF;
    @Enumerated(EnumType.STRING)
    private Step processingStep;
    private Instant dropOffDeadlineAt;
    private Instant droppedOffAt;
    private Instant receivedAt;
    private UUID receivedBy;
    /** Nhân viên nhận xử lý đơn (bước tiếp nhận). */
    private UUID acceptedBy;
    private Instant acceptedAt;
    private BigDecimal measuredWeightKg;
    private BigDecimal billableWeightKg;
    private long pricePerKg;
    /** % phụ phí giặt nhanh của đơn đặt trước khi đổi sang phụ phí cố định (đơn mới: 0). */
    private int expressSurchargePercent;
    /** Phụ phí giặt nhanh cố định chụp lúc đặt (0 nếu không giặt nhanh). */
    private long expressFeeAmount;
    private long minimumAmount;
    private Long quotedAmount;
    private Instant quotedAt;
    private UUID quotedBy;
    private Instant dueAt;
    private Instant readyAt;
    private Instant freeStorageUntil;
    private long storageFeeAmount;
    /** Phí lưu tủ mỗi ngày chụp lúc đặt: chủ đổi mức phí không ảnh hưởng đơn đã đặt (UAT G38). */
    private long storageFeePerDay;
    private Instant pickedUpAt;
    private Instant complaintDeadlineAt;
    private String staffNote;
    /** Tình trạng đồ lúc nhận (vết bẩn, hư hỏng có sẵn...), khách xem được. */
    private String conditionNote;
    @CreationTimestamp
    private Instant createdAt;
    @UpdateTimestamp
    private Instant updatedAt;
    @Version
    private long version;

    @Override
    public UUID getId() {
        return orderId;
    }

    /** Tiền dịch vụ khách phải trả: giá cuối (hoặc giá tối thiểu khi chưa cân) cộng phí lưu tủ. */
    public long amountDue() {
        return (quotedAmount != null ? quotedAmount : minimumAmount) + storageFeeAmount;
    }
}
