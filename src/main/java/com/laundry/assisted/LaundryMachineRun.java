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

import java.time.Instant;
import java.util.UUID;

/**
 * Một lần chạy máy giặt / máy sấy thật cho đơn giặt hộ. Nhân viên chọn máy, hệ thống giữ máy và gửi AUTHORIZE_START
 * ({@code authorizationId} = commandId); nhân viên bấm START trên máy, bo báo STARTED rồi xong / lỗi.
 * {@code id} được gửi xuống bo làm {@code runId}.
 */
@Entity
@Table(name = "laundry_machine_runs")
@Getter
@Setter
public class LaundryMachineRun extends AssignedIdEntity<UUID> {

    public enum Status {
        /** Đã mở quyền chạy, chờ bấm START trên máy. */
        AUTHORIZED,
        RUNNING,
        DONE,
        /** Máy từ chối / báo lỗi / hết thời gian bấm START. */
        FAILED,
        CANCELLED;

        public boolean open() {
            return this == AUTHORIZED || this == RUNNING;
        }
    }

    @Id
    private UUID id = UUID.randomUUID();
    private UUID orderId;
    @Enumerated(EnumType.STRING)
    private LaundryJob.Step step;
    private UUID machineId;
    private UUID reservationId;
    private UUID authorizationId;
    @Enumerated(EnumType.STRING)
    private Status status = Status.AUTHORIZED;
    private int cycleMinutes;
    private Instant authorizedUntil;
    private Instant startedAt;
    private Instant expectedEndAt;
    private Instant finishedAt;
    private String failureReason;
    private UUID createdBy;
    @CreationTimestamp
    private Instant createdAt;
    @UpdateTimestamp
    private Instant updatedAt;
    @Version
    private long version;
}
