package com.laundry.issue;

import com.laundry.attachment.AttachmentService;
import com.laundry.audit.AuditService;
import com.laundry.common.Money;
import com.laundry.common.Reasons;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import com.laundry.payment.PaymentRepository;
import com.laundry.security.Actor;
import com.laundry.store.StoreService;
import com.laundry.user.UserRepository;
import com.laundry.wallet.WalletService;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Hoàn tiền / bồi thường trên phiếu báo lỗi (quyết định A2, 22/12/2026): chủ cửa hàng ghi MỘT khoản cho một phiếu gửi cửa
 * hàng, chọn cộng ví (phiếu có tài khoản người gửi), chuyển khoản tay (mã giao dịch bắt buộc) hoặc tiền mặt (người nhận bắt
 * buộc). Hệ thống không tự chuyển
 * tiền về ngân hàng; khoản này trừ khỏi doanh thu ở báo cáo.
 */
@Service
@RequiredArgsConstructor
public class IssueCompensationService {

    /** Tên hành động trong nhật ký. */
    public static final String AUDIT_ACTION = "ISSUE_COMPENSATED";
    /** Câu khi phiếu đã có khoản; web quản lý hiện nguyên câu này. */
    static final String ALREADY = "Phiếu này đã ghi hoàn tiền / bồi thường";
    static final String KIOSK_NO_WALLET = "Khách gửi từ kiosk không có tài khoản, chọn Chuyển khoản tay hoặc Tiền mặt";

    static final String DELETED_NO_WALLET = "Khách đã xóa tài khoản, chọn Chuyển khoản tay hoặc Tiền mặt";

    private final IssueReportRepository issues;
    private final IssueCompensationRepository compensations;
    private final PaymentRepository payments;
    private final StoreService store;
    private final UserRepository users;
    private final WalletService wallets;
    private final AttachmentService attachments;
    private final NotificationService notifications;
    private final AuditService audit;
    private final Clock clock;
    private final com.laundry.order.MachineSwitchService runs;

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Request {
        private final Long amount;
        private final IssueCompensation.Method method;
        private final String note;
        private final String transferReference;
        private final UUID proofAttachmentId;
        /** Người nhận tiền mặt; chỉ dùng với CASH. */
        private final String recipientName;
        /** Bỏ luôn các lượt đang bị gián đoạn của đơn, để khách không vừa nhận tiền vừa chạy lại miễn phí. */
        private final boolean closeInterrupted;

        public Request(Long amount, IssueCompensation.Method method, String note, String transferReference, UUID proofAttachmentId) {
            this(amount, method, note, transferReference, proofAttachmentId, null, false);
        }

        public Request(Long amount, IssueCompensation.Method method, String note, String transferReference, UUID proofAttachmentId, String recipientName, boolean closeInterrupted) {
            this.recipientName = recipientName;
            this.closeInterrupted = closeInterrupted;
            this.amount = amount;
            this.method = method;
            this.note = note;
            this.transferReference = transferReference;
            this.proofAttachmentId = proofAttachmentId;
        }
    }

