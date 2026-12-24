package com.laundry.user;

import com.laundry.audit.AuditService;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.notification.EmailContent;
import com.laundry.notification.EmailSender;
import com.laundry.order.BookingService;
import com.laundry.order.BookingSupport;
import com.laundry.security.Role;
import com.laundry.user.AccountDeletionService.Reason;
import com.laundry.user.AccountDeletionStore.OrderRef;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** TK-21: từng điều kiện chưa cho xóa, và những gì đổi khi xóa. */
class AccountDeletionServiceTest {

    static final Instant NOW = Instant.parse("2026-12-22T03:00:00Z");
    static final String PASSWORD = "Abcdef12@";

    final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(4);
    final UserRepository users = mock(UserRepository.class);
    final UserService userService = mock(UserService.class);
    final AccountDeletionStore store = mock(AccountDeletionStore.class);
    final BookingService booking = mock(BookingService.class);
    final BookingSupport schedule = mock(BookingSupport.class);
    final AuditService audit = mock(AuditService.class);
    final EmailSender email = mock(EmailSender.class);
    final AccountDeletionService service = new AccountDeletionService(users, userService, store, booking, schedule, encoder,
            audit, email, Clock.fixed(NOW, ZoneOffset.UTC));
    final User user = new User();
    final UUID id = user.getId();

    @BeforeEach
    void cleanAccount() {
        user.setFullName("Nguyễn An");
        user.setEmail("an@gmail.com");
        user.setPhone("+84987650001");
        user.setPasswordHash(encoder.encode(PASSWORD));
        user.setEmailVerifiedAt(NOW);
        user.setLastLoginAt(NOW);
        user.getRoles().add(Role.CUSTOMER);
        when(userService.get(id)).thenReturn(user);
        when(store.wallet(id)).thenReturn(new long[]{0, 0});
        penalty(false);
    }

    private void penalty(boolean active) {
        when(booking.terms(id)).thenReturn(new BookingService.BookingTerms(20, 1000, 2000, active,
                active ? Instant.parse("2026-12-30T03:15:00Z") : null, 0, 3, 90, 30));
    }

    private static OrderRef order(String service, String status) {
        return new OrderRef(UUID.randomUUID(), "ABC234", service, status);
    }

    /** Kiểm trước báo đúng một việc này; xóa thì bị từ chối với cùng danh sách và không đổi gì. */
    private AccountDeletionService.Blocker onlyBlocker(Reason reason) {
        AccountDeletionService.Check check = service.check(id);
        assertThat(check.isAllowed()).isFalse();
        assertThat(check.getBlockers()).extracting(AccountDeletionService.Blocker::getCode).containsExactly(reason);
        BusinessException e = catchThrowableOfType(BusinessException.class, () -> service.delete(id, PASSWORD));
        assertThat(e.code()).isEqualTo(ErrorCode.ACCOUNT_DELETE_BLOCKED);
        assertThat(e.details()).containsEntry("blockers", check.getBlockers());
        untouched();
        return check.getBlockers().get(0);
    }

    private void untouched() {
        assertThat(user.isDeleted()).isFalse();
        assertThat(user.getEmail()).isEqualTo("an@gmail.com");
        verify(store, never()).erase(any());
        verify(userService, never()).endSessions(any());
        verify(email, never()).sendAsync(any(), any());
    }

    @Test
    void anOpenOrderBlocks() {
        OrderRef hold = order("WASH", "HOLD");
        when(store.openOrders(id)).thenReturn(List.of(hold));
        AccountDeletionService.Blocker b = onlyBlocker(Reason.OPEN_ORDER);
        assertThat(b.getMessage()).isEqualTo("Đơn ABC234 đang chờ thanh toán.");
        assertThat(b.getOrderId()).isEqualTo(hold.getId());
        assertThat(b.getOrderCode()).isEqualTo("ABC234");
    }

    @Test
    void laundryNotPickedUpBlocks() {
        when(store.openOrders(id)).thenReturn(List.of(order("LAUNDRY", "IN_PROGRESS")));
        assertThat(onlyBlocker(Reason.OPEN_ORDER).getMessage()).isEqualTo("Đơn giặt hộ ABC234 chưa xong hoặc bạn chưa lấy đồ.");
    }

    @Test
    void aFoundItemBlocks() {
        when(store.foundItemOrders(id)).thenReturn(List.of(order("WASH", "COMPLETED")));
        onlyBlocker(Reason.FOUND_ITEM);
    }

    @Test
    void aLockerStillHoldingItemsBlocks() {
        when(store.closedOrdersInLocker(id)).thenReturn(List.of(order("LAUNDRY", "CANCELLED")));
        onlyBlocker(Reason.LOCKER_ITEM);
    }

    @Test
    void moneyTheStoreStillHasToReturnBlocks() {
        OrderRef o = order("WASH", "EXPIRED");
        when(store.unreturnedPaymentOrders(id)).thenReturn(List.of(o));
        when(store.unreturnedAmount(o.getId())).thenReturn(20_000L);
        AccountDeletionService.Blocker b = onlyBlocker(Reason.REFUND_PENDING);
        // L1B-01: cùng số tiền và cùng việc phải làm với biên nhận ở thẻ đơn.
        assertThat(b.getMessage()).startsWith("Đơn ABC234 còn 20.000").endsWith("không được ghi nhận, cửa hàng chưa trả lại bạn."
                + " Cửa hàng sẽ chuyển trả khi bạn gửi yêu cầu.");
        assertThat(b.getOrderId()).isEqualTo(o.getId());
    }

