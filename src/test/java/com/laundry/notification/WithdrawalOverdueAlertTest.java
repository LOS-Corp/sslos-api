package com.laundry.notification;

import com.laundry.device.DeviceRepository;
import com.laundry.device.link.DeviceLinkHub;
import com.laundry.locker.LockerRepository;
import com.laundry.machine.MachineRepository;
import com.laundry.report.InsightService;
import com.laundry.security.Role;
import com.laundry.wallet.WalletWithdrawal;
import com.laundry.wallet.WalletWithdrawalRepository;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * (7) Rút ví quá hạn 3 ngày làm việc: job 7:15 nhắc chủ cửa hàng, khóa chống trùng theo ngày (giờ cửa hàng) nên chạy lại trong
 * ngày không tạo tin mới, sang ngày sau nhắc tiếp cho tới khi xử lý.
 */
class WithdrawalOverdueAlertTest {

    // 07:15 ngày 22/12 giờ Việt Nam
    static final Instant MORNING = Instant.parse("2026-12-22T00:15:00Z");

    final NotificationService notifications = mock(NotificationService.class);
    final WalletWithdrawalRepository withdrawals = mock(WalletWithdrawalRepository.class);
    final WalletWithdrawal w = new WalletWithdrawal();

    WithdrawalOverdueAlertTest() {
        w.setAmount(50_000);
        w.setBankName("Vietcombank");
        w.setStatus(WalletWithdrawal.Status.PENDING);
        w.setDueAt(Instant.parse("2026-12-19T03:00:00Z"));
    }

    private StaffAlertJobs jobs(Instant now) {
        return new StaffAlertJobs(mock(DeviceRepository.class), mock(DeviceLinkHub.class), mock(MachineRepository.class),
                mock(LockerRepository.class), mock(InsightService.class), withdrawals, notifications,
                Clock.fixed(now, ZoneOffset.UTC));
    }

    @Test
    void overdueRequestsRemindTheOwnerOncePerDay() {
        when(withdrawals.findByStatusAndDueAtBeforeOrderByDueAtAsc(WalletWithdrawal.Status.PENDING, MORNING)).thenReturn(List.of(w));
        jobs(MORNING).withdrawalOverdue();
        verify(notifications).notifyRole(eq(Set.of(Role.OWNER)), eq(Notification.Type.WITHDRAWAL_REQUESTED),
                eq("Rút ví 50.000 đ quá hạn từ 19/12"), anyString(), eq("/approvals"), eq(NotificationService.HIGH),
                eq("withdrawal-overdue:" + w.getId() + ":2026-12-22"));

        Instant nextDay = MORNING.plusSeconds(24 * 3600);
        when(withdrawals.findByStatusAndDueAtBeforeOrderByDueAtAsc(WalletWithdrawal.Status.PENDING, nextDay)).thenReturn(List.of(w));
        jobs(nextDay).withdrawalOverdue();
        verify(notifications).notifyRole(eq(Set.of(Role.OWNER)), eq(Notification.Type.WITHDRAWAL_REQUESTED), anyString(),
                anyString(), eq("/approvals"), eq(NotificationService.HIGH), eq("withdrawal-overdue:" + w.getId() + ":2026-12-23"));
    }

    /** Ngày theo giờ cửa hàng: 23:30 UTC ngày 22 đã là 06:30 ngày 23 ở Việt Nam. */
    @Test
    void theDayKeyFollowsTheStoreTimezone() {
        Instant lateUtc = Instant.parse("2026-12-22T23:30:00Z");
        when(withdrawals.findByStatusAndDueAtBeforeOrderByDueAtAsc(WalletWithdrawal.Status.PENDING, lateUtc)).thenReturn(List.of(w));
        jobs(lateUtc).withdrawalOverdue();
        verify(notifications).notifyRole(eq(Set.of(Role.OWNER)), eq(Notification.Type.WITHDRAWAL_REQUESTED), anyString(),
                anyString(), eq("/approvals"), eq(NotificationService.HIGH), eq("withdrawal-overdue:" + w.getId() + ":2026-12-23"));
    }
}
