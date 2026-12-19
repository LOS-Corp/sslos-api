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

import java.time.Instant;
import java.util.UUID;

/**
 * Một lần giữ ngăn tủ cho đơn giặt hộ, kèm vé QR của lần đó: DROP_OFF = vé gửi đồ, PICK_UP = vé nhận đồ. FOUND_ITEM = ngăn
 * giữ đồ khách để quên trong máy ({@code order.FoundItemLocker}); đơn là đơn giặt / sấy thường, khách mở bằng vé check-in.
 * Vé quét được nhiều lần trong hạn; hết hiệu lực khi đã dùng xong hoặc bị nhả ({@code active = false}).
 * Vé gửi / nhận đồ còn có mã mở tủ 6 số dùng song song QR ({@code otpHash}, xem {@link com.laundry.order.QrCodes#lockerOtp}).
 */
@Entity
@Table(name = "locker_assignments")
@Getter
@Setter
public class LockerAssignment extends AssignedIdEntity<UUID> {

    public enum Purpose { DROP_OFF, PICK_UP, FOUND_ITEM }

    @Id
    private UUID id = UUID.randomUUID();
    private UUID compartmentId;
    private UUID orderId;
    @Enumerated(EnumType.STRING)
    private Purpose purpose;
    private String ticketTokenHash;
    /** HMAC của mã mở tủ 6 số; null với vé đồ bỏ quên. Mã chỉ mở được khi vé còn hiệu lực, như QR. */
    private String otpHash;
    private Instant validFrom;
    private Instant validUntil;
    private Instant startsAt;
    private Instant endsAt;
    private boolean active = true;
    private int openCount;
    private Instant lastOpenedAt;
    private Instant lastClosedAt;
    private Instant usedAt;
    @CreationTimestamp
    private Instant createdAt;
    private Instant releasedAt;

    public boolean validAt(Instant t) {
        return active && !t.isBefore(validFrom) && (validUntil == null || !t.isAfter(validUntil));
    }
}