    @Test
    void moneyInTheWalletBlocks() {
        when(store.wallet(id)).thenReturn(new long[]{20_000, 0});
        assertThat(onlyBlocker(Reason.WALLET_BALANCE).getMessage()).startsWith("Ví còn 20.000");
    }

    @Test
    void aPendingWithdrawalBlocksAndIsReportedOnce() {
        when(store.wallet(id)).thenReturn(new long[]{0, 50_000});
        when(store.pendingWithdrawals(id)).thenReturn(50_000L);
        onlyBlocker(Reason.WITHDRAWAL_PENDING);
    }

    @Test
    void anOpenTicketBlocks() {
        when(store.openTickets(id)).thenReturn(2L);
        assertThat(onlyBlocker(Reason.OPEN_TICKET).getMessage()).contains("2 yêu cầu");
    }

    @Test
    void aBookingBanBlocksUntilItEnds() {
        user.setBookingBannedUntil(NOW.plusSeconds(3600));
        user.setBookingBanReason("Không đến nhiều lần");
        assertThat(onlyBlocker(Reason.BOOKING_BANNED).getMessage()).contains("11:00 22/12/2026");
        user.setBookingBannedUntil(NOW.minusSeconds(1));
        assertThat(service.check(id).isAllowed()).isTrue();
    }

    @Test
    void aViolationPenaltyBlocks() {
        penalty(true);
        assertThat(onlyBlocker(Reason.VIOLATION_PENALTY).getMessage()).contains("tới 10:15 30/12/2026");
    }

    @Test
    void everyReasonIsListed() {
        when(store.openOrders(id)).thenReturn(List.of(order("WASH", "HOLD"), order("WASH", "CONFIRMED")));
        when(store.wallet(id)).thenReturn(new long[]{1_000, 0});
        when(store.openTickets(id)).thenReturn(1L);
        penalty(true);
        assertThat(service.check(id).getBlockers()).extracting(AccountDeletionService.Blocker::getCode)
                .containsExactly(Reason.OPEN_ORDER, Reason.OPEN_ORDER, Reason.WALLET_BALANCE, Reason.OPEN_TICKET,
                        Reason.VIOLATION_PENALTY);
    }

    @Test
    void aWrongPasswordChangesNothing() {
        BusinessException e = catchThrowableOfType(BusinessException.class, () -> service.delete(id, "Sai12345@"));
        assertThat(e.code()).isEqualTo(ErrorCode.WRONG_PASSWORD);
        untouched();
    }

    @Test
    void anAccountWithAnyStoreRoleIsRefused() {
        for (Role role : List.of(Role.STAFF, Role.OWNER, Role.ADMIN)) {
            user.getRoles().clear();
            user.getRoles().add(Role.CUSTOMER);
            user.getRoles().add(role);
            assertThat(catchThrowableOfType(BusinessException.class, () -> service.check(id)).code()).isEqualTo(ErrorCode.FORBIDDEN);
            assertThat(catchThrowableOfType(BusinessException.class, () -> service.delete(id, PASSWORD)).code())
                    .isEqualTo(ErrorCode.FORBIDDEN);
        }
        untouched();
    }

    @Test
    void deletingLeavesNoPersonalDataAndTellsTheOldAddress() {
        user.setBookingBannedUntil(NOW.minusSeconds(1));
        user.setBookingBanReason("Cũ");
        user.setBookingBannedBy(UUID.randomUUID());
        when(users.existsByPhone(anyString())).thenReturn(true, false); // số giữ chỗ đầu tiên đã có người dùng

        service.delete(id, PASSWORD);

        InOrder locks = inOrder(schedule, users, store, userService);
        locks.verify(schedule).lockSchedule();
        locks.verify(users).lockRow(id);
        locks.verify(store).openOrders(id);
        locks.verify(userService).endSessions(user);
        locks.verify(users).saveAndFlush(user);
        locks.verify(store).erase(id);

        assertThat(user.getFullName()).isEqualTo("Tài khoản đã xóa");
        assertThat(user.getEmail()).isNull();
        assertThat(user.getPhone()).isNull();
        assertThat(user.getDeletedAt()).isEqualTo(NOW);
        assertThat(user.getStatus()).isEqualTo(User.Status.DISABLED);
        assertThat(encoder.matches(PASSWORD, user.getPasswordHash())).isFalse();
        assertThat(user.getEmailVerifiedAt()).isNull();
        assertThat(user.getLastLoginAt()).isNull();
        assertThat(user.getBookingBannedUntil()).isNull();
        assertThat(user.getBookingBanReason()).isNull();
        assertThat(user.getBookingBannedBy()).isNull();
        // Nhật ký chỉ có mã tài khoản, không tên, email, số điện thoại.
        verify(audit).user(eq("USER_DELETED"), eq("user"), eq(id.toString()), eq("Khách tự xóa tài khoản"), isNull(), isNull());

        ArgumentCaptor<EmailContent> sent = ArgumentCaptor.forClass(EmailContent.class);
        verify(email).sendAsync(eq("an@gmail.com"), sent.capture());
        assertThat(sent.getValue().getText()).contains("Nguyễn An", "đã được xóa lúc 10:00, 22/12/2026");

        assertThat(catchThrowableOfType(BusinessException.class, () -> service.delete(id, PASSWORD)).code())
                .isEqualTo(ErrorCode.ACCOUNT_DELETED);
    }
}
