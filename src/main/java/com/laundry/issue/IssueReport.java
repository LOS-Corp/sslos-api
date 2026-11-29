package com.laundry.issue;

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

/** Khách báo lỗi máy / sự cố dịch vụ; nhân viên tiếp nhận, xử lý và trả lời. */
@Entity
@Table(name = "issue_reports")
@Getter
@Setter
public class IssueReport extends AssignedIdEntity<UUID> {

    public enum Category { MACHINE_ERROR, PAYMENT, LOCKER, LAUNDRY, SERVICE, OTHER }

    public enum Status {
        OPEN, IN_PROGRESS, RESOLVED, REJECTED;

        public boolean closed() {
            return this == RESOLVED || this == REJECTED;
        }
    }

    @Id
    private UUID id = UUID.randomUUID();
    private UUID reporterId;
    @Enumerated(EnumType.STRING)
    private Category category;
    private UUID machineId;
    private UUID orderId;
    private String description;
    @Enumerated(EnumType.STRING)
    private Status status = Status.OPEN;
    private String response;
    private UUID handledBy;
    private Instant resolvedAt;
    @CreationTimestamp
    private Instant createdAt;
    @UpdateTimestamp
    private Instant updatedAt;
    @Version
    private long version;
}
