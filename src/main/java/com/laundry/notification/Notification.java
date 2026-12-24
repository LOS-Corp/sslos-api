package com.laundry.notification;

import com.laundry.common.AssignedIdEntity;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "notifications")
@Getter
@Setter
public class Notification extends AssignedIdEntity<UUID> {

    public enum Type {
        ORDER_CONFIRMED, PAYMENT_RECEIVED, REMIND_BEFORE_START, REMIND_AT_START, GRACE_ENDING, MACHINE_REASSIGNED,
        CYCLE_ENDING, CYCLE_DONE, UNLOAD_OVERDUE, ORDER_CANCELLED, LAUNDRY_QUOTED, LAUNDRY_READY,
        FOUND_ITEM_NOTICE, WITHDRAWAL_UPDATED, LAUNDRY_DROPPED_OFF, ISSUE_UPDATED,
        LAUNDRY_CONDITION_NOTED, UNLOAD_ENDING, VOUCHER_ISSUED,
        /** Tiền chuyển khoản về nhưng không ghi nhận cho đơn (REJECTED): khách yêu cầu cửa hàng chuyển trả. */
        PAYMENT_NOT_RECORDED,
        // Tin cho nhân viên / chủ cửa hàng / quản trị viên (V46): chỉ trong app, payload có thêm link và severity.
        MACHINE_FAULT, BOARD_OFFLINE, CUSTOMER_ISSUE_NEW, PAYMENT_REJECTED_STORE, WITHDRAWAL_REQUESTED,
        MAINTENANCE_DUE, MACHINE_LOCKED_BY_STAFF, LOCKER_OVERDUE_STORE, TICKET_FORWARDED, LAUNDRY_ORDER_NEW,
        /** Cửa hàng cộng tiền hoàn / bồi thường vào ví khách từ phiếu báo lỗi (V51); app khách mở trang Ví. */
        COMPENSATION_CREDITED,
        /** Cửa ngăn tủ mở quá lâu (V52): nhân viên ra đóng cửa. */
        LOCKER_DOOR_OPEN,
        /** Kiosk khóa nhập mã mở tủ vì sai nhiều lần (V56). */
        KIOSK_CODE_LOCKED,
        /** Khách báo lồng máy còn đồ của khách trước, máy khóa chờ nhân viên (V56). */
        DRUM_ITEMS_REPORTED,
        /** Khách đã bỏ đồ giặt hộ vào tủ, nhân viên ra lấy (V57). */
        LAUNDRY_IN_LOCKER_STORE,
        /** Đồ giặt hộ vừa được lấy khỏi tủ, báo chủ đơn (V57). */
        LAUNDRY_PICKED_UP
    }

    /**
     * IN_APP: hộp thông báo trong app / web khách; trên điện thoại Android, dịch vụ nền của app khách đọc hộp này và đơn
     * đang chạy rồi đưa ra khay thông báo khi khách rời app (sslos-mobile {@code OrderAlertsWatcher}), nên không cần kênh
     * đẩy riêng. EMAIL: gửi qua SMTP tới email tài khoản. PUSH: giá trị dành sẵn trong CHECK của bảng (V1) cho FCM về
     * sau; hệ thống không tạo dòng PUSH và không có job gửi.
     */
    public enum Channel { IN_APP, PUSH, EMAIL }

    public enum Status { PENDING, SENT, FAILED, CANCELLED }

    @Id
    private UUID id = UUID.randomUUID();
    private UUID userId;
    private UUID orderId;
    @Enumerated(EnumType.STRING)
    private Type type;
    @Enumerated(EnumType.STRING)
    private Channel channel;
    @JdbcTypeCode(SqlTypes.JSON)
    private String payload;
    private Instant scheduledAt;
    @Enumerated(EnumType.STRING)
    private Status status = Status.PENDING;
    private int attempts;
    private Instant sentAt;
    private Instant readAt;
    private String lastError;
    private String dedupeKey;
    @CreationTimestamp
    private Instant createdAt;
}
