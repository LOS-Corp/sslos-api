package com.laundry.order;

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

import java.time.Instant;
import java.util.UUID;

/**
 * Mã giảm giá (bảng vouchers). Hiện chỉ có mã thưởng check-out: khách xác nhận ở kiosk đã lấy hết đồ, lồng máy sạch.
 * Mã không gắn người nhận ({@code customerId} / {@code phone} chỉ để khách xem lại và để tra cứu): ai có mã đều dùng
 * được một lần. Hết hạn tính theo {@code expiresAt}, không có trạng thái riêng. Mã in sẵn trên hoá đơn ở trạng thái
 * PENDING cho tới khi khách check-out.
 */
@Entity
@Table(name = "vouchers")
@Getter
@Setter
public class Voucher extends AssignedIdEntity<UUID> {

    /** PENDING: đã in trên hoá đơn, chờ khách check-out ở kiosk mới có hiệu lực. */
    public enum Status { PENDING, ISSUED, USED, REVOKED }

    public enum Source { CHECKOUT }

    @Id
    private UUID id = UUID.randomUUID();
    /** Dạng lưu: chữ hoa, không gạch (vd. SACH7K3Q9X); hiển thị {@link VoucherService#display}. */
    private String code;
    private long amount;
    @Enumerated(EnumType.STRING)
    private Status status = Status.ISSUED;
    @Enumerated(EnumType.STRING)
    private Source source = Source.CHECKOUT;
    private UUID sourceOrderId;
    private UUID customerId;
    private String phone;
    /** Lúc tạo mã (in trên hoá đơn, hoặc phát khi check-out). */
    private Instant issuedAt;
    /** Lúc mã có hiệu lực (khách check-out ở kiosk); null khi còn chờ hoặc bị thu hồi trước khi có hiệu lực. */
    private Instant activatedAt;
    /** Null khi còn PENDING: hạn tính từ lúc có hiệu lực. */
    private Instant expiresAt;
    private UUID usedOrderId;
    private Instant usedAt;
    private Instant revokedAt;
    private String revokeReason;
    @CreationTimestamp
    private Instant createdAt;
    @UpdateTimestamp
    private Instant updatedAt;
    @Version
    private long version;

    public boolean expired(Instant now) {
        return status == Status.ISSUED && !expiresAt.isAfter(now);
    }
}
