package com.laundry.issue;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public interface IssueReportRepository extends JpaRepository<IssueReport, UUID> {

    Page<IssueReport> findByReporterIdOrderByCreatedAtDesc(UUID reporterId, Pageable pageable);

    /** Khóa ticket tới hết giao dịch: hai người bấm nhận việc cùng lúc thì người sau thấy người trước đã nhận. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from IssueReport r where r.id = :id")
    Optional<IssueReport> lock(UUID id);

    /** Yêu cầu một danh mục của một đơn, mới trước. */
    List<IssueReport> findByOrderIdAndCategoryOrderByCreatedAtDesc(UUID orderId, IssueReport.Category category);

    List<IssueReport> findByOrderIdInAndCategoryOrderByCreatedAtDesc(Collection<UUID> orderIds, IssueReport.Category category);

    /** Đơn gắn với phiếu, không nạp phiếu: để khóa đơn trước khi khóa phiếu. */
    @Query("select r.orderId from IssueReport r where r.id = :id")
    Optional<UUID> orderIdOf(UUID id);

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

    /**
     * Yêu cầu một danh mục, gửi tới một nơi nhận, của một loại người gửi, ở các trạng thái cho trước, theo máy: mỗi dòng [machineId, số yêu cầu, lần
     * gửi gần nhất].
     */
    @Query("select r.machineId, count(r), max(r.createdAt) from IssueReport r\n"
            + "where r.category = :category and r.target = :target and r.reporterRole = :reporter and r.status in :statuses\n"
            + "  and r.machineId in :machineIds\n"
            + "group by r.machineId")
    List<Object[]> countByMachine(IssueReport.Category category, IssueReport.Target target, IssueReport.ReporterRole reporter,
                                  Collection<IssueReport.Status> statuses, Collection<UUID> machineIds);

    /**
     * UAT N4: số yêu cầu "Máy lỗi" gửi cửa hàng (target STORE) còn mở theo máy, một truy vấn cho cả danh sách. Chỉ đếm những
     * yêu cầu của khách (cờ "Khách báo lỗi") mà nhân viên, chủ cửa hàng thấy và đóng được ở trang Yêu cầu của khách; yêu cầu tới
     * Quản trị viên và máy lỗi do nhân viên / chủ cửa hàng tự báo (V9, về cửa hàng) không tính. Máy không có yêu cầu nào không
     * có trong map.
     */
    default Map<UUID, OpenMachineFaults> openMachineFaults(Collection<UUID> machineIds) {
        Map<UUID, OpenMachineFaults> out = new HashMap<>();
        if (machineIds == null || machineIds.isEmpty()) return out;
        List<Object[]> rows = countByMachine(IssueReport.Category.MACHINE_ERROR, IssueReport.Target.STORE,
                IssueReport.ReporterRole.CUSTOMER, EnumSet.of(IssueReport.Status.OPEN, IssueReport.Status.IN_PROGRESS), machineIds);
        for (Object[] row : rows) {
            out.put((UUID) row[0], new OpenMachineFaults(((Number) row[1]).intValue(), (Instant) row[2]));
        }
        return out;
    }

    /** Số yêu cầu "Máy lỗi" đang mở của một máy và lúc khách gửi yêu cầu gần nhất. */
    @lombok.Getter
    @lombok.EqualsAndHashCode
    @lombok.ToString
    final class OpenMachineFaults {
        private final int count;
        private final Instant lastReportedAt;

        public OpenMachineFaults(int count, Instant lastReportedAt) {
            this.count = count;
            this.lastReportedAt = lastReportedAt;
        }
    }
}
