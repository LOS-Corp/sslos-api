package com.laundry.locker;

import com.laundry.common.AssignedIdEntity;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import org.hibernate.annotations.DynamicUpdate;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "locker_compartments")
@DynamicUpdate // bo ghi trạng thái cửa liên tục: chỉ ghi cột đổi, không đè admin_status nhân viên vừa đặt
@Getter
@Setter
public class LockerCompartment extends AssignedIdEntity<UUID> {
    @Id
    private UUID id = UUID.randomUUID();
    private UUID lockerId;
    private int compartmentNo;
    /** ACTIVE, OUT_OF_SERVICE */
    private String adminStatus = "ACTIVE";
    private Boolean doorClosed;
    private Boolean unlocked;
    private Instant stateUpdatedAt;
    /** Lần đầu công tắc cửa báo đóng: từ đó trạng thái cửa của ngăn này mới đáng tin để chặn xác nhận ở kiosk. */
    private Instant doorSeenClosedAt;
}
