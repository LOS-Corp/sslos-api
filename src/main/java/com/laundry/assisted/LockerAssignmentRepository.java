package com.laundry.assisted;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface LockerAssignmentRepository extends JpaRepository<LockerAssignment, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from LockerAssignment a where a.id = :id")
    Optional<LockerAssignment> lock(UUID id);

    Optional<LockerAssignment> findByTicketTokenHash(String ticketTokenHash);

    List<LockerAssignment> findByOrderIdOrderByCreatedAt(UUID orderId);

    Optional<LockerAssignment> findFirstByOrderIdAndPurposeAndActiveTrue(UUID orderId, LockerAssignment.Purpose purpose);

    List<LockerAssignment> findByOrderIdAndActiveTrue(UUID orderId);

    Optional<LockerAssignment> findFirstByCompartmentIdAndActiveTrue(UUID compartmentId);
}
