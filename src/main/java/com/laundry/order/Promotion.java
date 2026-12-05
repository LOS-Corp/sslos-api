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
 * Mã khuyến mãi chủ cửa hàng tạo (bảng promotions, V32): dùng được nhiều lượt trong khoảng thời gian, giảm theo số tiền
 * hoặc theo %. Khác mã thưởng check-out ({@link Voucher}) là mã một lần do kiosk phát.
 */
@Entity
@Table(name = "promotions")
@Getter
@Setter
public class Promotion extends AssignedIdEntity<UUID> {

    /** AMOUNT: giảm {@code amountVnd}; PERCENT: giảm {@code percent}% tổng đơn, tối đa {@code maxDiscountVnd} nếu có. */
    public enum DiscountType { AMOUNT, PERCENT }

    @Id
    private UUID id = UUID.randomUUID();
    /** Dạng lưu: chữ hoa, chỉ chữ và số (vd. KHAITRUONG). */
    private String code;
    private String name;
    @Enumerated(EnumType.STRING)
    private DiscountType discountType;
    private Long amountVnd;
    private Integer percent;
    private Long maxDiscountVnd;
    private long minOrderVnd;
    /** Hiệu lực từ {@code startsAt} (đầu ngày bắt đầu) tới trước {@code endsAt} (hết ngày kết thúc), giờ cửa hàng. */
    private Instant startsAt;
    private Instant endsAt;
    /** Tổng số lượt; null = không giới hạn. */
    private Integer maxUses;
    private int perCustomerLimit = 1;
    private boolean active = true;
    private UUID createdBy;
    @CreationTimestamp
    private Instant createdAt;
    @UpdateTimestamp
    private Instant updatedAt;
    @Version
    private long version;
}
