package com.laundry.assisted;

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
 * Bảng giá giặt hộ theo nhóm đồ: PER_KG (theo kg, mỗi nhóm một giá), SPECIAL_ITEM (theo chiếc), PER_SET (theo bộ),
 * IRONING (ủi theo món). Một nhóm theo kg là giá cơ bản ({@code base}): tính khoản trả trước lúc đặt.
 */
@Entity
@Table(name = "laundry_price_items")
@Getter
@Setter
public class LaundryPriceItem extends AssignedIdEntity<UUID> {

    public enum Category { PER_KG, SPECIAL_ITEM, PER_SET, IRONING }

    @Id
    private UUID id = UUID.randomUUID();
    private String code;
    private String name;
    @Enumerated(EnumType.STRING)
    private Category category;
    private long unitPrice;
    private boolean active = true;
    private int displayOrder;
    /** Giá cơ bản (chỉ nhóm theo kg, tối đa một mục). */
    private boolean base;
    @CreationTimestamp
    private Instant createdAt;
    @UpdateTimestamp
    private Instant updatedAt;
}
