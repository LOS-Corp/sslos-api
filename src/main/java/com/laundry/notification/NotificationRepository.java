package com.laundry.notification;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface NotificationRepository extends JpaRepository<Notification, UUID> {

    @Query("select n from Notification n where n.userId = :userId"
            + " and n.channel = com.laundry.notification.Notification.Channel.IN_APP\n"
            + "  and n.status = com.laundry.notification.Notification.Status.SENT order by n.scheduledAt desc\n")
    Page<Notification> inbox(UUID userId, Pageable pageable);

    /** Như {@link #inbox} nhưng chỉ tin chưa đọc (bộ lọc "Chưa đọc" ở web quản lý). */
    @Query("select n from Notification n where n.userId = :userId and n.readAt is null"
            + " and n.channel = com.laundry.notification.Notification.Channel.IN_APP\n"
            + "  and n.status = com.laundry.notification.Notification.Status.SENT order by n.scheduledAt desc\n")
    Page<Notification> unreadInbox(UUID userId, Pageable pageable);

    @Query("select n from Notification n where n.status = com.laundry.notification.Notification.Status.PENDING\n"
            + "  and n.channel = :channel and n.scheduledAt <= :now order by n.scheduledAt limit 200\n")
    List<Notification> due(Notification.Channel channel, Instant now);

    @Query("select n.id from Notification n where n.status = com.laundry.notification.Notification.Status.PENDING\n"
            + "  and n.channel = :channel and n.scheduledAt <= :now order by n.scheduledAt limit 200\n")
    List<UUID> dueIds(Notification.Channel channel, Instant now);

    @Modifying
    @Query("update Notification n set n.status = com.laundry.notification.Notification.Status.CANCELLED\n"
            + "where n.orderId = :orderId and n.status = com.laundry.notification.Notification.Status.PENDING\n"
            + "  and n.type in :types\n")
    int cancelPending(UUID orderId, List<Notification.Type> types);

    /** Đã có tin vận hành loại này cho cùng sự việc (đầu khóa chống trùng) sau mốc {@code after}. */
    boolean existsByTypeAndDedupeKeyStartingWithAndScheduledAtAfter(Notification.Type type, String keyPrefix, Instant after);

    @Modifying
    @Query("update Notification n set n.readAt = :at where n.id = :id and n.userId = :userId and n.readAt is null")
    int markRead(UUID id, UUID userId, Instant at);

    /** Chỉ các tin đã hiện trong hộp (SENT) tới lúc {@code upTo}; nhắc lịch chưa gửi giữ nguyên chưa đọc. */
    @Modifying
    @Query("update Notification n set n.readAt = :at where n.userId = :userId and n.readAt is null"
            + " and n.channel = com.laundry.notification.Notification.Channel.IN_APP"
            + " and n.status = com.laundry.notification.Notification.Status.SENT and n.scheduledAt <= :upTo")
    int markAllRead(UUID userId, Instant upTo, Instant at);

    /** Số tin trong app chưa đọc: đã hiện (SENT) hoặc đã tới giờ, chỉ chờ lượt giao tiếp theo (PENDING). */
    @Query("select count(n) from Notification n where n.userId = :userId and n.readAt is null"
            + " and n.channel = com.laundry.notification.Notification.Channel.IN_APP"
            + " and (n.status = com.laundry.notification.Notification.Status.SENT"
            + "      or (n.status = com.laundry.notification.Notification.Status.PENDING and n.scheduledAt <= :now))")
    long unread(UUID userId, Instant now);
}