    @Transactional
    public IssueReport compensate(UUID issueId, Request req) {
        // Khóa đơn trước phiếu, như lúc đóng đơn tự tạo phiếu: hai bên không chờ vòng nhau, và hai phiếu cùng đơn không cùng
        // lúc qua trần.
        UUID orderId = issues.orderIdOf(issueId).orElse(null);
        if (orderId != null) runs.lockOrder(orderId);
        IssueReport r = issues.lock(issueId).filter(found -> found.getTarget() == IssueReport.Target.STORE)
                .orElseThrow(() -> BusinessException.notFound("báo lỗi"));
        if (compensations.existsByIssueId(issueId)) throw new BusinessException(ErrorCode.CONFLICT, ALREADY);
        if (r.getStatus() == IssueReport.Status.REJECTED) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Phiếu đã từ chối, không ghi hoàn tiền / bồi thường được");
        }
        // Phiếu cửa hàng gửi về chính cửa hàng (máy lỗi) không có ai để trả tiền.
        if (r.getReporterRole() != IssueReport.ReporterRole.CUSTOMER) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Chỉ ghi hoàn tiền / bồi thường cho yêu cầu của khách");
        }
        if (req.getMethod() == null) throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Chọn cách trả: Cộng ví, Chuyển khoản tay hoặc Tiền mặt");
        long amount = req.getAmount() == null ? 0 : req.getAmount();
        if (amount <= 0) throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Số tiền phải lớn hơn 0");
        String note = Reasons.require(req.getNote());
        requireWithinCap(r, amount);

        String reference = null;
        UUID proof = null;
        String recipient = null;
        if (req.getMethod() == IssueCompensation.Method.WALLET) {
            if (r.getReporterId() == null) throw new BusinessException(ErrorCode.VALIDATION_FAILED, KIOSK_NO_WALLET);
            // Khóa tài khoản trước khi cộng: khách đang xóa tài khoản cùng lúc thì hoặc họ thấy ví còn tiền, hoặc ở đây thấy đã xóa.
            users.lockRow(r.getReporterId());
            if (users.deleted(r.getReporterId())) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, DELETED_NO_WALLET);
            }
        } else if (req.getMethod() == IssueCompensation.Method.CASH) {
            recipient = req.getRecipientName() == null ? "" : req.getRecipientName().strip();
            if (recipient.isEmpty()) throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Ghi tên người nhận tiền mặt");
            if (recipient.length() > 120) throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Tên người nhận tối đa 120 ký tự");
        } else {
            reference = req.getTransferReference() == null ? "" : req.getTransferReference().strip();
            if (reference.isEmpty()) throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Nhập mã giao dịch chuyển khoản");
            if (reference.length() > 100) throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Mã giao dịch tối đa 100 ký tự");
            proof = req.getProofAttachmentId();
            if (proof != null) attachments.requireOwned(proof, "ISSUE_COMPENSATION", issueId);
        }

        Instant now = clock.instant();
        UUID me = Actor.userId();
        IssueCompensation c = new IssueCompensation();
        c.setIssueId(issueId);
        c.setAmount(amount);
        c.setMethod(req.getMethod());
        c.setNote(note);
        c.setTransferReference(reference);
        c.setProofAttachmentId(proof);
        c.setRecipientName(recipient);
        c.setDecidedBy(me);
        c.setDecidedAt(now);
        compensations.saveAndFlush(c);

        if (req.getMethod() == IssueCompensation.Method.WALLET) {
            wallets.creditCompensation(r.getReporterId(), amount, c.getId(), note);
        }

        // Ghi khoản là đã xử lý xong phiếu: như đóng phiếu ở IssueWorkflow.update, câu trả lời mặc định là ghi chú.
        IssueReport.Status before = r.getStatus();
        if (!before.closed()) {
            r.setStatus(IssueReport.Status.RESOLVED);
            if (r.getResponse() == null || r.getResponse().isBlank()) r.setResponse(note);
            r.setHandledBy(me);
            r.setResolvedAt(now);
            issues.saveAndFlush(r);
            // Cùng action với đóng phiếu để câu trả lời hiện ở lịch sử của cửa hàng và ở danh sách phiếu của khách.
            audit.user("ISSUE_UPDATED", "issue_report", issueId.toString(), note, Map.of("status", before),
                    Map.of("status", IssueReport.Status.RESOLVED));
        }
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("amount", amount);
        after.put("method", req.getMethod().name());
        after.put("reference", reference == null ? "" : reference);
        if (recipient != null) after.put("recipient", recipient);
        audit.user(AUDIT_ACTION, "issue_report", issueId.toString(), note, null, after);

        if (req.isCloseInterrupted() && orderId != null) runs.dropInterruptedAfterRefund(orderId);
        notifyCustomer(r, c);
        return r;
    }

    /**
     * Trần: phiếu gắn đơn thì không quá tiền thực nhận (CAPTURED) của đơn, trừ phần đã hoàn ở phiếu khác của cùng đơn; phiếu
     * giặt hộ nhân hệ số bồi thường của cửa hàng (0 coi như 1). Không gắn đơn thì không có trần, chỉ ghi chú bắt buộc.
     */
    void requireWithinCap(IssueReport r, long amount) {
        if (r.getOrderId() == null) return;
        Allowance a = allowance(r);
        long cap = a.getRefundable();
        if (amount <= cap) return;
        int multiplier = multiplier(r);
        long already = a.getRefunded();
        String basis = multiplier > 1 ? multiplier + " × tiền đã trả của đơn" : "tiền đã trả của đơn";
        if (already > 0) basis += ", trừ " + Money.format(already) + " đã hoàn ở phiếu khác";
        throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Tối đa " + Money.format(cap) + " (" + basis + ")");
    }

    private int multiplier(IssueReport r) {
        boolean laundry = r.getCategory() == IssueReport.Category.LAUNDRY;
        return laundry ? Math.max(1, store.settings().getLaundryCompensationMultiplier()) : 1;
    }

    /** Đơn của phiếu đã hoàn bao nhiêu (mọi phiếu) và còn ghi được tối đa bao nhiêu; null khi phiếu không gắn đơn. */
    Allowance allowance(IssueReport r) {
        if (r.getOrderId() == null) return null;
        long already = compensations.sumByOrderId(r.getOrderId());
        return new Allowance(already, Math.max(0, payments.capturedTotal(r.getOrderId()) * multiplier(r) - already));
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    static final class Allowance {
        private final long refunded;
        private final long refundable;

        Allowance(long refunded, long refundable) {
            this.refunded = refunded;
            this.refundable = refundable;
        }
    }

    /** Khách có tài khoản được báo; khách kiosk chỉ có số điện thoại, cửa hàng tự liên hệ. */
    private void notifyCustomer(IssueReport r, IssueCompensation c) {
        if (r.getReporterId() == null) return;
        if (c.getMethod() == IssueCompensation.Method.WALLET) {
            notifications.enqueue(Notification.Type.COMPENSATION_CREDITED, r.getOrderId(), r.getReporterId(),
                    "Cửa hàng đã cộng " + Money.format(c.getAmount()) + " vào ví",
                    c.getNote(), null, "issue-compensation:" + c.getId());
        } else if (c.getMethod() == IssueCompensation.Method.CASH) {
            notifications.enqueue(Notification.Type.ISSUE_UPDATED, r.getOrderId(), r.getReporterId(),
                    "Cửa hàng đã hoàn " + Money.format(c.getAmount()) + " tiền mặt",
                    "Người nhận: " + c.getRecipientName() + ". " + c.getNote(), null, "issue-compensation:" + c.getId());
        } else {
            notifications.enqueue(Notification.Type.ISSUE_UPDATED, r.getOrderId(), r.getReporterId(),
                    "Cửa hàng đã chuyển khoản " + Money.format(c.getAmount()),
                    "Mã giao dịch: " + c.getTransferReference() + ". " + c.getNote(), null,
                    "issue-compensation:" + c.getId());
        }
    }
}
