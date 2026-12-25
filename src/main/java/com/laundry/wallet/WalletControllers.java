package com.laundry.wallet;

import com.laundry.attachment.AttachmentController;
import com.laundry.attachment.AttachmentService;
import com.laundry.common.PageResponse;
import com.laundry.security.Actor;
import com.laundry.user.UserDtos;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.core.io.Resource;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

public final class WalletControllers {

    private WalletControllers() {
    }

    /** Đổi dòng sổ cái thành dữ liệu trả về (dùng cho trang kết quả). */
    private static final Function<WalletTransaction, EntryView> TO_ENTRY_VIEW =
            new Function<WalletTransaction, EntryView>() {
                @Override
                public EntryView apply(WalletTransaction t) {
                    return EntryView.of(t);
                }
            };

    /** Đổi yêu cầu rút thành dữ liệu trả về (dùng cho trang kết quả). */
    private static final Function<WalletWithdrawal, WithdrawalView> TO_WITHDRAWAL_VIEW =
            new Function<WalletWithdrawal, WithdrawalView>() {
                @Override
                public WithdrawalView apply(WalletWithdrawal w) {
                    return WithdrawalView.of(w);
                }
            };

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class WalletView {
        private final long balance;
        private final long heldBalance;

        public WalletView(long balance, long heldBalance) {
            this.balance = balance;
            this.heldBalance = heldBalance;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class EntryView {
        private final UUID id;
        private final WalletTransaction.Type type;
        private final long amount;
        private final long heldDelta;
        private final long balanceAfter;
        private final UUID paymentId;
        private final UUID withdrawalId;
        private final String note;
        private final Instant createdAt;

        public EntryView(UUID id, WalletTransaction.Type type, long amount, long heldDelta, long balanceAfter, UUID paymentId, UUID withdrawalId, String note, Instant createdAt) {
            this.id = id;
            this.type = type;
            this.amount = amount;
            this.heldDelta = heldDelta;
            this.balanceAfter = balanceAfter;
            this.paymentId = paymentId;
            this.withdrawalId = withdrawalId;
            this.note = note;
            this.createdAt = createdAt;
        }

        static EntryView of(WalletTransaction t) {
            return new EntryView(t.getId(), t.getEntryType(), t.getAmount(), t.getHeldDelta(), t.getBalanceAfter(),
                    t.getPaymentId(), t.getWithdrawalId(), t.getNote(), t.getCreatedAt());
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class WithdrawalView {
        private final UUID id;
        private final UUID userId;
        private final long amount;
        private final String bankBin;
        private final String bankName;
        private final String accountNumber;
        private final String accountName;
        private final WalletWithdrawal.Status status;
        private final Instant requestedAt;
        private final Instant dueAt;
        /** Chủ đã nhận xử lý (đang chuyển khoản); null = khách còn hủy được. */
        private final Instant processingAt;
        private final Instant processedAt;
        private final String transferReference;
        private final UUID proofAttachmentId;
        private final String rejectReason;

        public WithdrawalView(UUID id, UUID userId, long amount, String bankBin, String bankName, String accountNumber, String accountName, WalletWithdrawal.Status status, Instant requestedAt, Instant dueAt, Instant processingAt, Instant processedAt, String transferReference, UUID proofAttachmentId, String rejectReason) {
            this.id = id;
            this.userId = userId;
            this.amount = amount;
            this.bankBin = bankBin;
            this.bankName = bankName;
            this.accountNumber = accountNumber;
            this.accountName = accountName;
            this.status = status;
            this.requestedAt = requestedAt;
            this.dueAt = dueAt;
            this.processingAt = processingAt;
            this.processedAt = processedAt;
            this.transferReference = transferReference;
            this.proofAttachmentId = proofAttachmentId;
            this.rejectReason = rejectReason;
        }

        static WithdrawalView of(WalletWithdrawal w) {
            return new WithdrawalView(w.getId(), w.getUserId(), w.getAmount(), w.getBankBin(), w.getBankName(),
                    w.getBankAccountNumber(), w.getBankAccountName(), w.getStatus(), w.getRequestedAt(), w.getDueAt(),
                    w.getProcessingAt(), w.getProcessedAt(), w.getTransferReference(), w.getProofAttachmentId(), w.getRejectReason());
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class WithdrawBody {
        /** Cùng quy tắc với họ tên (VK-05); web khách và app chép lại câu này. */
        static final String ACCOUNT_NAME_MESSAGE =
                "Tên chủ tài khoản bắt đầu bằng chữ cái, chỉ gồm chữ, số, khoảng trắng và các dấu . ' -";

        /** Bỏ trống được khi {@link #withdrawAll}; WithdrawalService kiểm mức tối thiểu. */
        private final Long amount;
        /** Rút toàn bộ số dư (HT8-05); null như false (client cũ). */
        private final Boolean withdrawAll;
        @NotBlank
        @Size(max = 10)
        private final String bankBin;
        @Size(max = 120)
        private final String bankName;
        @NotBlank
        @Size(max = 30)
        private final String accountNumber;
        @NotBlank
        @Size(max = 120)
        @Pattern(regexp = UserDtos.NAME_REGEX, message = ACCOUNT_NAME_MESSAGE)
        private final String accountName;

        public WithdrawBody(Long amount, Boolean withdrawAll, String bankBin, String bankName, String accountNumber, String accountName) {
            this.amount = amount;
            this.withdrawAll = withdrawAll;
            this.bankBin = bankBin;
            this.bankName = bankName;
            this.accountNumber = accountNumber;
            this.accountName = accountName;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class CompleteBody {
        @NotNull
        private final UUID proofAttachmentId;
        @Size(max = 100)
        private final String transferReference;

        public CompleteBody(UUID proofAttachmentId, String transferReference) {
            this.proofAttachmentId = proofAttachmentId;
            this.transferReference = transferReference;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class RejectBody {
        @NotBlank
        private final String reason;

        public RejectBody(String reason) {
            this.reason = reason;
        }
    }

    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Ví của tôi")
    public static class MyWalletController {
        private final WalletService wallets;
        private final WalletTransactionRepository ledger;
        private final WithdrawalService withdrawals;
        private final AttachmentService attachments;

        @GetMapping("/api/wallet")
        public WalletView wallet() {
            Wallet w = wallets.get(Actor.userId());
            return new WalletView(w.getBalance(), w.getHeldBalance());
        }

        @GetMapping("/api/wallet/transactions")
        public PageResponse<EntryView> transactions(@RequestParam(defaultValue = "0") int page,
                                                    @RequestParam(defaultValue = "20") int size) {
            return PageResponse.of(ledger.findByUserIdOrderByCreatedAtDesc(Actor.userId(),
                    PageRequest.of(page, Math.min(size, 100))), TO_ENTRY_VIEW);
        }

        @GetMapping("/api/wallet/withdrawals")
        public PageResponse<WithdrawalView> myWithdrawals(@RequestParam(defaultValue = "0") int page,
                                                          @RequestParam(defaultValue = "20") int size) {
            return PageResponse.of(withdrawals.mine(Actor.userId(), page, size), TO_WITHDRAWAL_VIEW);
        }

        @PostMapping("/api/wallet/withdrawals")
        @ResponseStatus(HttpStatus.CREATED)
        @Operation(summary = "Yêu cầu rút ví về ngân hàng (từ 10.000 đ, hoặc withdrawAll = toàn bộ số dư); số tiền bị giữ ngay")
        public WithdrawalView withdraw(@Valid @RequestBody WithdrawBody body) {
            return WithdrawalView.of(withdrawals.request(Actor.userId(), new WithdrawalService.Request(
                    body.getAmount() == null ? 0 : body.getAmount(), Boolean.TRUE.equals(body.getWithdrawAll()),
                    body.getBankBin(), body.getBankName(), body.getAccountNumber(), body.getAccountName())));
        }

        @PostMapping("/api/wallet/withdrawals/{id}/cancel")
        public WithdrawalView cancel(@PathVariable UUID id) {
            return WithdrawalView.of(withdrawals.cancel(Actor.userId(), id));
        }

        @GetMapping("/api/wallet/withdrawals/{id}/proof")
        @Operation(summary = "Biên lai chuyển khoản cửa hàng đính kèm cho yêu cầu rút của tôi")
        public ResponseEntity<Resource> proof(@PathVariable UUID id) {
            return AttachmentController.stream(attachments, withdrawals.proof(Actor.userId(), id));
        }
    }

    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Chủ cửa hàng · Rút ví")
    public static class OwnerWithdrawalController {
        private final WithdrawalService withdrawals;

        @GetMapping("/api/owner/withdrawals")
        public PageResponse<WithdrawalView> list(@RequestParam(defaultValue = "PENDING") Set<WalletWithdrawal.Status> status,
                                                 @RequestParam(defaultValue = "0") int page,
                                                 @RequestParam(defaultValue = "50") int size) {
            return PageResponse.of(withdrawals.byStatus(status, page, size), TO_WITHDRAWAL_VIEW);
        }

        @PostMapping("/api/owner/withdrawals/{id}/start")
        @Operation(summary = "Nhận xử lý trước khi chuyển khoản: khách không hủy được nữa")
        public WithdrawalView start(@PathVariable UUID id) {
            return WithdrawalView.of(withdrawals.start(id));
        }

        @PostMapping("/api/owner/withdrawals/{id}/complete")
        @Operation(summary = "Đã chuyển khoản: tải chứng từ (ownerType WITHDRAWAL) trước rồi gửi id của nó")
        public WithdrawalView complete(@PathVariable UUID id, @Valid @RequestBody CompleteBody body) {
            return WithdrawalView.of(withdrawals.complete(id, body.getProofAttachmentId(), body.getTransferReference()));
        }

        @PostMapping("/api/owner/withdrawals/{id}/reject")
        public WithdrawalView reject(@PathVariable UUID id, @Valid @RequestBody RejectBody body) {
            return WithdrawalView.of(withdrawals.reject(id, body.getReason()));
        }
    }
}
