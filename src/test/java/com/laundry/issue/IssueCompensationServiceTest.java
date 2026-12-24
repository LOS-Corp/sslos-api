package com.laundry.issue;

import com.laundry.attachment.AttachmentService;
import com.laundry.audit.AuditService;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import com.laundry.payment.PaymentRepository;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import com.laundry.store.StoreService;
import com.laundry.store.StoreSettings;
import com.laundry.user.UserRepository;
import com.laundry.wallet.Wallet;
import com.laundry.wallet.WalletRepository;
import com.laundry.wallet.WalletService;
import com.laundry.wallet.WalletTransaction;
import com.laundry.wallet.WalletTransactionRepository;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A2: chủ cửa hàng ghi một khoản hoàn tiền / bồi thường trên phiếu báo lỗi. Dùng WalletService thật trên kho dữ liệu giả để
 * kiểm cả số dư lẫn dòng sổ cái COMPENSATION.
 */
class IssueCompensationServiceTest {

    static final Instant NOW = Instant.parse("2026-12-22T03:00:00Z");

    final UUID owner = UUID.randomUUID();
    final UUID customer = UUID.randomUUID();
    final Wallet wallet = new Wallet();
    final StoreSettings settings = new StoreSettings();

    final IssueReportRepository issues = mock(IssueReportRepository.class);
    final IssueCompensationRepository compensations = mock(IssueCompensationRepository.class);
    final PaymentRepository payments = mock(PaymentRepository.class);
    final StoreService store = mock(StoreService.class);
    final UserRepository users = mock(UserRepository.class);
    final WalletRepository walletRepo = mock(WalletRepository.class);
    final WalletTransactionRepository ledger = mock(WalletTransactionRepository.class);
    final AttachmentService attachments = mock(AttachmentService.class);
    final NotificationService notifications = mock(NotificationService.class);
    final AuditService audit = mock(AuditService.class);
    final com.laundry.order.MachineSwitchService runs = mock(com.laundry.order.MachineSwitchService.class);
    final IssueCompensationService service = new IssueCompensationService(issues, compensations, payments, store, users,
            new WalletService(walletRepo, ledger), attachments, notifications, audit, Clock.fixed(NOW, ZoneOffset.UTC), runs);

