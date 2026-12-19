package com.laundry.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.laundry.store.StoreHour;
import com.laundry.store.StoreService;
import com.laundry.store.StoreSettings;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class InsightServiceTest {

    @Test
    void notEnoughDataWithoutAnyRun() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        StoreService store = mock(StoreService.class);
        StoreSettings settings = mock(StoreSettings.class);
        when(store.settings()).thenReturn(settings);
        when(settings.zone()).thenReturn(ZoneId.of("Asia/Ho_Chi_Minh"));
        when(store.hours(StoreHour.Kind.OPEN)).thenReturn(List.of());
        when(jdbc.queryForObject(anyString(), eq(Timestamp.class), any(Object[].class))).thenReturn(null);
        Instant now = Instant.parse("2026-12-14T05:00:00Z");

        InsightService.Insights insights = new InsightService(jdbc, store, Clock.fixed(now, ZoneOffset.UTC)).insights();

        assertThat(insights.isEnoughData()).isFalse();
        assertThat(insights.getHistoryDays()).isZero();
        assertThat(insights.getHeatmap()).hasDimensions(7, 24);
        assertThat(insights.getPeakWindows()).isEmpty();
        assertThat(insights.getOffPeakWindows()).isEmpty();
        assertThat(insights.getAnomalies()).isEmpty();
        assertThat(insights.getMaintenance()).isEmpty();
        assertThat(insights.getMethod()).contains("200 lượt / 90 ngày");
    }
}
