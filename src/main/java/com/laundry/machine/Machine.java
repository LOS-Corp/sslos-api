package com.laundry.machine;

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
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.UpdateTimestamp;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "machines")
@Getter
@Setter
public class Machine extends AssignedIdEntity<UUID> {

    public enum Type { WASHER, DRYER }

    /** Trạng thái do người đặt; trạng thái hiển thị suy ra thêm từ thiết bị và lượt đang mở. */
    public enum AdminStatus { ACTIVE, ERROR, MAINTENANCE, RETIRED }

    /** Bước lắp đặt (V4): gắn bo -> self-test -> đưa vào hoạt động; bảo trì quay lại bằng self-test. */
    public enum DeploymentStatus { UNASSIGNED, PROVISIONED, TESTING, TEST_FAILED, TEST_PASSED, ACTIVE, MAINTENANCE }

    @Id
    private UUID id = UUID.randomUUID();
    private String code;
    /** Tên khách thấy khi chọn máy; null = chưa đặt (hiện số hiệu). */
    private String displayName;
    @Enumerated(EnumType.STRING)
    private Type machineType;
    private BigDecimal capacityKg;
    private int cycleMinutes;
    /** null = chưa có giá, không bán (§4.1). */
    private Long priceVnd;
    /** Profile giá đang gắn; khi có thì priceVnd/cycleMinutes luôn bằng profile (V3). null = giá riêng của máy. */
    private UUID priceProfileId;
    private boolean autoDosing;
    @Enumerated(EnumType.STRING)
    private AdminStatus adminStatus = AdminStatus.ACTIVE;
    private String statusReason;
    private Instant statusChangedAt;
    private UUID statusChangedBy;
    private int displayOrder;
    @Enumerated(EnumType.STRING)
    private DeploymentStatus deploymentStatus = DeploymentStatus.UNASSIGNED;
    private UUID selfTestCommandId;
    private Instant selfTestRequestedAt;
    private Instant lastSelfTestAt;
    private Boolean lastSelfTestPassed;
    @JdbcTypeCode(SqlTypes.JSON)
    private String lastSelfTestDetail;
    private Instant maintenanceSince;
    private Instant commissionedAt;
    /**
     * Khách báo ở kiosk lồng còn đồ của khách trước: máy không nhận ai tới khi nhân viên cất đồ hoặc xác nhận lồng trống
     * ({@code DrumCheckService}). Null: không khóa.
     */
    private Instant drumItemsReportedAt;
    @CreationTimestamp
    private Instant createdAt;
    @UpdateTimestamp
    private Instant updatedAt;
    @Version
    private long version;

    /** Khách dùng được: đang dùng và đã đưa vào hoạt động (self-test đạt rồi xác nhận, V4). */
    public boolean inService() {
        return adminStatus == AdminStatus.ACTIVE && deploymentStatus == DeploymentStatus.ACTIVE;
    }

    /** Bán được: dùng được và có giá. */
    public boolean sellable() {
        return inService() && priceVnd != null;
    }

    /** Lồng còn đồ của khách trước, đang chờ nhân viên. */
    public boolean drumBlocked() {
        return drumItemsReportedAt != null;
    }

    /** Nhận được khách ngay lúc này: bán được và lồng không bị báo còn đồ. Lịch các ngày sau chỉ xét {@link #sellable}. */
    public boolean usableNow() {
        return sellable() && !drumBlocked();
    }

    /**
     * Bảo trì / lỗi / ngừng dùng: máy chỉ cho thuê lại sau khi self-test đạt và được đưa vào hoạt động lại.
     * Máy chưa từng đưa vào hoạt động (đang lắp đặt) giữ nguyên bước.
     */
    public void requireRetest(Instant now) {
        if (deploymentStatus != DeploymentStatus.ACTIVE && deploymentStatus != DeploymentStatus.TEST_PASSED) return;
        deploymentStatus = DeploymentStatus.MAINTENANCE;
        if (maintenanceSince == null) maintenanceSince = now;
    }

    /** Đổi bo khác: kết quả self-test của bo cũ bỏ đi, bo mới phải self-test (bấm tay) rồi được xác nhận lại. */
    public void deviceSwapped(Instant now) {
        if (deploymentStatus == DeploymentStatus.UNASSIGNED) return;
        boolean wasInService = commissionedAt != null || maintenanceSince != null;
        deploymentStatus = DeploymentStatus.PROVISIONED;
        clearSelfTest();
        if (wasInService && maintenanceSince == null) maintenanceSince = now;
    }

    /** Vừa gắn bo mới: bắt đầu lại từ self-test, kết quả cũ (của bo khác) bỏ đi. */
    public void provisioned() {
        deploymentStatus = DeploymentStatus.PROVISIONED;
        clearSelfTest();
        maintenanceSince = null;
        commissionedAt = null;
    }

    /** Gỡ / thu hồi bo: máy về chưa gán thiết bị. */
    public void unassigned() {
        deploymentStatus = DeploymentStatus.UNASSIGNED;
        clearSelfTest();
        maintenanceSince = null;
        commissionedAt = null;
    }

    private void clearSelfTest() {
        selfTestCommandId = null;
        selfTestRequestedAt = null;
        lastSelfTestAt = null;
        lastSelfTestPassed = null;
        lastSelfTestDetail = null;
    }
}
