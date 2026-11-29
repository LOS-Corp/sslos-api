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

/** Bảng giá giặt hộ: PER_KG (đúng một dòng đang dùng), SPECIAL_ITEM (chăn, mền... theo món), IRONING (ủi theo món). */
@Entity
@Table(name = "laundry_price_items")
@Getter
@Setter
public class LaundryPriceItem extends AssignedIdEntity<UUID> {

    public enum Category { PER_KG, SPECIAL_ITEM, IRONING }

    @Id
    private UUID id = UUID.randomUUID();
    private String code;
    private String name;
    @Enumerated(EnumType.STRING)
    private Category category;
    private long unitPrice;
    private boolean active = true;
    private int displayOrder;
    @CreationTimestamp
    private Instant createdAt;
    @UpdateTimestamp
    private Instant updatedAt;
}
