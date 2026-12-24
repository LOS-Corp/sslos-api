package com.laundry.wallet;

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

public interface WalletWithdrawalRepository extends JpaRepository<WalletWithdrawal, UUID> {

    Page<WalletWithdrawal> findByUserIdOrderByRequestedAtDesc(UUID userId, Pageable pageable);

    /** Yêu cầu theo trạng thái đã quá hạn xử lý (nhắc chủ cửa hàng mỗi sáng). */
    List<WalletWithdrawal> findByStatusAndDueAtBeforeOrderByDueAtAsc(WalletWithdrawal.Status status, Instant before);

    Page<WalletWithdrawal> findByStatusIn(Collection<WalletWithdrawal.Status> statuses, Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select w from WalletWithdrawal w where w.id = :id")
    Optional<WalletWithdrawal> lock(UUID id);
}
