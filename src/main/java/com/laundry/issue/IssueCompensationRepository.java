package com.laundry.issue;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface IssueCompensationRepository extends JpaRepository<IssueCompensation, UUID> {

    Optional<IssueCompensation> findByIssueId(UUID issueId);

    List<IssueCompensation> findByIssueIdIn(Collection<UUID> issueIds);

    boolean existsByIssueId(UUID issueId);

    /** Các khoản đã hoàn / bồi thường của một đơn, cũ trước. */
    @Query("select c from IssueCompensation c, IssueReport r where r.id = c.issueId and r.orderId = :orderId order by c.decidedAt")
    List<IssueCompensation> findByOrderId(UUID orderId);

    /** Đã hoàn / bồi thường cho một đơn qua các phiếu khác (một đơn có thể có nhiều phiếu). */
    @Query("select coalesce(sum(c.amount), 0) from IssueCompensation c, IssueReport r where r.id = c.issueId and r.orderId = :orderId")
    long sumByOrderId(UUID orderId);
}
