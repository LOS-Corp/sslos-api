package com.laundry.assisted;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface LaundryMachineRunRepository extends JpaRepository<LaundryMachineRun, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from LaundryMachineRun r where r.id = :id")
    Optional<LaundryMachineRun> lock(UUID id);

    Optional<LaundryMachineRun> findByAuthorizationId(UUID authorizationId);

    List<LaundryMachineRun> findByOrderIdOrderByCreatedAt(UUID orderId);

    List<LaundryMachineRun> findByOrderIdInOrderByCreatedAt(java.util.Collection<UUID> orderIds);

    boolean existsByOrderIdAndStepAndStatus(UUID orderId, LaundryJob.Step step, LaundryMachineRun.Status status);

    List<LaundryMachineRun> findByOrderIdAndStatusIn(UUID orderId, Collection<LaundryMachineRun.Status> statuses);

    List<LaundryMachineRun> findByMachineIdAndStatusIn(UUID machineId, Collection<LaundryMachineRun.Status> statuses);

    List<LaundryMachineRun> findByMachineIdInAndStatusIn(Collection<UUID> machineIds,
                                                         Collection<LaundryMachineRun.Status> statuses);

    /** Hết thời gian bấm START mà máy chưa báo chạy. */
    @Query("select r.id from LaundryMachineRun r\n"
            + "where r.status = com.laundry.assisted.LaundryMachineRun.Status.AUTHORIZED and r.authorizedUntil < :now\n")
    List<UUID> authorizationExpired(Instant now);

    /** Đang chạy nhưng quá giờ xong dự kiến khá lâu (bo không báo xong). */
    @Query("select r.id from LaundryMachineRun r\n"
            + "where r.status = com.laundry.assisted.LaundryMachineRun.Status.RUNNING and r.expectedEndAt < :before\n")
    List<UUID> overdue(Instant before);
}
