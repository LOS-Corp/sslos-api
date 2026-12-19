package com.laundry.notification;

import com.laundry.common.PageResponse;
import com.laundry.security.Actor;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Page;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

@RestController
@RequiredArgsConstructor
@Tag(name = "Thông báo của tôi")
public class NotificationController {

    private final NotificationService service;

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class NotificationView {
        private final UUID id;
        private final Notification.Type type;
        private final UUID orderId;
        private final String payload;
        private final Instant at;
        private final Instant readAt;

        public NotificationView(UUID id, Notification.Type type, UUID orderId, String payload, Instant at, Instant readAt) {
            this.id = id;
            this.type = type;
            this.orderId = orderId;
            this.payload = payload;
            this.at = at;
            this.readAt = readAt;
        }

        static NotificationView of(Notification n) {
            return new NotificationView(n.getId(), n.getType(), n.getOrderId(), n.getPayload(), n.getScheduledAt(),
                    n.getReadAt());
        }
    }

    @GetMapping("/api/notifications")
    public PageResponse<NotificationView> inbox(@RequestParam(defaultValue = "0") int page,
                                                @RequestParam(defaultValue = "30") int size,
                                                @RequestParam(defaultValue = "false") boolean unread) {
        Page<Notification> notifications = service.inbox(Actor.userId(), page, size, unread);
        return PageResponse.of(notifications, new Function<Notification, NotificationView>() {
            @Override
            public NotificationView apply(Notification n) {
                return NotificationView.of(n);
            }
        });
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class UnreadCount {
        private final long count;

        public UnreadCount(long count) {
            this.count = count;
        }
    }

    @GetMapping("/api/notifications/unread-count")
    @Operation(summary = "Số tin trong app chưa đọc của tài khoản đang đăng nhập (chuông ở web quản lý)")
    public UnreadCount unreadCount() {
        return new UnreadCount(service.unreadCount(Actor.userId()));
    }

    @PostMapping("/api/notifications/{id}/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void read(@PathVariable UUID id) {
        service.markRead(id, Actor.userId());
    }

    @PostMapping("/api/notifications/read-all")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Khách mở hộp thông báo: mọi tin tới lúc upTo (giờ của tin mới nhất đang hiện) là đã đọc")
    public void readAll(@RequestParam Instant upTo) {
        service.markAllRead(Actor.userId(), upTo);
    }

    @Component
    @ConditionalOnProperty(prefix = "app.jobs", name = "enabled", havingValue = "true", matchIfMissing = true)
    @RequiredArgsConstructor
    @Slf4j
    public static class DeliveryJob {
        private final NotificationService service;
        /** Luồng riêng cho email: các việc định kỳ dùng chung một luồng, không được đứng chờ máy chủ thư. */
        private final ExecutorService mailer = Executors.newSingleThreadExecutor(
                Thread.ofPlatform().daemon().name("mailer").factory());
        private final AtomicBoolean mailing = new AtomicBoolean();

        @Scheduled(fixedDelay = 15_000)
        public void deliver() {
            service.deliverInApp();
            if (mailing.compareAndSet(false, true)) mailer.execute(this::deliverEmails);
        }

        void deliverEmails() {
            try {
                for (UUID id : service.dueEmails()) {
                    try {
                        service.deliverEmail(id);
                    } catch (RuntimeException e) {
                        log.warn("Cannot deliver email notification {}: {}", id, e.getMessage());
                    }
                }
            } catch (RuntimeException e) {
                log.warn("Cannot read due emails: {}", e.getMessage());
            } finally {
                mailing.set(false);
            }
        }
    }
}
