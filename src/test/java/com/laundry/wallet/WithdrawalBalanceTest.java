package com.laundry.wallet;

import com.laundry.attachment.AttachmentService;
import com.laundry.audit.AuditService;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Rút ví (§15.2, NFR-17): yêu cầu rút giữ tiền ngay, số dư không bao giờ âm; hủy yêu cầu trả lại đúng số đã giữ.
 * Dùng WalletService thật trên kho dữ liệu giả để kiểm tra cả phép tính số dư lẫn dòng sổ cái.
 */
class WithdrawalBalanceTest {

    final UUID userId = UUID.randomUUID();
    final Wallet wallet = new Wallet();
    final WalletRepository walletRepo = mock(WalletRepository.class);
    final WalletTransactionRepository ledger = mock(WalletTransactionRepository.class);
    final WalletWithdrawalRepository withdrawals = mock(WalletWithdrawalRepository.class);
    final WithdrawalService service = new WithdrawalService(withdrawals, new WalletService(walletRepo, ledger),
            mock(AttachmentService.class), mock(AuditService.class), mock(com.laundry.notification.NotificationService.class),
            Clock.fixed(Instant.parse("2026-12-05T03:00:00Z"), ZoneOffset.UTC));

    WithdrawalBalanceTest() {
        wallet.setUserId(userId);
        wallet.setBalance(20_000);
        when(walletRepo.lock(userId)).thenReturn(Optional.of(wallet));
        when(ledger.findByIdempotencyKey(anyString())).thenReturn(Optional.empty());
        when(ledger.save(any(WalletTransaction.class))).thenAnswer(i -> i.getArgument(0));
    }

    private WithdrawalService.Request req(long amount) {
        return req(amount, "0123 456 789");
    }

    private WithdrawalService.Request req(long amount, String accountNumber) {
        return new WithdrawalService.Request(amount, "970436", "Vietcombank", accountNumber, "nguyen van a");
    }

    /** UAT E4: số tài khoản 6–30 chữ số (bỏ dấu cách), sai thì từ chối trước khi đụng tới ví. */
    @Test
    void accountNumberMustBeSixToThirtyDigits() {
        for (String wrong : new String[]{"12345", "1 2 3 4 5", "1".repeat(31), "abcdef", "0123-456-789", "٠١٢٣٤٥٦"}) {
            assertThatThrownBy(() -> service.request(userId, req(10_000, wrong)))
                    .isInstanceOf(BusinessException.class).hasMessage("Số tài khoản chỉ gồm 6–30 chữ số.");
        }
        verify(walletRepo, never()).lock(any());
        assertThat(service.request(userId, req(10_000, "123456")).getBankAccountNumber()).isEqualTo("123456");
        assertThat(service.request(userId, req(10_000, "1".repeat(30))).getBankAccountNumber()).hasSize(30);
    }

