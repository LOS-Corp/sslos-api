package com.laundry.issue;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** UAT N4: đếm yêu cầu "Máy lỗi" còn mở theo máy cho cả danh sách bằng một truy vấn. */
class OpenMachineFaultsTest {

    @Test
    void countsOnlyOpenMachineErrorReportsPerMachine() {
        IssueReportRepository repo = mock(IssueReportRepository.class, Mockito.CALLS_REAL_METHODS);
        UUID w2 = UUID.randomUUID(), w3 = UUID.randomUUID();
        Instant last = Instant.parse("2026-12-16T03:20:00Z");
        Mockito.doReturn(List.<Object[]>of(new Object[]{w2, 2L, last})).when(repo)
                .countByMachine(any(), any(), any(), anyCollection(), anyCollection());

        Map<UUID, IssueReportRepository.OpenMachineFaults> out = repo.openMachineFaults(List.of(w2, w3));

        assertThat(out).containsOnlyKeys(w2);
        assertThat(out.get(w2).getCount()).isEqualTo(2);
        assertThat(out.get(w2).getLastReportedAt()).isEqualTo(last);
        // Chỉ yêu cầu gửi cửa hàng: yêu cầu tới Quản trị viên cửa hàng không thấy, không đóng được (kiểm thử N4, L1).
        // Chỉ yêu cầu của khách (V9): máy lỗi nhân viên / chủ cửa hàng tự báo về cửa hàng không thành cờ "Khách báo lỗi".
        verify(repo).countByMachine(IssueReport.Category.MACHINE_ERROR, IssueReport.Target.STORE, IssueReport.ReporterRole.CUSTOMER,
                EnumSet.of(IssueReport.Status.OPEN, IssueReport.Status.IN_PROGRESS), List.of(w2, w3));
    }

    @Test
    void noMachinesMeansNoQuery() {
        IssueReportRepository repo = mock(IssueReportRepository.class, Mockito.CALLS_REAL_METHODS);
        assertThat(repo.openMachineFaults(List.of())).isEmpty();
        verify(repo, never()).countByMachine(any(), any(), any(), anyCollection(), anyCollection());
    }
}
