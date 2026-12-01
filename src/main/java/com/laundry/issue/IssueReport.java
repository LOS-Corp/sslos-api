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
import java.util.Set;
import java.util.UUID;

/**
 * Ticket hỗ trợ (bảng issue_reports): khách báo lỗi máy / sự cố dịch vụ, hoặc nhân viên / chủ cửa hàng gửi yêu cầu lên
 * Quản trị viên. Danh mục quyết định nơi nhận ({@link #routeFor}); Quản trị viên xem và xử lý được mọi ticket.
 */
@Entity
@Table(name = "issue_reports")
@Getter
@Setter
public class IssueReport extends AssignedIdEntity<UUID> {

    public enum Category { MACHINE_ERROR, PAYMENT, LOCKER, LAUNDRY, SERVICE, OTHER, APP, ACCOUNT, DEVICE, REFUND }

    public enum Status {
        OPEN, IN_PROGRESS, RESOLVED, REJECTED;

        public boolean closed() {
            return this == RESOLVED || this == REJECTED;
        }
    }

    /** Ai gửi ticket. */
    public enum ReporterRole { CUSTOMER, STAFF, OWNER }

    /** Nơi nhận: cửa hàng (nhân viên, chủ cửa hàng) hay quản trị hệ thống. */
    public enum Target { STORE, ADMIN }

    /** Việc của chủ cửa hàng: yêu cầu hoàn tiền, đồ giặt hộ (thiếu / hỏng), dịch vụ / nhân viên. */
    static final Set<Category> STORE_CATEGORIES = Set.of(Category.REFUND, Category.LAUNDRY, Category.SERVICE);

    /**
     * Nơi nhận: ticket của nhân viên / chủ cửa hàng luôn lên Quản trị viên. Của khách: yêu cầu hoàn tiền, đồ giặt hộ, dịch
     * vụ tới chủ cửa hàng; mọi vấn đề kỹ thuật (máy, thanh toán, tủ, ứng dụng, tài khoản, thiết bị) và "khác" tới Quản trị
     * viên.
     */
    public static Target routeFor(Category category, ReporterRole reporter) {
        if (reporter != ReporterRole.CUSTOMER) return Target.ADMIN;
        return STORE_CATEGORIES.contains(category) ? Target.STORE : Target.ADMIN;
    }

    @Id
    private UUID id = UUID.randomUUID();
    /** Người dùng gửi; null khi khách gửi tại kiosk (khi đó có {@link #kioskId}). */
    private UUID reporterId;
    /** Kiosk nơi khách gửi ticket (không cần tài khoản). */
    private UUID kioskId;
    /** Số điện thoại khách để lại khi gửi tại kiosk (không bắt buộc). */
    private String contactPhone;
    @Enumerated(EnumType.STRING)
    private ReporterRole reporterRole = ReporterRole.CUSTOMER;
    @Enumerated(EnumType.STRING)
    private Target target = Target.STORE;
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
