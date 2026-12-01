package com.laundry.issue;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface IssueReportRepository extends JpaRepository<IssueReport, UUID> {

    Page<IssueReport> findByReporterIdOrderByCreatedAtDesc(UUID reporterId, Pageable pageable);

    /** Ticket theo trạng thái, nơi nhận và người gửi (truyền đủ mọi giá trị để bỏ lọc). */
    Page<IssueReport> findByStatusInAndTargetInAndReporterRoleInOrderByCreatedAtDesc(
            Collection<IssueReport.Status> statuses, Collection<IssueReport.Target> targets,
            Collection<IssueReport.ReporterRole> reporters, Pageable pageable);

    /** Đếm ticket theo nơi nhận và người gửi: mỗi dòng [target, reporterRole, số ticket]. */
    @Query("select r.target, r.reporterRole, count(r) from IssueReport r where r.status in :statuses group by r.target, r.reporterRole")
    List<Object[]> countByTargetAndReporter(Collection<IssueReport.Status> statuses);
}
