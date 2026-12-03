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

    Page<FoundItem> findByStatusInOrderByFoundAtDesc(Collection<FoundItem.Status> statuses, Pageable pageable);

    List<FoundItem> findByOrderIdOrderByFoundAt(UUID orderId);

    List<FoundItem> findByStatus(FoundItem.Status status);

    long countByStatus(FoundItem.Status status);

    boolean existsByOrderIdAndStatus(UUID orderId, FoundItem.Status status);
}
