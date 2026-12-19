package com.laundry.machine;

import com.laundry.common.AssignedIdEntity;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.Instant;
import java.time.LocalTime;
import java.util.UUID;

/** P4: khung giờ của profile giá. Lượt bắt đầu trong khung có giá = giá profile × percent / 100 (xem {@link TimePricing}). */
@Entity
@Table(name = "price_profile_slots")
@Getter
@Setter
public class PriceProfileSlot extends AssignedIdEntity<UUID> {
    @Id
    private UUID id = UUID.randomUUID();
    private UUID profileId;
    /** ISO: 1 = thứ Hai … 7 = Chủ nhật; null = mọi ngày. */
    private Short dayOfWeek;
    private LocalTime startsAt;
    private LocalTime endsAt;
    private short percent;
    private String label;
    private int displayOrder;
    @CreationTimestamp
    private Instant createdAt;
    @UpdateTimestamp
    private Instant updatedAt;

    TimePricing.Slot toSlot() {
        return new TimePricing.Slot(dayOfWeek == null ? null : dayOfWeek.intValue(), startsAt, endsAt, percent, label);
    }
}
