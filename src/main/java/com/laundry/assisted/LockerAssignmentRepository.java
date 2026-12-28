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

    /** Vé đang hiệu lực có mã mở tủ này (index duy nhất partial bảo đảm nhiều nhất một vé). */
    Optional<LockerAssignment> findByOtpHashAndActiveTrue(String otpHash);

    boolean existsByOtpHashAndActiveTrue(String otpHash);

    /** Vé gửi / nhận đang hiệu lực tạo trước khi có mã mở tủ (V47). */
    List<LockerAssignment> findByActiveTrueAndOtpHashIsNullAndPurposeIn(java.util.Collection<LockerAssignment.Purpose> purposes);

    List<LockerAssignment> findByOrderIdOrderByCreatedAt(UUID orderId);

    List<LockerAssignment> findByOrderIdInOrderByCreatedAt(java.util.Collection<UUID> orderIds);

    Optional<LockerAssignment> findFirstByOrderIdAndPurposeAndActiveTrue(UUID orderId, LockerAssignment.Purpose purpose);

    List<LockerAssignment> findByOrderIdAndActiveTrue(UUID orderId);

    Optional<LockerAssignment> findFirstByCompartmentIdAndActiveTrue(UUID compartmentId);
}
