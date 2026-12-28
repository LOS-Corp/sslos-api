package com.laundry.issue;

import com.laundry.audit.AuditService;
import com.laundry.common.Money;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.order.CancellationRules;
import com.laundry.order.Order;
import com.laundry.payment.PaymentRepository;
import com.laundry.wallet.WithdrawalService;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Tiền hoàn của một đơn (V55): tự tạo yêu cầu Hoàn tiền khi đơn đã thu tiền mà mất vì lỗi cửa hàng, câu nói với khách về tiền,
 * và tình trạng hoàn để hiện ở app, web, kiosk, trang theo dõi. Tiền không tự hoàn: chủ cửa hàng quyết ở phiếu
 * ({@link IssueCompensationService}).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RefundTickets {

    /** issue_reports.description là varchar(1000). */
    private static final int DESCRIPTION_MAX = 1000;
    static final String AUTOMATIC = "Hệ thống tự tạo.";

    private final IssueReportRepository issues;
    private final IssueCompensationRepository compensations;
    private final PaymentRepository payments;
    private final IssueControllers.IssueWorkflow workflow;
    private final AuditService audit;
    private final Clock clock;

    // ==================================================================================
    // Tự tạo phiếu (người gọi đang khóa đơn nên hai lần đóng không tạo trùng)
    // ==================================================================================

    /** Cả đơn đóng vì lỗi cửa hàng: đề nghị hoàn phần tiền đã thu mà chưa hoàn. Chưa thu đồng nào thì không tạo. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void openForOrder(Order o, String why) {
        long paid = payments.capturedTotal(o.getId());
        open(o, refundableForOrder(o), "Đơn " + o.getCode() + " kết thúc vì lỗi cửa hàng: " + why + ".\nTiền đã thu: " + Money.format(paid) + ".");
    }

    /** Đơn giặt + sấy chỉ mất chặng sấy vì lỗi cửa hàng: đề nghị hoàn tiền của riêng chặng sấy. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void openForDryer(Order o, long legAmount, String why) {
        long paid = payments.capturedTotal(o.getId());
        long amount = refundableForDryer(o, legAmount);
        open(o, amount, "Lượt sấy của đơn " + o.getCode() + " mất vì lỗi cửa hàng: " + why + ".\nTiền lượt sấy: " + Money.format(amount)
                + " (cả đơn đã thu " + Money.format(paid) + ").");
    }

    /** Số đề nghị hoàn khi mất cả đơn: phần tiền đã thu mà chưa hoàn. */
    public long refundableForOrder(Order o) {
        return Math.max(0, payments.capturedTotal(o.getId()) - compensations.sumByOrderId(o.getId()));
    }

    /** Số đề nghị hoàn khi chỉ mất chặng sấy: tiền chặng sấy, không quá phần đã thu mà chưa hoàn. */
    public long refundableForDryer(Order o, long legAmount) {
        return Math.min(legAmount, refundableForOrder(o));
    }

    private void open(Order o, long amount, String text) {
        if (amount <= 0) return;
        Optional<IssueReport> existing = openRequest(o.getId());
        if (existing.isPresent()) {
            IssueReport r = existing.get();
            // Khách đã tự gửi: giữ nguyên lời khách. Phiếu hệ thống tạo cho chặng sấy mà nay mất cả đơn: nâng số đề nghị.
            if (!r.automatic() || r.getSuggestedAmount() >= amount) return;
            r.setSuggestedAmount(amount);
            r.setDescription(cut(r.getDescription() + "\n" + text));
            issues.saveAndFlush(r);
            return;
        }
        if (o.getCustomerId() == null && o.getKioskId() == null) {
            // issue_reports_reporter_check cần người gửi hoặc kiosk; không để việc đóng đơn hỏng vì phiếu.
            log.warn("[REFUND] order {} has neither customer nor kiosk, no refund ticket", o.getCode());
            return;
        }
        IssueReport r = new IssueReport();
        r.setReporterId(o.getCustomerId());
        if (o.getCustomerId() == null) {
            r.setKioskId(o.getKioskId());
            r.setContactPhone(o.getGuestPhone());
        }
        r.setReporterRole(IssueReport.ReporterRole.CUSTOMER);
        r.setCategory(IssueReport.Category.REFUND);
        r.setTarget(IssueReport.Target.STORE);
        r.setOrderId(o.getId());
        r.setSuggestedAmount(amount);
        r.setDescription(cut(AUTOMATIC + " " + text));
        issues.saveAndFlush(r);
        workflow.announce(r);
    }

    private static String cut(String text) {
        return text.length() <= DESCRIPTION_MAX ? text : text.substring(0, DESCRIPTION_MAX - 1) + "…";
    }

    /** Yêu cầu Hoàn tiền đang mở của đơn. */
    Optional<IssueReport> openRequest(UUID orderId) {
        return issues.findByOrderIdAndCategoryOrderByCreatedAtDesc(orderId, IssueReport.Category.REFUND).stream()
                .filter(r -> !r.getStatus().closed()).findFirst();
    }

    /** Khách gửi yêu cầu hoàn tiền cho đơn đã có yêu cầu đang mở (tự tạo hoặc khách gửi trước): từ chối. */
    void requireNoOpenRequest(UUID orderId) {
        Optional<IssueReport> open = openRequest(orderId);
        if (!open.isPresent()) return;
        String reference = IssueControllers.reference(open.get().getId());
        throw new BusinessException(ErrorCode.CONFLICT, "Đơn này đã có yêu cầu hoàn tiền mã " + reference
                + " đang chờ cửa hàng xử lý, bạn không cần gửi lại.", Map.of("issueId", open.get().getId(), "reference", reference));
    }

    // ==================================================================================
    // Câu nói với khách
    // ==================================================================================

    /** Câu về tiền kèm tin báo đơn / lượt kết thúc, không dấu chấm cuối; rỗng khi đơn chưa trả đồng nào. */
    public String moneyNote(Order o) {
        if (o.getPaidAmount() <= 0) return "";
        Optional<IssueReport> open = openRequest(o.getId());
        if (open.isPresent()) {
            return "Cửa hàng đã ghi nhận yêu cầu hoàn tiền cho đơn này, mã phiếu " + IssueControllers.reference(open.get().getId());
        }
        long refunded = compensations.sumByOrderId(o.getId());
        if (refunded > 0) return "Cửa hàng đã hoàn " + Money.format(refunded) + " cho đơn này";
        return CancellationRules.MONEY_HELP;
    }

    /**
     * Câu về tiền ở kiosk khi đơn đã kết thúc (HT1-10), có dấu cách đầu và dấu chấm cuối: đang chờ hoàn, đã hoàn, hoặc cách xin
     * hoàn. Khách kiosk không có tài khoản nên thêm đường hỏi nhân viên. Rỗng khi đơn hoàn tất hoặc chưa trả đồng nào.
     */
    public String kioskNote(Order o) {
        if (o.getStatus() == Order.Status.COMPLETED) return "";
        String note = moneyNote(o);
        if (CancellationRules.MONEY_HELP.equals(note)) {
            note = "Tiền đã trả không tự hoàn; cần xem xét, bạn gửi yêu cầu hoàn tiền trên web hoặc hỏi nhân viên";
        }
        return note.isEmpty() ? "" : " " + note + ".";
    }

    // ==================================================================================
    // Tình trạng hoàn tiền của đơn (OrderView, trang theo dõi, kiosk)
    // ==================================================================================

    /** Một khoản đã hoàn, khách được xem: không tên người quyết, không mã giao dịch. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class RefundItem {
        private final long amount;
        private final IssueCompensation.Method method;
        private final Instant at;

        public RefundItem(long amount, IssueCompensation.Method method, Instant at) {
            this.amount = amount;
            this.method = method;
            this.at = at;
        }
    }

    /** Yêu cầu hoàn tiền của đơn: cái đang mở, không có thì cái gần nhất. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class RefundRequest {
        private final UUID id;
        private final String reference;
        private final IssueReport.Status status;
        /** true: hệ thống tự tạo vì lỗi cửa hàng. */
        private final boolean automatic;
        private final Long suggestedAmount;
        private final String response;
        private final Instant createdAt;

        public RefundRequest(UUID id, String reference, IssueReport.Status status, boolean automatic, Long suggestedAmount, String response, Instant createdAt) {
            this.id = id;
            this.reference = reference;
            this.status = status;
            this.automatic = automatic;
            this.suggestedAmount = suggestedAmount;
            this.response = response;
            this.createdAt = createdAt;
        }
    }

    /** Tài khoản nhận tiền khách đã điền: chỉ 4 số cuối, đủ để khách nhận ra. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class PayoutHint {
        private final String bankName;
        private final String accountLast4;
        private final Instant updatedAt;

        public PayoutHint(String bankName, String accountLast4, Instant updatedAt) {
            this.bankName = bankName;
            this.accountLast4 = accountLast4;
            this.updatedAt = updatedAt;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class RefundView {
        /** Tiền thực nhận của đơn. */
        private final long paidAmount;
        /** Tổng đã hoàn / bồi thường qua mọi phiếu của đơn. */
        private final long refundedAmount;
        private final List<RefundItem> items;
        private final RefundRequest request;
        /** true: khách không có tài khoản điền (sửa) được tài khoản nhận tiền cho {@link #request}. */
        private final boolean payoutEditable;
        private final PayoutHint payout;

        public RefundView(long paidAmount, long refundedAmount, List<RefundItem> items, RefundRequest request, boolean payoutEditable, PayoutHint payout) {
            this.paidAmount = paidAmount;
            this.refundedAmount = refundedAmount;
            this.items = items;
            this.request = request;
            this.payoutEditable = payoutEditable;
            this.payout = payout;
        }
    }

    /** Tình trạng hoàn tiền; null khi đơn chưa thu đồng nào. {@code captured}: tổng khoản CAPTURED người gọi đã có sẵn. */
    @Transactional(readOnly = true)
    public RefundView view(UUID orderId, long captured) {
        return views(Map.of(orderId, captured)).get(orderId);
    }

    /** Như trên cho nhiều đơn: {@code captured} là tổng khoản CAPTURED theo mã đơn. Đơn chưa thu đồng nào thì không có trong kết quả. */
    @Transactional(readOnly = true)
    public Map<UUID, RefundView> views(Map<UUID, Long> captured) {
        Map<UUID, RefundView> result = new HashMap<>();
        List<UUID> paid = captured.entrySet().stream().filter(e -> e.getValue() > 0).map(Map.Entry::getKey).toList();
        if (paid.isEmpty()) return result;
        Map<UUID, List<IssueCompensation>> given = new HashMap<>();
        for (IssueCompensationRepository.OfOrder c : compensations.findByOrderIds(paid)) {
            given.computeIfAbsent(c.getOrderId(), k -> new ArrayList<>()).add(c.getCompensation());
        }
        Map<UUID, List<IssueReport>> requests = new HashMap<>();
        for (IssueReport r : issues.findByOrderIdInAndCategoryOrderByCreatedAtDesc(paid, IssueReport.Category.REFUND)) {
            requests.computeIfAbsent(r.getOrderId(), k -> new ArrayList<>()).add(r);
        }
        for (UUID id : paid) {
            result.put(id, view(captured.get(id), given.getOrDefault(id, List.of()), requests.getOrDefault(id, List.of())));
        }
        return result;
    }

    /** {@code given} cũ trước, {@code requests} mới trước. */
    private static RefundView view(long captured, List<IssueCompensation> given, List<IssueReport> requests) {
        long refunded = 0;
        List<RefundItem> items = new ArrayList<>();
        for (IssueCompensation c : given) {
            refunded += c.getAmount();
            items.add(new RefundItem(c.getAmount(), c.getMethod(), c.getDecidedAt()));
        }
        IssueReport current = null;
        for (IssueReport r : requests) {
            if (current == null || (current.getStatus().closed() && !r.getStatus().closed())) current = r;
        }
        if (current == null) return new RefundView(captured, refunded, items, null, false, null);
        RefundRequest request = new RefundRequest(current.getId(), IssueControllers.reference(current.getId()), current.getStatus(),
                current.automatic(), current.getSuggestedAmount(), current.getResponse(), current.getCreatedAt());
        String account = current.getPayoutAccountNumber();
        PayoutHint payout = account == null ? null : new PayoutHint(current.getPayoutBankName(),
                account.substring(account.length() - 4), current.getPayoutUpdatedAt());
        return new RefundView(captured, refunded, items, request, takesPayout(current), payout);
    }

    /** Như trên, tự đọc tổng tiền thực nhận. */
    @Transactional(readOnly = true)
    public RefundView view(UUID orderId) {
        return view(orderId, payments.capturedTotal(orderId));
    }

    // ==================================================================================
    // Tài khoản nhận tiền của khách kiosk
    // ==================================================================================

    /** Phiếu hệ thống tạo cho đơn không có tài khoản, còn mở. Ghi khoản hoàn là phiếu đóng ngay nên không cần kiểm khoản riêng. */
    private static boolean takesPayout(IssueReport r) {
        return r.automatic() && r.getReporterId() == null && !r.getStatus().closed();
    }

    @Transactional
    public void savePayout(UUID orderId, String bankBin, String bankName, String accountNumber, String accountName) {
        String number = WithdrawalService.accountNumber(accountNumber);
        UUID open = openRequest(orderId).map(IssueReport::getId).orElse(null);
        // Khóa phiếu: chủ cửa hàng đang ghi khoản hoàn cùng lúc thì hoặc họ thấy tài khoản này, hoặc ở đây thấy phiếu đã đóng.
        IssueReport r = open == null ? null : issues.lock(open).orElse(null);
        if (r == null || !takesPayout(r)) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn này không có yêu cầu hoàn tiền đang chờ tài khoản nhận tiền");
        }
        r.setPayoutBankBin(bankBin.trim());
        r.setPayoutBankName(bankName == null || bankName.isBlank() ? null : bankName.trim());
        r.setPayoutAccountNumber(number);
        r.setPayoutAccountName(accountName.trim().toUpperCase());
        r.setPayoutUpdatedAt(clock.instant());
        issues.saveAndFlush(r);
        audit.user("REFUND_ACCOUNT_SET", "issue_report", r.getId().toString(), "Khách điền tài khoản nhận tiền hoàn", null,
                Map.of("bankBin", r.getPayoutBankBin(), "accountLast4", number.substring(number.length() - 4)));
    }
}
