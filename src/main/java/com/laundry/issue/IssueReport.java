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
 * Ticket hỗ trợ (bảng issue_reports): khách báo lỗi máy / sự cố dịch vụ, hoặc nhân viên / chủ cửa hàng báo máy lỗi về cửa
 * hàng và gửi yêu cầu khác lên Quản trị viên. Danh mục quyết định nơi nhận ({@link #routeFor}); Quản trị viên xem và xử lý được mọi ticket.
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

    /** Việc của Quản trị viên khi khách gửi: ứng dụng / web và tài khoản. Mọi việc khác cửa hàng xử lý được tại chỗ (DX 14). */
    static final Set<Category> ADMIN_CATEGORIES = Set.of(Category.APP, Category.ACCOUNT);

    /**
     * Ticket của khách mà nhân viên được thấy, nhận việc và ghi chú: máy, tủ, kiosk. Hoàn tiền, thanh toán, giặt hộ, góp ý
     * dịch vụ / nhân viên và "khác" chỉ Chủ cửa hàng thấy (DX 14).
     */
    static final Set<Category> STAFF_CATEGORIES = Set.of(Category.MACHINE_ERROR, Category.LOCKER, Category.DEVICE);

    /**
     * Nơi nhận khi gửi. Của khách: ứng dụng và tài khoản tới Quản trị viên, mọi việc khác tới cửa hàng. Của nhân viên / chủ
     * cửa hàng: máy giặt / máy sấy lỗi tới cửa hàng (chủ cửa hàng xem, tạm khóa máy, gọi thợ; UAT ADM-14), các loại khác lên
     * Quản trị viên. Sau khi gửi, Quản trị viên và chủ cửa hàng chuyển được ticket cho nhau ({@code IssueWorkflow.forward}).
     */
    public static Target routeFor(Category category, ReporterRole reporter) {
        if (reporter != ReporterRole.CUSTOMER) return category == Category.MACHINE_ERROR ? Target.STORE : Target.ADMIN;
        return ADMIN_CATEGORIES.contains(category) ? Target.ADMIN : Target.STORE;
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
    /** Số tiền đề nghị hoàn; khác null khi và chỉ khi phiếu Hoàn tiền này do hệ thống tự tạo ({@link RefundTickets}, V55). */
    private Long suggestedAmount;
    /** Tài khoản nhận tiền khách kiosk tự điền cho phiếu hệ thống tạo; bốn cột cùng trống hoặc cùng có (trừ tên ngân hàng). */
    private String payoutBankBin;
    private String payoutBankName;
    private String payoutAccountNumber;
    private String payoutAccountName;
    private Instant payoutUpdatedAt;
    @CreationTimestamp
    private Instant createdAt;
    @UpdateTimestamp
    private Instant updatedAt;
    @Version
    private long version;

    /** Phiếu do hệ thống tạo khi đơn mất vì lỗi cửa hàng, không phải khách gửi. */
    public boolean automatic() {
        return suggestedAmount != null;
    }
}
