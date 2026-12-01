package com.laundry.order;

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

/** Khách tự đổi máy cho một lượt chưa chạy (xem {@link MachineSwitchService}). */
@Entity
@Table(name = "machine_switches")
@Getter
@Setter
public class MachineSwitch extends AssignedIdEntity<UUID> {

    /** BROKEN: máy bị hư, đổi miễn phí. UPSIZE: muốn máy lớn hơn, trả phần chênh. */
    public enum Reason { BROKEN, UPSIZE }

    public enum Status { PENDING_PAYMENT, APPLIED, EXPIRED, FAILED }

    @Id
    private UUID id = UUID.randomUUID();
    private UUID orderId;
    private UUID orderLegId;
    @Enumerated(EnumType.STRING)
    private Reason reason;
    private UUID fromMachineId;
    private UUID toMachineId;
    private long priceDiff;
    @Enumerated(EnumType.STRING)
    private Status status = Status.APPLIED;
    private UUID paymentIntentId;
    private UUID kioskId;
    private UUID requestedBy;
    private String note;
    private Instant appliedAt;
    @CreationTimestamp
    private Instant createdAt;
    @UpdateTimestamp
    private Instant updatedAt;
}
