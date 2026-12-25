package com.laundry.audit;

import com.laundry.common.PageResponse;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.store.StoreService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.data.domain.Page;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

@RestController
@RequiredArgsConstructor
@Tag(name = "Nhật ký thao tác")
public class AuditController {

    private final AuditService service;
    private final AuditNames names;
    private final StoreService store;

    /**
     * actorName: tên tài khoản (hoặc kiosk) đã làm; entityLabel: tên dễ đọc của đối tượng (mã máy, tên profile, mã đơn…).
     * Cả hai null khi không tra được (hệ thống, thiết bị, bản ghi đã xóa): giao diện hiện mã.
     */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class AuditView {
        private final Long id;
        private final Instant occurredAt;
        private final String actorType;
        private final UUID actorUserId;
        private final String actorRef;
        private final String actorName;
        private final String action;
        private final String entityType;
        private final String entityId;
        private final String entityLabel;
        private final String reason;
        private final String beforeData;
        private final String afterData;

        public AuditView(Long id, Instant occurredAt, String actorType, UUID actorUserId, String actorRef, String actorName, String action, String entityType, String entityId, String entityLabel, String reason, String beforeData, String afterData) {
            this.id = id;
            this.occurredAt = occurredAt;
            this.actorType = actorType;
            this.actorUserId = actorUserId;
            this.actorRef = actorRef;
            this.actorName = actorName;
            this.action = action;
            this.entityType = entityType;
            this.entityId = entityId;
            this.entityLabel = entityLabel;
            this.reason = reason;
            this.beforeData = beforeData;
            this.afterData = afterData;
        }

        static AuditView of(AuditLog l, AuditNames.Names n) {
            return new AuditView(l.getId(), l.getOccurredAt(), l.getActorType(), l.getActorUserId(), l.getActorRef(),
                    n.actor(l), l.getAction(), l.getEntityType(), l.getEntityId(), n.entity(l), l.getReason(),
                    l.getBeforeData(), l.getAfterData());
        }
    }

    @GetMapping({"/api/owner/audit-logs", "/api/admin/audit-logs"})
    @Operation(summary = "Nhật ký thao tác, mới nhất trước; kèm tên người làm và tên đối tượng. Lọc theo ngày của cửa hàng (from, to đều tính),"
            + " actor = một phần tên người làm, action = một hoặc nhiều mã thao tác")
    @Transactional(readOnly = true)
    public PageResponse<AuditView> search(@RequestParam(required = false) String entityType,
                                          @RequestParam(required = false) String entityId,
                                          @RequestParam(required = false) LocalDate from,
                                          @RequestParam(required = false) LocalDate to,
                                          @RequestParam(required = false) String actor,
                                          @RequestParam(required = false) List<String> action,
                                          @RequestParam(defaultValue = "0") int page,
                                          @RequestParam(defaultValue = "50") int size) {
        if (from != null && to != null && to.isBefore(from)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Ngày kết thúc phải từ ngày bắt đầu trở đi");
        }
        ZoneId zone = store.settings().zone();
        Page<AuditLog> result = service.search(entityType, entityId, from == null ? null : from.atStartOfDay(zone).toInstant(),
                to == null ? null : to.plusDays(1).atStartOfDay(zone).toInstant(), actor, action, page, size);
        AuditNames.Names n = names.of(result.getContent());
        return PageResponse.of(result, new Function<AuditLog, AuditView>() {
            @Override
            public AuditView apply(AuditLog l) {
                return AuditView.of(l, n);
            }
        });
    }
}
