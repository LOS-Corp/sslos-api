package com.laundry.order;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Limit;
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

public interface OrderRepository extends JpaRepository<Order, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from Order o where o.id = :id")
    Optional<Order> lock(UUID id);

    Optional<Order> findByQrTokenHash(String qrTokenHash);

    Optional<Order> findByCode(String code);

    boolean existsByCode(String code);

    Page<Order> findByCustomerIdOrderByCreatedAtDesc(UUID customerId, Pageable pageable);

    /**
     * Đơn khách còn việc (VK-01), dù đã tạo từ lâu: đơn chưa đóng trước, rồi đơn đã xong mà lồng còn chờ kiểm
     * ({@link OrderViews#drumCheckPending}) hoặc cửa hàng còn giữ đồ; mỗi nhóm mới nhất trước.
     */
    @Query("select o from Order o where o.customerId = :customerId and (o.status in :open\n"
            + "  or o.status = com.laundry.order.Order.Status.COMPLETED and exists (select l.id from OrderLeg l\n"
            + "      where l.orderId = o.id and l.drumCheckDueAt is not null and l.drumCheckedAt is null)\n"
            + "  or exists (select f.id from FoundItem f where f.orderId = o.id and f.status = com.laundry.order.FoundItem.Status.STORED))\n"
            + "order by case when o.status in :open then 0 else 1 end, o.createdAt desc\n")
    List<Order> stillOpen(UUID customerId, Collection<Order.Status> open, Limit limit);

    @Query("select o from Order o where (:status is null or o.status = :status)\n"
            + "  and o.scheduledStartAt >= :from and o.scheduledStartAt < :to\n"
            + "order by o.scheduledStartAt\n")
    List<Order> findInRange(Order.Status status, Instant from, Instant to);

    @Query("select o.id from Order o where o.status = com.laundry.order.Order.Status.HOLD and o.holdExpiresAt < :now")
    List<UUID> expiredHolds(Instant now);

    /** Đơn đã qua ân hạn mà chưa có chặng nào chạy (job "không đến"). */
    @Query("select o.id from Order o where o.status in :statuses and o.service <> com.laundry.order.Order.Service.LAUNDRY\n"
            + "  and o.checkinDeadlineAt < :now\n"
            + "  and not exists (select l from OrderLeg l where l.orderId = o.id and l.status in\n"
            + "      (com.laundry.order.OrderLeg.Status.RUNNING, com.laundry.order.OrderLeg.Status.AWAITING_UNLOAD,\n"
            + "       com.laundry.order.OrderLeg.Status.DONE, com.laundry.order.OrderLeg.Status.INTERRUPTED))\n")
    List<UUID> pastDeadlineNotStarted(Collection<Order.Status> statuses, Instant now);

    /** Mã QR này là vé tủ của đơn giặt hộ. */
    @Query(value = "select exists (select 1 from locker_assignments where ticket_token_hash = :hash and purpose <> 'FOUND_ITEM')",
            nativeQuery = true)
    boolean isLaundryTicket(String hash);

    @Query("select o.cancelledAt from Order o where o.customerId = :customerId and o.countsAsViolation = true\n"
            + "  and o.cancelledAt >= :since order by o.cancelledAt\n")
    List<Instant> violationTimes(UUID customerId, Instant since);

    /**
     * Đơn nhân viên tra theo số điện thoại (HT2-16): số nhập ở kiosk, hoặc số của tài khoản khách, kết thúc bằng {@code digits}.
     * Tài khoản đã xóa không còn số thật nên không khớp.
     */
    @Query("select o from Order o where o.createdAt >= :since and (o.guestPhone like concat('%', :digits)\n"
            + "  or exists (select u from User u where u.id = o.customerId and u.deletedAt is null and u.phone like concat('%', :digits)))\n"
            + "order by o.createdAt desc\n")
    List<Order> findByPhoneEnding(String digits, Instant since, Limit limit);

    /** Đơn khách tự đặt (kênh APP) đang chờ thanh toán, còn trong hạn giữ chỗ; mới nhất trước ({@link HoldLimits}). */
    @Query("select o from Order o where o.customerId = :customerId and o.channel = com.laundry.order.Order.Channel.APP\n"
            + "  and o.status = com.laundry.order.Order.Status.HOLD and o.holdExpiresAt >= :now order by o.createdAt desc\n")
    List<Order> pendingAppHolds(UUID customerId, Instant now);

    /** Số đơn sắp tới của khách: đã xác nhận, chưa dùng, chưa quá hạn check-in (giặt hộ không có hạn này). */
    @Query("select count(o) from Order o where o.customerId = :customerId\n"
            + "  and o.channel = com.laundry.order.Order.Channel.APP and o.status = com.laundry.order.Order.Status.CONFIRMED\n"
            + "  and (o.checkinDeadlineAt is null or o.checkinDeadlineAt >= :now)\n")
    long countUpcomingAppOrders(UUID customerId, Instant now);

    /** Lúc đóng các đơn khách tự đặt mà không trả đồng nào (hết giờ giữ chỗ hoặc tự hủy) từ {@code since}, mới nhất trước. */
    @Query("select o.cancelledAt from Order o where o.customerId = :customerId\n"
            + "  and o.channel = com.laundry.order.Order.Channel.APP and o.paidAmount = 0\n"
            + "  and o.cancellationKind = com.laundry.order.Order.CancellationKind.UNPAID\n"
            + "  and o.cancelledAt >= :since order by o.cancelledAt desc\n")
    List<Instant> unpaidAppClosings(UUID customerId, Instant since);
}
