package com.laundry.issue;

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

public interface IssueReportRepository extends JpaRepository<IssueReport, UUID> {

    Page<IssueReport> findByReporterIdOrderByCreatedAtDesc(UUID reporterId, Pageable pageable);

    /** Khóa ticket tới hết giao dịch: hai người bấm nhận việc cùng lúc thì người sau thấy người trước đã nhận. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from IssueReport r where r.id = :id")
    Optional<IssueReport> lock(UUID id);

    /** Ticket theo trạng thái, nơi nhận, người gửi và danh mục (truyền đủ mọi giá trị để bỏ lọc). */
    Page<IssueReport> findByStatusInAndTargetInAndReporterRoleInAndCategoryInOrderByCreatedAtDesc(
            Collection<IssueReport.Status> statuses, Collection<IssueReport.Target> targets,
            Collection<IssueReport.ReporterRole> reporters, Collection<IssueReport.Category> categories, Pageable pageable);

    /**
     * Như trên, thêm tìm theo mã khách đọc (6 ký tự đầu của id), mã đơn hoặc số điện thoại (số để lại ở kiosk, số của tài
     * khoản gửi).
     *
     * @param reference chữ người dùng gõ, viết thường
     * @param phone     mẫu LIKE của số điện thoại; rỗng = không tìm theo số
     */
    @Query("select r from IssueReport r\n"
            + "where r.status in :statuses and r.target in :targets and r.reporterRole in :reporters and r.category in :categories\n"
            + "  and (cast(r.id as String) like concat(:reference, '%')\n"
            + "       or r.contactPhone like :phone\n"
            + "       or exists (select 1 from User u where u.id = r.reporterId and u.phone like :phone)\n"
            + "       or exists (select 1 from Order o where o.id = r.orderId and lower(o.code) = :reference))\n"
            + "order by r.createdAt desc")
    Page<IssueReport> search(Collection<IssueReport.Status> statuses, Collection<IssueReport.Target> targets,
                             Collection<IssueReport.ReporterRole> reporters, Collection<IssueReport.Category> categories,
                             String reference, String phone, Pageable pageable);

    /** Đếm ticket theo nơi nhận và người gửi: mỗi dòng [target, reporterRole, số ticket]. */
    @Query("select r.target, r.reporterRole, count(r) from IssueReport r where r.status in :statuses group by r.target, r.reporterRole")
    List<Object[]> countByTargetAndReporter(Collection<IssueReport.Status> statuses);
}
