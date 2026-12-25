package com.laundry.assisted;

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

public interface LaundryJobRepository extends JpaRepository<LaundryJob, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select j from LaundryJob j where j.orderId = :orderId")
    Optional<LaundryJob> lock(UUID orderId);

    /** Như {@link #lock} nhưng thiếu dòng laundry_jobs (dữ liệu bị xóa tay...) thì báo lỗi nghiệp vụ, không ném 500. */
    default LaundryJob locked(UUID orderId) {
        Optional<LaundryJob> found = lock(orderId);
        if (!found.isPresent()) {
            throw new com.laundry.common.error.BusinessException(
                    com.laundry.common.error.ErrorCode.ORDER_STATE,
                    "Đơn giặt hộ thiếu dữ liệu xử lý (không có dòng laundry_jobs): kiểm tra lại dữ liệu trong cơ sở dữ liệu");
        }
        return found.get();
    }

    Page<LaundryJob> findByStageInOrderByCreatedAtDesc(Collection<LaundryJob.Stage> stages, Pageable pageable);

    Page<LaundryJob> findAllByOrderByCreatedAtDesc(Pageable pageable);

    /**
     * Tìm trong các giai đoạn theo mã đơn hoặc số điện thoại khách (số của tài khoản, số khách nhập ở kiosk), mới trước.
     *
     * @param code  mã đơn, viết thường
     * @param phone mẫu LIKE của số điện thoại; rỗng = không tìm theo số
     */
    @Query("select j from LaundryJob j where j.stage in :stages\n"
            + "  and exists (select 1 from com.laundry.order.Order o where o.id = j.orderId\n"
            + "    and (lower(o.code) = :code or o.guestPhone like :phone\n"
            + "      or exists (select 1 from com.laundry.user.User u where u.id = o.customerId and u.phone like :phone)))\n"
            + "order by j.createdAt desc")
    Page<LaundryJob> search(Collection<LaundryJob.Stage> stages, String code, String phone, Pageable pageable);

    List<LaundryJob> findByStageIn(Collection<LaundryJob.Stage> stages);

    /** Đơn đã trả tiền tối thiểu nhưng quá hạn gửi đồ. */
    @Query("select j.orderId from LaundryJob j where j.stage = com.laundry.assisted.LaundryJob.Stage.AWAITING_DROP_OFF\n"
            + "  and j.dropOffDeadlineAt < :now\n"
            + "  and exists (select o from com.laundry.order.Order o where o.id = j.orderId\n"
            + "              and o.status = com.laundry.order.Order.Status.CONFIRMED)\n")
    List<UUID> dropOffOverdue(Instant now);

    /** Đồ đã sẵn sàng, quá thời gian lưu miễn phí: tính phí lưu tủ. */
    @Query("select j.orderId from LaundryJob j where j.stage = com.laundry.assisted.LaundryJob.Stage.READY\n"
            + "  and j.freeStorageUntil < :now\n")
    List<UUID> storageCharged(Instant now);
}