    IssueCompensationServiceTest() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new Actor.User(owner, "Chủ", Set.of(Role.OWNER)), null, List.of()));
        wallet.setUserId(customer);
        when(walletRepo.lock(customer)).thenReturn(Optional.of(wallet));
        when(ledger.findByIdempotencyKey(anyString())).thenReturn(Optional.empty());
        when(ledger.save(any(WalletTransaction.class))).thenAnswer(i -> i.getArgument(0));
        when(compensations.saveAndFlush(any(IssueCompensation.class))).thenAnswer(i -> i.getArgument(0));
        when(store.settings()).thenReturn(settings);
    }

    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }

    private IssueReport ticket(IssueReport.Category category, UUID reporter, UUID orderId) {
        IssueReport r = new IssueReport();
        r.setCategory(category);
        r.setReporterId(reporter);
        r.setReporterRole(IssueReport.ReporterRole.CUSTOMER);
        r.setTarget(IssueReport.Target.STORE);
        r.setOrderId(orderId);
        r.setDescription("Máy không chạy, xin hoàn tiền");
        when(issues.lock(r.getId())).thenReturn(Optional.of(r));
        return r;
    }

    private static IssueCompensationService.Request wallet(long amount) {
        return new IssueCompensationService.Request(amount, IssueCompensation.Method.WALLET, "Máy W-1 lỗi giữa chừng", null, null);
    }

    private static IssueCompensationService.Request transfer(long amount, String reference) {
        return new IssueCompensationService.Request(amount, IssueCompensation.Method.BANK_TRANSFER, "Đã chuyển khoản trả khách",
                reference, null);
    }

    private static void assertError(ThrowingCallable call, ErrorCode code, String message) {
        assertThatThrownBy(call).isInstanceOf(BusinessException.class).hasMessage(message)
                .extracting("code").isEqualTo(code);
    }

    /** (a) Cộng ví: số dư tăng đúng số tiền, sổ cái COMPENSATION trỏ về khoản bồi thường; phiếu thành Đã xử lý; khách được báo. */
    @Test
    void walletCreditsTheBalanceWithALinkedLedgerEntryAndResolvesTheTicket() {
        UUID order = UUID.randomUUID();
        IssueReport r = ticket(IssueReport.Category.REFUND, customer, order);
        when(payments.capturedTotal(order)).thenReturn(30_000L);

        service.compensate(r.getId(), wallet(30_000));

        ArgumentCaptor<IssueCompensation> saved = ArgumentCaptor.forClass(IssueCompensation.class);
        verify(compensations).saveAndFlush(saved.capture());
        IssueCompensation c = saved.getValue();
        assertThat(c.getIssueId()).isEqualTo(r.getId());
        assertThat(c.getDecidedBy()).isEqualTo(owner);
        assertThat(c.getDecidedAt()).isEqualTo(NOW);
        assertThat(c.getTransferReference()).isNull();

        assertThat(wallet.getBalance()).isEqualTo(30_000);
        ArgumentCaptor<WalletTransaction> entry = ArgumentCaptor.forClass(WalletTransaction.class);
        verify(ledger).save(entry.capture());
        assertThat(entry.getValue().getEntryType()).isEqualTo(WalletTransaction.Type.COMPENSATION);
        assertThat(entry.getValue().getAmount()).isEqualTo(30_000);
        assertThat(entry.getValue().getClaimId()).isEqualTo(c.getId());
        assertThat(entry.getValue().getUserId()).isEqualTo(customer);

        assertThat(r.getStatus()).isEqualTo(IssueReport.Status.RESOLVED);
        assertThat(r.getResponse()).isEqualTo("Máy W-1 lỗi giữa chừng");
        assertThat(r.getHandledBy()).isEqualTo(owner);
        assertThat(r.getResolvedAt()).isEqualTo(NOW);
        verify(audit).user(eq("ISSUE_UPDATED"), eq("issue_report"), eq(r.getId().toString()), eq("Máy W-1 lỗi giữa chừng"),
                any(), any());
        verify(audit).user(eq(IssueCompensationService.AUDIT_ACTION), eq("issue_report"), eq(r.getId().toString()),
                eq("Máy W-1 lỗi giữa chừng"), isNull(), eq(Map.of("amount", 30_000L, "method", "WALLET", "reference", "")));
        verify(notifications).enqueue(eq(Notification.Type.COMPENSATION_CREDITED), eq(order), eq(customer),
                eq("Cửa hàng đã cộng 30.000 đ vào ví"), eq("Máy W-1 lỗi giữa chừng"), isNull(), anyString());
    }

    /** Phiếu đã có câu trả lời thì giữ câu trả lời đó. */
    @Test
    void anExistingReplyIsKept() {
        IssueReport r = ticket(IssueReport.Category.OTHER, customer, null);
        r.setResponse("Cửa hàng đang kiểm tra");
        service.compensate(r.getId(), wallet(5_000));
        assertThat(r.getResponse()).isEqualTo("Cửa hàng đang kiểm tra");
    }

    /** (b) Mỗi phiếu đúng một khoản: lần hai 409, ví không đổi. */
    @Test
    void aSecondCompensationIsAConflict() {
        IssueReport r = ticket(IssueReport.Category.REFUND, customer, null);
        when(compensations.existsByIssueId(r.getId())).thenReturn(true);
        assertError(() -> service.compensate(r.getId(), wallet(10_000)), ErrorCode.CONFLICT, IssueCompensationService.ALREADY);
        verify(ledger, never()).save(any());
    }

    /** Phiếu đã từ chối và phiếu cửa hàng tự gửi (máy lỗi) không ghi được. */
    @Test
    void rejectedOrStaffTicketsCannotBeCompensated() {
        IssueReport rejected = ticket(IssueReport.Category.REFUND, customer, null);
        rejected.setStatus(IssueReport.Status.REJECTED);
        assertThatThrownBy(() -> service.compensate(rejected.getId(), wallet(10_000))).hasMessageContaining("đã từ chối");

        IssueReport staff = ticket(IssueReport.Category.MACHINE_ERROR, UUID.randomUUID(), null);
        staff.setReporterRole(IssueReport.ReporterRole.STAFF);
        assertThatThrownBy(() -> service.compensate(staff.getId(), wallet(10_000))).hasMessageContaining("yêu cầu của khách");

        IssueReport admin = ticket(IssueReport.Category.APP, customer, null);
        admin.setTarget(IssueReport.Target.ADMIN);
        assertError(() -> service.compensate(admin.getId(), wallet(10_000)), ErrorCode.NOT_FOUND, "Không tìm thấy báo lỗi");
    }

    /** TK-21: khách đã xóa tài khoản thì không cộng tiền vào ví không ai mở được; chuyển khoản tay thì được. */
    @Test
    void aDeletedAccountMustUseABankTransfer() {
        IssueReport r = ticket(IssueReport.Category.REFUND, customer, null);
        when(users.deleted(customer)).thenReturn(true);
        assertError(() -> service.compensate(r.getId(), wallet(10_000)), ErrorCode.VALIDATION_FAILED,
                IssueCompensationService.DELETED_NO_WALLET);
        assertThat(wallet.getBalance()).isZero();
        service.compensate(r.getId(), transfer(10_000, "FT2612220002"));
        verify(compensations).saveAndFlush(any(IssueCompensation.class));
    }

    /** (c) Khách kiosk không có tài khoản: không cộng ví được, chuyển khoản tay thì được (không báo ai). */
    @Test
    void kioskTicketsMustUseABankTransfer() {
        IssueReport r = ticket(IssueReport.Category.REFUND, null, null);
        r.setContactPhone("+84912345678");
        assertError(() -> service.compensate(r.getId(), wallet(10_000)), ErrorCode.VALIDATION_FAILED,
                IssueCompensationService.KIOSK_NO_WALLET);

        assertError(() -> service.compensate(r.getId(), transfer(10_000, "  ")), ErrorCode.VALIDATION_FAILED,
                "Nhập mã giao dịch chuyển khoản");

        service.compensate(r.getId(), transfer(10_000, " FT2612220001 "));
        ArgumentCaptor<IssueCompensation> saved = ArgumentCaptor.forClass(IssueCompensation.class);
        verify(compensations).saveAndFlush(saved.capture());
        assertThat(saved.getValue().getMethod()).isEqualTo(IssueCompensation.Method.BANK_TRANSFER);
        assertThat(saved.getValue().getTransferReference()).isEqualTo("FT2612220001");
        assertThat(r.getStatus()).isEqualTo(IssueReport.Status.RESOLVED);
        verify(ledger, never()).save(any());
        verify(notifications, never()).enqueue(any(), any(), any(), anyString(), anyString(), any(), anyString());
    }

    /** Chuyển khoản cho khách có tài khoản: báo kèm mã giao dịch; chứng từ phải thuộc đúng phiếu. */
    @Test
    void aBankTransferTellsTheCustomerTheReferenceAndChecksTheProof() {
        IssueReport r = ticket(IssueReport.Category.PAYMENT, customer, null);
        UUID proof = UUID.randomUUID();
        service.compensate(r.getId(), new IssueCompensationService.Request(20_000L, IssueCompensation.Method.BANK_TRANSFER,
                "Trả lại tiền chuyển dư", "FT1", proof));
        verify(attachments).requireOwned(proof, "ISSUE_COMPENSATION", r.getId());
        verify(notifications).enqueue(eq(Notification.Type.ISSUE_UPDATED), isNull(), eq(customer),
                eq("Cửa hàng đã chuyển khoản 20.000 đ"), eq("Mã giao dịch: FT1. Trả lại tiền chuyển dư"), isNull(), anyString());
    }

    /** (d) Trần: tiền đã trả của đơn; giặt hộ nhân hệ số (0 coi như 1); trừ phần đã hoàn ở phiếu khác của cùng đơn. */
    @Test
    void theAmountIsCappedByWhatTheOrderPaid() {
        UUID order = UUID.randomUUID();
        when(payments.capturedTotal(order)).thenReturn(150_000L);

        IssueReport refund = ticket(IssueReport.Category.REFUND, customer, order);
        assertError(() -> service.compensate(refund.getId(), wallet(150_001)), ErrorCode.VALIDATION_FAILED,
                "Tối đa 150.000 đ (tiền đã trả của đơn)");

        IssueReport laundry = ticket(IssueReport.Category.LAUNDRY, customer, order);
        settings.setLaundryCompensationMultiplier(3);
        assertError(() -> service.compensate(laundry.getId(), wallet(450_001)), ErrorCode.VALIDATION_FAILED,
                "Tối đa 450.000 đ (3 × tiền đã trả của đơn)");
        settings.setLaundryCompensationMultiplier(0);
        assertError(() -> service.compensate(laundry.getId(), wallet(150_001)), ErrorCode.VALIDATION_FAILED,
                "Tối đa 150.000 đ (tiền đã trả của đơn)");

        when(compensations.sumByOrderId(order)).thenReturn(100_000L);
        assertError(() -> service.compensate(refund.getId(), wallet(50_001)), ErrorCode.VALIDATION_FAILED,
                "Tối đa 50.000 đ (tiền đã trả của đơn, trừ 100.000 đ đã hoàn ở phiếu khác)");
        verify(ledger, never()).save(any());

        service.compensate(refund.getId(), wallet(50_000));
        assertThat(wallet.getBalance()).isEqualTo(50_000);
    }

    /** Không gắn đơn: không trần. Ghi chú bắt buộc, số tiền phải dương. */
    @Test
    void noOrderMeansNoCapButANoteAndAPositiveAmountAreRequired() {
        IssueReport r = ticket(IssueReport.Category.SERVICE, customer, null);
        assertError(() -> service.compensate(r.getId(), new IssueCompensationService.Request(10_000L,
                IssueCompensation.Method.WALLET, " ", null, null)), ErrorCode.REASON_REQUIRED, ErrorCode.REASON_REQUIRED.message());
        assertError(() -> service.compensate(r.getId(), wallet(0)), ErrorCode.VALIDATION_FAILED, "Số tiền phải lớn hơn 0");
        service.compensate(r.getId(), wallet(2_000_000));
        assertThat(wallet.getBalance()).isEqualTo(2_000_000);
        verify(payments, never()).capturedTotal(any());
    }
}
