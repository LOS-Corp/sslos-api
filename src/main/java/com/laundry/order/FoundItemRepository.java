package com.laundry.order;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface FoundItemRepository extends JpaRepository<FoundItem, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select f from FoundItem f where f.id = :id")
    Optional<FoundItem> lock(UUID id);

    /** Món giữ ở phiếu giữ ngăn này, khóa dòng (bo tủ báo về). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select f from FoundItem f where f.lockerAssignmentId = :assignmentId")
    Optional<FoundItem> lockByAssignment(UUID assignmentId);

    /** Id món của đơn đang nằm trong ngăn tủ, chờ khách tự mở ở kiosk. */
    @Query("select f.id from FoundItem f, LockerAssignment a where a.id = f.lockerAssignmentId and a.active = true"
            + " and f.orderId = :orderId and f.status = com.laundry.order.FoundItem.Status.STORED"
            + " and f.lockerStoredAt is not null")
    List<UUID> readyInLocker(UUID orderId);

    Page<FoundItem> findByStatusInOrderByFoundAtDesc(Collection<FoundItem.Status> statuses, Pageable pageable);

    /**
     * Như {@link #findByStatusInOrderByFoundAtDesc} nhưng chỉ món của đơn có mã bắt đầu bằng {@code codePrefix}, hoặc số điện
     * thoại kết thúc bằng {@code phoneSuffix} (chuỗi không khớp số nào khi khách tìm bằng mã).
     */
    @Query("select f from FoundItem f where f.status in :statuses and exists (select o.id from Order o left join User u"
            + " on u.id = o.customerId where o.id = f.orderId and (o.code like concat(:codePrefix, '%')"
            + " or coalesce(u.phone, o.guestPhone) like concat('%', :phoneSuffix))) order by f.foundAt desc")
    Page<FoundItem> search(Collection<FoundItem.Status> statuses, String codePrefix, String phoneSuffix, Pageable pageable);

    List<FoundItem> findByOrderIdOrderByFoundAt(UUID orderId);

    List<FoundItem> findByOrderIdInOrderByFoundAt(java.util.Collection<UUID> orderIds);

    List<FoundItem> findByStatus(FoundItem.Status status);

    long countByStatus(FoundItem.Status status);

    boolean existsByOrderIdAndStatus(UUID orderId, FoundItem.Status status);
}
