package com.laundry.wallet;

import com.laundry.attachment.AttachmentService;
import com.laundry.audit.AuditService;
import com.laundry.common.Money;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import com.laundry.common.Reasons;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Rút ví (§15.2): giữ tiền ngay; chủ cửa hàng chuyển khoản trong 3 ngày làm việc, đính chứng từ mới hoàn tất. */
@Service
@RequiredArgsConstructor
public class WithdrawalService {

    static final int BUSINESS_DAYS = 3;
    static final long MIN_AMOUNT = 10_000;
    /** Số tài khoản sau khi bỏ dấu cách; web khách chép lại quy tắc và câu báo này (UAT E4). */
    private static final String ACCOUNT_NUMBER = "^[0-9]{6,30}$";
    private static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter DUE_FORMAT = DateTimeFormatter.ofPattern("dd/MM").withZone(ZONE);

    private final WalletWithdrawalRepository withdrawals;
    private final WalletService wallets;
    private final AttachmentService attachments;
    private final AuditService audit;
    private final NotificationService notifications;
    private final Clock clock;

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Request {
        private final long amount;
        private final String bankBin;
        private final String bankName;
        private final String accountNumber;
        private final String accountName;

        public Request(long amount, String bankBin, String bankName, String accountNumber, String accountName) {
            this.amount = amount;
            this.bankBin = bankBin;
            this.bankName = bankName;
            this.accountNumber = accountNumber;
            this.accountName = accountName;
        }
    }

