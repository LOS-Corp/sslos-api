package com.laundry.machine;

import java.util.UUID;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;

/**
 * Máy chuyển sang Lỗi / Bảo trì / Ngừng dùng / Mất kết nối (hoặc trở lại dùng được).
 * Module đặt lượt nghe sự kiện này để chuyển đơn sang máy khác, hoặc hủy lượt khi không có máy thay thế (§12, §16).
 */
@Getter
@EqualsAndHashCode
@ToString
public final class MachineAvailabilityChanged {
    private final UUID machineId;
    private final boolean available;
    private final String reason;

    public MachineAvailabilityChanged(UUID machineId, boolean available, String reason) {
        this.machineId = machineId;
        this.available = available;
        this.reason = reason;
    }
}
