package com.laundry.assisted;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface LaundryJobRepository extends JpaRepository<LaundryJob, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select j from LaundryJob j where j.orderId = :orderId")
    Optional<LaundryJob> lock(UUID orderId);

    Page<LaundryJob> findByStageInOrderByCreatedAtDesc(Collection<LaundryJob.Stage> stages, Pageable pageable);

    Page<LaundryJob> findAllByOrderByCreatedAtDesc(Pageable pageable);

    List<LaundryJob> findByStageIn(Collection<LaundryJob.Stage> stages);

    /** Đơn đã trả tiền tối thiểu nhưng quá hạn gửi đồ. */
    @Query("""
            select j.orderId from LaundryJob j where j.stage = com.laundry.assisted.LaundryJob.Stage.AWAITING_DROP_OFF
              and j.dropOffDeadlineAt < :now
              and exists (select o from com.laundry.order.Order o where o.id = j.orderId
                          and o.status = com.laundry.order.Order.Status.CONFIRMED)
            """)
    List<UUID> dropOffOverdue(Instant now);

    /** Đồ đã sẵn sàng, quá thời gian lưu miễn phí: tính phí lưu tủ. */
    @Query("""
            select j.orderId from LaundryJob j where j.stage = com.laundry.assisted.LaundryJob.Stage.READY
              and j.freeStorageUntil < :now
            """)
    List<UUID> storageCharged(Instant now);
}
