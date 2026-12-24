package com.laundry.order;

import com.laundry.common.AssignedIdEntity;
import com.laundry.machine.Machine;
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

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Chặng dùng máy: WASH/DRY có 1 chặng, WASH_DRY có 2 (1 = giặt, 2 = sấy). Giá chặng = giá máy lúc đặt. */
@Entity
@Table(name = "order_legs")
@Getter
@Setter
public class OrderLeg extends AssignedIdEntity<UUID> {

    public enum Status { SCHEDULED, ACTIVATED, RUNNING, AWAITING_UNLOAD, DONE, CANCELLED, INTERRUPTED }

    @Id
    private UUID id = UUID.randomUUID();
    private UUID orderId;
    private int legNo;
    @Enumerated(EnumType.STRING)
    private Machine.Type machineType;
    private UUID machineId;
    private UUID reservationId;
    private long priceAmount;
    private int cycleMinutes;
    private BigDecimal capacityKg;
    @Enumerated(EnumType.STRING)
    private Status status = Status.SCHEDULED;
    private Instant plannedStartAt;
    /** Mốc chót được kích hoạt / bấm START: T + ân hạn (chặng 1), hoặc lúc giặt xong + chuyển đồ (chặng sấy). */
    private Instant startDeadlineAt;
    private Instant activatedAt;
    private Instant activationExpiresAt;
    private int activationCount;
    private Instant startedAt;
    private Instant expectedEndAt;
    private Instant finishedAt;
    private Instant doneAt;
    /**
     * Hết giờ lấy đồ mà khách không xác nhận lồng trống: nhân viên cần xem lồng trước lúc này (cuối phần dọn máy).
     * Null: không cần (khách check-out / "Đã lấy hết đồ").
     */
    private Instant drumCheckDueAt;
    /** Nhân viên đã xem lồng (lồng trống, hoặc đã cất đồ bỏ quên). */
    private Instant drumCheckedAt;
    private int extraMinutes;
    private boolean stoppedByCustomer;
    private String interruptionReason;
    @CreationTimestamp
    private Instant createdAt;
    @UpdateTimestamp
    private Instant updatedAt;
    @Version
    private long version;

    /** Máy không hỏng, chỉ tắt giữa chừng: chạy lại được trên chính máy đó (UAT G4). Web khách và kiosk so đúng câu này. */
    public static final String RESTARTED = "Máy mất điện hoặc khởi động lại giữa chừng";

    /** Lượt sấy khách tự bỏ (HT3-03), ghi ở {@code interruptionReason} để phân biệt với lượt hủy vì máy hỏng / quá giờ chuyển đồ. */
    public static final String SKIPPED = "Khách không sấy nữa";

    /** Lượt sấy của giặt + sấy bị hủy vì khách không bấm START kịp hạn chuyển đồ (L4-06). */
    public static final String LATE_TRANSFER = "Quá giờ bấm START máy sấy";
    /** Quá giờ chuyển đồ, nhân viên đã cất đồ ở máy giặt nên lượt sấy bị hủy (HT5-02). */
    public static final String WASH_STORED = "Quá giờ chuyển đồ, nhân viên đã cất đồ ở máy giặt";
    /** Lượt sấy bị hủy vì máy sấy của cửa hàng không dùng được; lý do cụ thể nằm ở lịch sử đơn. */
    public static final String DRYER_STORE_FAULT = "Máy sấy gặp sự cố phía cửa hàng";

    /** Khách đã bấm "Không sấy nữa" cho lượt này. */
    public boolean skipped() {
        return status == Status.CANCELLED && SKIPPED.equals(interruptionReason);
    }

    /** Lượt bị gián đoạn chạy lại được trên chính máy đang gán: máy chỉ bị tắt, hoặc khách mới lỡ bấm START ở đó. */
    public boolean canRerunOnSameMachine() {
        return startedAt == null || RESTARTED.equals(interruptionReason);
    }

    /** Chạy lại: bỏ dấu của lần chạy trước (kể cả nhắc xem lồng, khách mang đồ theo). */
    public void clearLastRun() {
        startedAt = null;
        finishedAt = null;
        doneAt = null;
        drumCheckDueAt = null;
        drumCheckedAt = null;
    }

    /** Khách có thể còn để đồ trong máy: nhân viên xem lồng ngay. */
    public void needDrumCheck(Instant now) {
        doneAt = now;
        drumCheckDueAt = now;
        drumCheckedAt = null;
    }

    /**
     * Lượt đang chờ START lại sau khi máy hỏng giữa chừng: lý do gián đoạn được giữ khi chạy lại. Khách đã đến và lỗi từ
     * phía cửa hàng, nên lỡ hạn START thì chọn lại, không bị tính "không đến".
     */
    public boolean awaitingRerun() {
        return notStarted() && interruptionReason != null;
    }

    /**
     * Máy đã mở cho khách rồi khóa lại vì hết giờ bấm START: lượt vẫn được giữ, khách quét lại vé để mở lại trước hạn START
     * (HT3-06, L5-17). Mốc hết giờ mở máy được giữ tới lần mở sau; đổi sang máy khác thì mốc bị xóa. Lượt sấy của giặt + sấy tự
     * mở lại, không theo cách này.
     */
    public boolean relocked(Order.Service service) {
        return status == Status.SCHEDULED && activationExpiresAt != null && interruptionReason == null
                && !(service == Order.Service.WASH_DRY && legNo == 2);
    }

    public boolean notStarted() {
        return status == Status.SCHEDULED || status == Status.ACTIVATED;
    }

    public boolean isOpen() {
        return status == Status.SCHEDULED || status == Status.ACTIVATED || status == Status.RUNNING
                || status == Status.AWAITING_UNLOAD;
    }
}
