package com.laundry.issue;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.UUID;

public interface IssueReportRepository extends JpaRepository<IssueReport, UUID> {

    Page<IssueReport> findByReporterIdOrderByCreatedAtDesc(UUID reporterId, Pageable pageable);

    Page<IssueReport> findByStatusInOrderByCreatedAtDesc(Collection<IssueReport.Status> statuses, Pageable pageable);

    Page<IssueReport> findAllByOrderByCreatedAtDesc(Pageable pageable);

    long countByStatusIn(Collection<IssueReport.Status> statuses);
}
