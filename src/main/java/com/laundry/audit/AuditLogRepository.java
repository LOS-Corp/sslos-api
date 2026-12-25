package com.laundry.audit;

import com.laundry.common.Search;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

public interface AuditLogRepository extends JpaRepository<AuditLog, Long> {

    /**
     * Nhật ký theo bộ lọc; chuỗi rỗng = không lọc.
     *
     * @param actor     một phần tên người làm đã bỏ dấu: tài khoản, kiosk (tên hoặc mã), mã bo thiết bị
     * @param system    chữ tìm khớp "Hệ thống": lấy cả việc hệ thống tự làm
     * @param anyAction true = mọi loại thao tác, bỏ qua {@code actions}
     */
    @Query("select l from AuditLog l\n"
            + "where (:entityType = '' or l.entityType = :entityType) and (:entityId = '' or l.entityId = :entityId)\n"
            + "  and l.occurredAt >= :from and l.occurredAt < :until\n"
            + "  and (:anyAction = true or l.action in :actions)\n"
            + "  and (:actor = '' or (:system = true and l.actorType = 'SYSTEM')\n"
            + "    or (l.actorType = 'DEVICE' and lower(l.actorRef) like concat('%', :actor, '%'))\n"
            + "    or exists (select 1 from com.laundry.user.User u where u.id = l.actorUserId\n"
            + "      and cast(function('translate', lower(u.fullName), '" + Search.ACCENTED + "', '" + Search.PLAIN + "') as String) like concat('%', :actor, '%'))\n"
            + "    or (l.actorType = 'KIOSK' and exists (select 1 from com.laundry.kiosk.Kiosk k where cast(k.id as String) = l.actorRef\n"
            + "      and (lower(k.code) like concat('%', :actor, '%')\n"
            + "        or cast(function('translate', lower(k.name), '" + Search.ACCENTED + "', '" + Search.PLAIN + "') as String) like concat('%', :actor, '%')))))")
    Page<AuditLog> search(String entityType, String entityId, Instant from, Instant until, boolean anyAction, Collection<String> actions,
                          String actor, boolean system, Pageable pageable);

    List<AuditLog> findByEntityTypeAndActionAndEntityIdInOrderById(String entityType, String action, Collection<String> entityIds);

    List<AuditLog> findByEntityTypeAndActionInAndEntityIdInOrderById(String entityType, Collection<String> actions, Collection<String> entityIds);
}
