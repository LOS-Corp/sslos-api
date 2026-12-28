package com.laundry.payment;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PaymentIntentRepository extends JpaRepository<PaymentIntent, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from PaymentIntent i where i.id = :id")
    Optional<PaymentIntent> lock(UUID id);

    /** Khóa phiếu nếu vẫn đang chờ trả với đúng mã này. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from PaymentIntent i where i.id = :id and i.payosOrderCode = :code"
            + " and i.status = com.laundry.payment.PaymentIntent.Status.PENDING")
    Optional<PaymentIntent> lockUnchanged(UUID id, Long code);

    /** Đọc phiếu theo mã (không khóa), cho trang chuyển sang SePay. */
    Optional<PaymentIntent> findByPayosOrderCode(Long payosOrderCode);

    /** Phiếu đang mang mã này, hoặc mang mã này trước khi khách đổi cổng (chỉ đọc id: phải khóa đơn trước khi khóa phiếu). */
    @Query(value = "select id from payment_intents where payos_order_code = :code\n"
            + "union select payment_intent_id from payment_intent_old_codes where order_code = :code limit 1", nativeQuery = true)
    Optional<UUID> idByOrderCode(long code);

    @Query("select i.orderId from PaymentIntent i where i.id = :id")
    Optional<UUID> orderIdOf(UUID id);

    List<PaymentIntent> findByOrderIdInOrderByCreatedAt(java.util.Collection<UUID> orderIds);

    @Query("select i from PaymentIntent i where i.orderId = :orderId\n"
            + "  and i.status = com.laundry.payment.PaymentIntent.Status.PENDING\n")
    List<PaymentIntent> pending(UUID orderId);

    @Query("select i.id from PaymentIntent i where i.status = com.laundry.payment.PaymentIntent.Status.PENDING\n"
            + "  and i.expiresAt < :now\n")
    List<UUID> expired(Instant now);
}
