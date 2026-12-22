package com.laundry.system;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;

/**
 * TK-29: dọn dữ liệu kỹ thuật cũ mỗi đêm. Chính sách lưu trữ:
 * <ul>
 *   <li>{@code login_events} (lịch sử đăng nhập): xóa dòng quá 180 ngày. Trigger của bảng (V53) từ chối xóa dòng mới hơn và mọi
 *       lệnh sửa. Mốc tính bằng {@code now()} của DB, cùng biểu thức với trigger, chứ không bằng đồng hồ ứng dụng: lệch
 *       vài giây là trigger từ chối cả câu lệnh. Đổi số ngày thì phải đổi cả trigger.</li>
 *   <li>{@code refresh_tokens} (phiên đăng nhập): xóa khi đã thu hồi hoặc hết hạn quá {@link #SESSION_DAYS} ngày. Token sống
 *       7 ngày nên lúc bị xóa đã hết hạn từ lâu: gửi lại vẫn bị từ chối. Phát hiện dùng lại token cũ (thu hồi cả chuỗi)
 *       giữ nguyên trong {@link #SESSION_DAYS} ngày đó.</li>
 *   <li>{@code notifications}: xóa tin đã gửi / lỗi / đã hủy quá {@link #NOTIFICATION_DAYS} ngày, trong app và email. Tin chờ
 *       gửi không xóa; tin của đơn còn mở cũng giữ, để khóa chống trùng còn đó và job đơn không gửi lại. Đã đọc hay chưa
 *       nằm ngay trong dòng, không bảng nào trỏ tới.</li>
 *   <li>Nhật ký bo mạch: 30 ngày, xem {@code DeviceHousekeepingJob}.</li>
 * </ul>
 * Không bao giờ dọn: đơn và sự kiện đơn, thanh toán, ví, nhật ký thao tác (audit).
 */
@Component
@ConditionalOnProperty(prefix = "app.jobs", name = "enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class DataRetentionJob {

    static final int SESSION_DAYS = 30;
    static final int NOTIFICATION_DAYS = 90;

    private final JdbcTemplate jdbc;
    private final Clock clock;

    /** 03:45 mỗi đêm, sau đối soát ví (02:15) và dọn nhật ký bo (03:30). Mỗi bảng một câu lệnh riêng: bảng này lỗi, bảng kia vẫn dọn. */
    @Scheduled(cron = "0 45 3 * * *", zone = "Asia/Ho_Chi_Minh")
    public void run() {
        purge("login_events", this::purgeLoginEvents);
        purge("refresh_tokens", this::purgeSessions);
        purge("notifications", this::purgeNotifications);
    }

    private static void purge(String table, java.util.function.IntSupplier work) {
        try {
            log.info("[JOB retention] {}: {} row(s) deleted", table, work.getAsInt());
        } catch (RuntimeException e) {
            log.warn("[JOB retention] {} failed: {}", table, e.getMessage());
        }
    }

    int purgeLoginEvents() {
        return jdbc.update("delete from login_events where occurred_at < now() - interval '180 days'");
    }

    /**
     * {@code replaced_by} trỏ sang token kế tiếp cùng chuỗi: token kế tiếp luôn bị thu hồi / hết hạn sau token cũ, nên nó đủ
     * tuổi xóa thì token cũ cũng bị xóa trong cùng câu lệnh, không vướng khóa ngoại.
     */
    int purgeSessions() {
        Timestamp before = daysAgo(SESSION_DAYS);
        return jdbc.update("delete from refresh_tokens where revoked_at < ? or expires_at < ?", before, before);
    }

    int purgeNotifications() {
        return jdbc.update("delete from notifications n where n.status in ('SENT', 'FAILED', 'CANCELLED') and n.scheduled_at < ?\n"
                + "  and not exists (select 1 from orders o where o.id = n.order_id and o.status in ('HOLD', 'CONFIRMED', 'IN_PROGRESS'))",
                daysAgo(NOTIFICATION_DAYS));
    }

    private Timestamp daysAgo(int days) {
        return Timestamp.from(clock.instant().minus(Duration.ofDays(days)));
    }
}
