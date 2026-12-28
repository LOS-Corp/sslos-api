package com.laundry.order;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface VoucherRepository extends JpaRepository<Voucher, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select v from Voucher v where v.code = :code")
    Optional<Voucher> lockByCode(String code);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select v from Voucher v where v.id = :id")
    Optional<Voucher> lock(UUID id);

    Optional<Voucher> findBySourceOrderId(UUID sourceOrderId);

    List<Voucher> findBySourceOrderIdIn(java.util.Collection<UUID> sourceOrderIds);

    boolean existsByCode(String code);

    List<Voucher> findByCustomerIdOrderByIssuedAtDesc(UUID customerId);

    /**
     * Danh sách cho nhân viên, mới nhất trước. {@code status} null = mọi trạng thái; {@code active} / {@code expired} lọc
     * thêm theo hạn (chỉ có nghĩa với ISSUED). {@code q}: một phần mã giảm giá, hoặc đúng mã đơn đã nhận / đã dùng mã.
     */
    @Query("select v from Voucher v\n"
            + "where (:status is null or v.status = :status)\n"
            + "  and (:active = false or v.expiresAt > :now)\n"
            + "  and (:expired = false or v.expiresAt <= :now)\n"
            + "  and (:q is null or v.code like concat('%', :q, '%')\n"
            + "       or v.sourceOrderId in (select o.id from Order o where o.code = :q)\n"
            + "       or v.usedOrderId in (select o.id from Order o where o.code = :q))\n"
            + "order by v.issuedAt desc\n")
    Page<Voucher> search(Voucher.Status status, boolean active, boolean expired, java.time.Instant now, String q,
                         Pageable pageable);
}