    @Transactional
    public WalletWithdrawal request(UUID userId, Request r) {
        if (r.getAmount() < MIN_AMOUNT) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Số tiền rút tối thiểu là 10.000 đ");
        }
        String accountNumber = r.getAccountNumber().replaceAll("\\s", "");
        if (!accountNumber.matches(ACCOUNT_NUMBER)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Số tài khoản chỉ gồm 6–30 chữ số.");
        }
        Instant now = clock.instant();
        WalletWithdrawal w = new WalletWithdrawal();
        w.setUserId(userId);
        w.setAmount(r.getAmount());
        w.setBankBin(r.getBankBin().trim());
        w.setBankName(r.getBankName());
        w.setBankAccountNumber(accountNumber);
        w.setBankAccountName(r.getAccountName().trim().toUpperCase());
        w.setRequestedAt(now);
        w.setDueAt(addBusinessDays(now, BUSINESS_DAYS));
        withdrawals.saveAndFlush(w);
        wallets.holdForWithdrawal(userId, r.getAmount(), w.getId());
        notifications.notifyRole(Set.of(Role.OWNER), Notification.Type.WITHDRAWAL_REQUESTED,
                "Yêu cầu rút ví " + Money.format(w.getAmount()),
                "Khách yêu cầu rút " + Money.format(w.getAmount())
                        + (w.getBankName() == null ? "" : " về " + w.getBankName()) + ". Hạn xử lý "
                        + DUE_FORMAT.format(w.getDueAt()) + ".",
                "/approvals", NotificationService.MEDIUM, "withdrawal:" + w.getId());
        return w;
    }

    /** Khách hủy khi chủ cửa hàng chưa xử lý: trả tiền giữ về ví. */
    @Transactional
    public WalletWithdrawal cancel(UUID userId, UUID id) {
        WalletWithdrawal w = locked(id);
        if (!w.getUserId().equals(userId)) throw BusinessException.notFound("yêu cầu rút");
        requirePending(w);
        if (w.getProcessingAt() != null) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Cửa hàng đang chuyển khoản, không hủy được nữa");
        }
        w.setStatus(WalletWithdrawal.Status.CANCELLED);
        w.setProcessedAt(clock.instant());
        wallets.releaseWithdrawal(userId, w.getAmount(), id);
        return w;
    }

    /** Chủ nhận xử lý trước khi chuyển khoản: từ lúc này khách không hủy được. Bấm lại không đổi gì. */
    @Transactional
    public WalletWithdrawal start(UUID id) {
        WalletWithdrawal w = locked(id);
        requirePending(w);
        if (w.getProcessingAt() != null) return w;
        w.setProcessingAt(clock.instant());
        w.setProcessedBy(Actor.userId());
        audit.user("WITHDRAWAL_STARTED", "wallet_withdrawal", id.toString(), "Nhận xử lý yêu cầu rút", null,
                Map.of("amount", w.getAmount()));
        return w;
    }

    @Transactional
    public WalletWithdrawal complete(UUID id, UUID proofAttachmentId, String transferReference) {
        WalletWithdrawal w = locked(id);
        requirePending(w);
        if (w.getProcessingAt() == null) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Bấm Nhận xử lý trước khi chuyển khoản");
        }
        attachments.requireOwned(proofAttachmentId, "WITHDRAWAL", id);
        w.setStatus(WalletWithdrawal.Status.COMPLETED);
        w.setProofAttachmentId(proofAttachmentId);
        w.setTransferReference(transferReference);
        w.setProcessedBy(Actor.userId());
        w.setProcessedAt(clock.instant());
        wallets.payoutWithdrawal(w.getUserId(), w.getAmount(), id);
        audit.user("WITHDRAWAL_COMPLETED", "wallet_withdrawal", id.toString(),
                "Đã chuyển khoản " + w.getAmount() + " đ", null,
                Map.of("amount", w.getAmount(), "reference", String.valueOf(transferReference)));
        String account = w.getBankAccountNumber();
        notice(w, "Đã chuyển tiền rút ví", "Cửa hàng đã chuyển " + Money.format(w.getAmount()) + " tới tài khoản đuôi "
                + account.substring(Math.max(0, account.length() - 4)) + "."
                + (transferReference == null || transferReference.isBlank() ? "" : " Mã giao dịch: " + transferReference.trim() + "."));
        return w;
    }

    @Transactional
    public WalletWithdrawal reject(UUID id, String reason) {
        WalletWithdrawal w = locked(id);
        requirePending(w);
        String why = Reasons.require(reason);
        w.setStatus(WalletWithdrawal.Status.REJECTED);
        w.setRejectReason(why);
        w.setProcessedBy(Actor.userId());
        w.setProcessedAt(clock.instant());
        wallets.releaseWithdrawal(w.getUserId(), w.getAmount(), id);
        audit.user("WITHDRAWAL_REJECTED", "wallet_withdrawal", id.toString(), why, null, Map.of("amount", w.getAmount()));
        notice(w, "Yêu cầu rút ví bị từ chối", Money.format(w.getAmount()) + " đã trả về ví. Lý do: " + why);
        return w;
    }

    private void notice(WalletWithdrawal w, String title, String body) {
        notifications.enqueue(Notification.Type.WITHDRAWAL_UPDATED, null, w.getUserId(), title, body, null,
                "withdrawal:" + w.getId() + ":" + w.getStatus());
    }

    public Page<WalletWithdrawal> mine(UUID userId, int page, int size) {
        return withdrawals.findByUserIdOrderByRequestedAtDesc(userId, PageRequest.of(page, Math.min(size, 100)));
    }

    public Page<WalletWithdrawal> byStatus(WalletWithdrawal.Status status, int page, int size) {
        return withdrawals.findByStatusOrderByDueAtAsc(status, PageRequest.of(page, Math.min(size, 100)));
    }

    private WalletWithdrawal locked(UUID id) {
        Optional<WalletWithdrawal> found = withdrawals.lock(id);
        if (!found.isPresent()) {
            throw BusinessException.notFound("yêu cầu rút");
        }
        return found.get();
    }

    private static void requirePending(WalletWithdrawal w) {
        if (w.getStatus() != WalletWithdrawal.Status.PENDING) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Yêu cầu rút đã được xử lý");
        }
    }

    static Instant addBusinessDays(Instant from, int days) {
        ZonedDateTime t = from.atZone(ZONE);
        int added = 0;
        while (added < days) {
            t = t.plusDays(1);
            if (t.getDayOfWeek() != DayOfWeek.SATURDAY && t.getDayOfWeek() != DayOfWeek.SUNDAY) added++;
        }
        return t.toInstant();
    }
}