    /** Rút nhiều hơn số dư: báo thiếu số dư, số dư và tiền giữ không đổi. */
    @Test
    void withdrawingMoreThanTheBalanceIsRejectedAndNothingIsHeld() {
        assertThatThrownBy(() -> service.request(userId, req(30_000)))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code()).isEqualTo(ErrorCode.INSUFFICIENT_BALANCE);
        assertThat(wallet.getBalance()).isEqualTo(20_000);
        assertThat(wallet.getHeldBalance()).isZero();
        verify(ledger, never()).save(any());
    }

    /** Rút đúng bằng số dư: số dư về 0 (không âm), toàn bộ chuyển sang tiền giữ. */
    @Test
    void withdrawingTheWholeBalanceHoldsItAndLeavesZero() {
        WalletWithdrawal w = service.request(userId, req(20_000));
        assertThat(wallet.getBalance()).isZero();
        assertThat(wallet.getHeldBalance()).isEqualTo(20_000);
        assertThat(w.getStatus()).isEqualTo(WalletWithdrawal.Status.PENDING);
        assertThat(w.getBankAccountNumber()).isEqualTo("0123456789");
        assertThat(w.getBankAccountName()).isEqualTo("NGUYEN VAN A");
    }

    /** Dưới mức tối thiểu 10.000 đ bị từ chối trước khi đụng tới ví. */
    @Test
    void amountBelowTheMinimumIsRejectedBeforeTouchingTheWallet() {
        assertThatThrownBy(() -> service.request(userId, req(9_999)))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code()).isEqualTo(ErrorCode.VALIDATION_FAILED);
        verify(walletRepo, never()).lock(any());
    }

    /** HT8-05: rút toàn bộ số dư thì không áp mức tối thiểu, số tiền là đúng số dư lúc tạo yêu cầu. */
    @Test
    void withdrawAllTakesTheExactBalanceEvenBelowTheMinimum() {
        wallet.setBalance(3_500);
        WalletWithdrawal w = service.request(userId,
                new WithdrawalService.Request(0, true, "970436", "Vietcombank", "0123456789", "nguyen van a"));
        assertThat(w.getAmount()).isEqualTo(3_500);
        assertThat(wallet.getBalance()).isZero();
        assertThat(wallet.getHeldBalance()).isEqualTo(3_500);
        assertThatThrownBy(() -> service.request(userId,
                new WithdrawalService.Request(0, true, "970436", "Vietcombank", "0123456789", "nguyen van a")))
                .hasMessage("Ví không còn tiền để rút");
    }

    /** HT6-07: câu báo theo đúng việc đã xảy ra với yêu cầu. */
    @Test
    void handlingAClosedRequestSaysWhatHappened() {
        WalletWithdrawal w = service.request(userId, req(15_000));
        when(withdrawals.lock(w.getId())).thenReturn(Optional.of(w));
        service.cancel(userId, w.getId());
        assertThatThrownBy(() -> service.reject(w.getId(), "Sai tài khoản")).hasMessage("Khách đã tự hủy yêu cầu này");
        assertThatThrownBy(() -> service.cancel(userId, w.getId())).hasMessage("Bạn đã hủy yêu cầu này rồi");
        w.setStatus(WalletWithdrawal.Status.REJECTED);
        assertThatThrownBy(() -> service.reject(w.getId(), "Sai tài khoản")).hasMessage("Yêu cầu này đã bị từ chối");
        w.setStatus(WalletWithdrawal.Status.COMPLETED);
        assertThatThrownBy(() -> service.cancel(userId, w.getId())).hasMessage("Yêu cầu này đã được chuyển tiền");
    }

    /** Khách hủy yêu cầu đang chờ: tiền giữ trả lại số dư. */
    @Test
    void cancellingAPendingWithdrawalReleasesTheHeldMoney() {
        WalletWithdrawal w = service.request(userId, req(15_000));
        when(withdrawals.lock(w.getId())).thenReturn(Optional.of(w));
        service.cancel(userId, w.getId());
        assertThat(w.getStatus()).isEqualTo(WalletWithdrawal.Status.CANCELLED);
        assertThat(wallet.getBalance()).isEqualTo(20_000);
        assertThat(wallet.getHeldBalance()).isZero();
    }

    /** UAT G22: chủ nhận xử lý rồi thì khách không hủy được; chưa nhận thì chưa xác nhận chuyển khoản được. */
    @Test
    void theCustomerCannotCancelOnceTheOwnerStartedTheTransfer() {
        WalletWithdrawal w = service.request(userId, req(10_000));
        when(withdrawals.lock(w.getId())).thenReturn(Optional.of(w));
        assertThatThrownBy(() -> service.complete(w.getId(), UUID.randomUUID(), null)).hasMessageContaining("Nhận xử lý");
        w.setProcessingAt(Instant.parse("2026-12-05T04:00:00Z"));
        assertThatThrownBy(() -> service.cancel(userId, w.getId())).hasMessageContaining("đang chuyển khoản");
        assertThat(w.getStatus()).isEqualTo(WalletWithdrawal.Status.PENDING);
        assertThat(wallet.getHeldBalance()).isEqualTo(10_000);
    }
}
