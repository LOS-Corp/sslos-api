package com.laundry.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.laundry.store.StoreService;
import com.laundry.store.StoreSettings;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

/** UAT OWN-05: báo cáo đối chiếu được với Đơn hàng / Giao dịch. */
class ReportTotalsTest {

    @Test
    void averageCountsOnlyOrdersThatPaidInThePeriod() {
        // 951.000 đ từ 19 đơn có thu tiền; 22 đơn tạo trong kỳ gồm cả đơn hủy / không đến không được chia.
        assertThat(ReportController.averagePerPaidOrder(951_000, 19)).isEqualTo(50_053);
        assertThat(ReportController.averagePerPaidOrder(0, 0)).isZero();
    }

    @Test
    void transactionsDefaultToTheSame30DaysAsTheRevenueReport() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        StoreService store = mock(StoreService.class);
        StoreSettings settings = mock(StoreSettings.class);
        when(store.settings()).thenReturn(settings);
        ZoneId zone = ZoneId.of("Asia/Ho_Chi_Minh");
        when(settings.zone()).thenReturn(zone);
        Clock clock = Clock.fixed(Instant.parse("2026-12-11T18:00:00Z"), ZoneOffset.UTC); // 12/12 01:00 giờ cửa hàng
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(Object[].class))).thenReturn(0L);

        new ReportController(jdbc, store, clock).payments(null, null, null, 0, 50);

        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).queryForObject(anyString(), eq(Long.class), args.capture());
        assertThat(args.getValue()[0]).isEqualTo(Timestamp.from(LocalDate.of(2026, 11, 13).atStartOfDay(zone).toInstant()));
        assertThat(args.getValue()[1]).isEqualTo(Timestamp.from(LocalDate.of(2026, 12, 13).atStartOfDay(zone).toInstant()));
    }
}
