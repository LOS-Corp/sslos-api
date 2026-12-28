package com.laundry.payment;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PaymentRepository extends JpaRepository<Payment, UUID> {

    List<Payment> findByOrderIdInOrderByReceivedAt(java.util.Collection<UUID> orderIds);

    @Query("select p from Payment p where p.orderId = :orderId and p.paymentIntentId = :intentId\n"
            + "  and p.status = com.laundry.payment.Payment.Status.CAPTURED\n")
    List<Payment> capturedFor(UUID orderId, UUID intentId);

    /** Khoản chuyển khoản (payOS / SePay) gần nhất của đơn có thông tin tài khoản người chuyển (để hoàn cho khách vãng lai). */
    @Query("select p from Payment p where p.orderId = :orderId and p.method <> com.laundry.payment.Payment.Method.WALLET\n"
            + "  and p.payerAccountNumber is not null order by p.receivedAt desc limit 1\n")
    Optional<Payment> lastPayerAccount(UUID orderId);

    /** Tổng tiền thực nhận (CAPTURED) của một đơn: trần hoàn tiền / bồi thường trên phiếu báo lỗi. */
    @Query("select coalesce(sum(p.amount), 0) from Payment p where p.orderId = :orderId\n"
            + "  and p.status = com.laundry.payment.Payment.Status.CAPTURED\n")
    long capturedTotal(UUID orderId);

    /** Khóa một khoản để đánh dấu đã trả lại (hai người bấm cùng lúc thì một người nhận 409). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Payment p where p.id = :id")
    Optional<Payment> lock(UUID id);
}
