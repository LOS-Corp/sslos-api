package com.laundry.payment;

import com.laundry.audit.AuditService;
import com.laundry.common.PageResponse;
import com.laundry.common.Reasons;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.security.Actor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Tiền về nhưng không ghi nhận (REJECTED, UAT CUW-23 / OWN-20). Hệ thống không tự hoàn (V34): chủ cửa hàng xem danh sách,
 * tự chuyển trả cho khách (theo báo lỗi Hoàn tiền hoặc tài khoản người chuyển) rồi đánh dấu đã trả lại kèm ghi chú.
 */
@Service
@RequiredArgsConstructor
public class RejectedPaymentService {

    /** Lọc danh sách: chưa trả lại, đã trả lại, tất cả. */
    public enum Settled { PENDING, SETTLED, ALL }

    private static final String FROM = "from payments p\n"
            + "left join orders o on o.id = p.order_id\n"
            + "left join users c on c.id = o.customer_id\n"
            + "left join users s on s.id = p.settled_by\n"
            + "where p.status = 'REJECTED'\n";

    private final PaymentRepository payments;
    private final JdbcTemplate jdbc;
    private final AuditService audit;
    private final Clock clock;

    @Transactional(readOnly = true)
    public RejectedPage list(Settled settled, int page, int size) {
        String where = FROM + filter(settled);
        int limit = Math.min(Math.max(size, 1), 200);
        int p = Math.max(page, 0);
        Long total = jdbc.queryForObject("select count(*) " + where, Long.class);
        List<RejectedRow> rows = jdbc.query("select p.id, p.receipt_no, p.amount, p.method, p.reject_reason, p.received_at,\n"
                + "  p.order_id, o.code, c.full_name, coalesce(case when c.deleted_at is null then c.phone end, o.guest_phone), p.payer_account_name, p.payer_bank_bin,\n"
                + "  p.payer_account_number, p.provider_reference, p.settled_at, s.full_name, p.settled_note\n"
                + where + "order by p.settled_at is not null, p.received_at desc limit ? offset ?",
                new RowMapper<RejectedRow>() {
                    @Override
                    public RejectedRow mapRow(ResultSet rs, int rowNum) throws SQLException {
                        Timestamp settledAt = rs.getTimestamp(15);
                        return new RejectedRow(rs.getObject(1, UUID.class), rs.getString(2), rs.getLong(3), rs.getString(4),
                                rs.getString(5), rs.getTimestamp(6).toInstant(), rs.getObject(7, UUID.class), rs.getString(8),
                                rs.getString(9), rs.getString(10), rs.getString(11), rs.getString(12),
                                maskAccount(rs.getString(13)), rs.getString(14),
                                settledAt == null ? null : settledAt.toInstant(), rs.getString(16), rs.getString(17));
                    }
                }, limit, p * limit);
        long totalItems = total == null ? 0 : total;
        Summary s = summary();
        return new RejectedPage(new PageResponse<>(rows, p, limit, totalItems, (int) Math.ceil(totalItems / (double) limit)),
                s.getPendingCount(), s.getPendingVnd());
    }

    /** Số khoản chưa trả lại và tổng tiền: việc cần làm ở Tổng quan. */
    @Transactional(readOnly = true)
    public Summary summary() {
        Map<String, Object> r = jdbc.queryForMap("select count(*) as n, coalesce(sum(amount), 0) as vnd from payments\n"
                + "where status = 'REJECTED' and settled_at is null");
        return new Summary(((Number) r.get("n")).longValue(), ((Number) r.get("vnd")).longValue());
    }

    /**
     * Chủ cửa hàng đã chuyển trả khoản này cho khách. Chỉ khoản REJECTED chưa đánh dấu; ghi chú bắt buộc (số giao dịch,
     * tài khoản nhận...) và vào nhật ký thao tác.
     */
    @Transactional
    public Payment settle(UUID id, String note) {
        String why = Reasons.require(note);
        Optional<Payment> found = payments.lock(id);
        if (!found.isPresent()) throw BusinessException.notFound("khoản tiền");
        Payment p = found.get();
        if (p.getStatus() != Payment.Status.REJECTED) {
            throw new BusinessException(ErrorCode.CONFLICT, "Khoản này đã được ghi nhận cho đơn, không cần trả lại");
        }
        if (p.getSettledAt() != null) {
            throw new BusinessException(ErrorCode.CONFLICT, "Khoản này đã được đánh dấu trả lại");
        }
        p.setSettledAt(clock.instant());
        p.setSettledBy(Actor.userId());
        p.setSettledNote(why);
        payments.saveAndFlush(p);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("receiptNo", p.getReceiptNo());
        after.put("amount", p.getAmount());
        after.put("rejectReason", p.getRejectReason());
        audit.user("PAYMENT_SETTLED", "payment_receipt", p.getId().toString(), why, null, after);
        return p;
    }

    private static String filter(Settled settled) {
        if (settled == Settled.PENDING) return "and p.settled_at is null\n";
        if (settled == Settled.SETTLED) return "and p.settled_at is not null\n";
        return "";
    }

    /** Chỉ hiện 4 số cuối tài khoản người chuyển. */
    static String maskAccount(String account) {
        if (account == null || account.isBlank()) return null;
        String a = account.strip();
        return a.length() <= 4 ? a : "••••" + a.substring(a.length() - 4);
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Summary {
        private final long pendingCount;
        private final long pendingVnd;

        public Summary(long pendingCount, long pendingVnd) {
            this.pendingCount = pendingCount;
            this.pendingVnd = pendingVnd;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class RejectedPage {
        private final PageResponse<RejectedRow> page;
        private final long pendingCount;
        private final long pendingVnd;

        public RejectedPage(PageResponse<RejectedRow> page, long pendingCount, long pendingVnd) {
            this.page = page;
            this.pendingCount = pendingCount;
            this.pendingVnd = pendingVnd;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class RejectedRow {
        private final UUID id;
        private final String receiptNo;
        private final long amount;
        private final String method;
        private final String rejectReason;
        private final Instant receivedAt;
        private final UUID orderId;
        private final String orderCode;
        private final String customerName;
        private final String customerPhone;
        private final String payerAccountName;
        private final String payerBankBin;
        private final String payerAccountNumber;
        private final String providerReference;
        private final Instant settledAt;
        private final String settledBy;
        private final String settledNote;

        public RejectedRow(UUID id, String receiptNo, long amount, String method, String rejectReason, Instant receivedAt,
                           UUID orderId, String orderCode, String customerName, String customerPhone,
                           String payerAccountName, String payerBankBin, String payerAccountNumber,
                           String providerReference, Instant settledAt, String settledBy, String settledNote) {
            this.id = id;
            this.receiptNo = receiptNo;
            this.amount = amount;
            this.method = method;
            this.rejectReason = rejectReason;
            this.receivedAt = receivedAt;
            this.orderId = orderId;
            this.orderCode = orderCode;
            this.customerName = customerName;
            this.customerPhone = customerPhone;
            this.payerAccountName = payerAccountName;
            this.payerBankBin = payerBankBin;
            this.payerAccountNumber = payerAccountNumber;
            this.providerReference = providerReference;
            this.settledAt = settledAt;
            this.settledBy = settledBy;
            this.settledNote = settledNote;
        }
    }
}
