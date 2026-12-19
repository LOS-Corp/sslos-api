package com.laundry.report;

import com.laundry.store.StoreDtos.HourView;
import com.laundry.store.StoreHour;
import com.laundry.store.StoreService;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Gợi ý vận hành cho chủ cửa hàng bằng thống kê minh bạch trên lịch sử lượt máy (không phải mô hình AI): tải dữ liệu rồi
 * giao cho {@link InsightRules}. Nguồn lượt dùng chung với báo cáo doanh thu ({@link ReportSql#RUNS}: lượt khách tự giặt
 * và mẻ giặt hộ).
 */
@Service
@RequiredArgsConstructor
public class InsightService {

    private static final String RUNS = ReportSql.RUNS;

    private final JdbcTemplate jdbc;
    private final StoreService store;
    private final Clock clock;

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Insights {
        private final Instant generatedAt;
        private final String timezone;
        private final Instant historyFrom;
        private final Instant historyTo;
        private final long historyDays;
        private final boolean enoughData;
        private final String method;
        private final int maintenanceRunsThreshold;
        private final int maintenanceDaysThreshold;
        /** 7 hàng (thứ Hai → Chủ nhật) × 24 cột giờ, % thời gian máy chạy, làm tròn 1 chữ số. */
        private final double[][] heatmap;
        private final List<InsightRules.Window> peakWindows;
        private final List<InsightRules.Window> offPeakWindows;
        private final List<InsightRules.MaintenanceSuggestion> maintenance;
        private final List<InsightRules.Anomaly> anomalies;

        public Insights(Instant generatedAt, String timezone, Instant historyFrom, Instant historyTo, long historyDays,
                        boolean enoughData, String method, int maintenanceRunsThreshold, int maintenanceDaysThreshold,
                        double[][] heatmap, List<InsightRules.Window> peakWindows,
                        List<InsightRules.Window> offPeakWindows, List<InsightRules.MaintenanceSuggestion> maintenance,
                        List<InsightRules.Anomaly> anomalies) {
            this.generatedAt = generatedAt;
            this.timezone = timezone;
            this.historyFrom = historyFrom;
            this.historyTo = historyTo;
            this.historyDays = historyDays;
            this.enoughData = enoughData;
            this.method = method;
            this.maintenanceRunsThreshold = maintenanceRunsThreshold;
            this.maintenanceDaysThreshold = maintenanceDaysThreshold;
            this.heatmap = heatmap;
            this.peakWindows = peakWindows;
            this.offPeakWindows = offPeakWindows;
            this.maintenance = maintenance;
            this.anomalies = anomalies;
        }
    }

    @Transactional(readOnly = true)
    public Insights insights() {
        Instant now = clock.instant();
        ZoneId zone = store.settings().zone();
        Instant windowStart = now.minus(Duration.ofDays(7L * InsightRules.HISTORY_WEEKS));

        Timestamp firstRun = jdbc.queryForObject("select min(started_at) from " + RUNS + " where started_at >= ?",
                Timestamp.class, Timestamp.from(windowStart));
        Instant historyFrom = firstRun == null ? now : firstRun.toInstant();
        long historyDays = Math.max(0, Duration.between(historyFrom, now).toDays());

        List<InsightRules.Run> runs = jdbc.query("select machine_id, status, started_at, finished_at, expected_end_at,"
                + " cycle_minutes, stopped_by_customer from " + RUNS + "\n"
                + "where started_at >= ? and started_at <= ?\n", new RowMapper<InsightRules.Run>() {
            @Override
            public InsightRules.Run mapRow(ResultSet rs, int rowNum) throws SQLException {
                return new InsightRules.Run(rs.getObject(1, UUID.class), rs.getString(2), instant(rs.getTimestamp(3)),
                        instant(rs.getTimestamp(4)), instant(rs.getTimestamp(5)), rs.getInt(6), rs.getBoolean(7));
            }
        }, Timestamp.from(windowStart), Timestamp.from(now));
        List<InsightRules.MachineFacts> machines = machines(now);
        boolean enoughData = historyDays >= InsightRules.MIN_HISTORY_DAYS && !runs.isEmpty();

        Map<Integer, boolean[]> open = InsightRules.openHours(openSlots());
        double[][] util = InsightRules.utilization(runs, machines.size(), historyFrom, now, zone);
        Instant[] slot = InsightRules.quietestWindow(util, open, now, zone);
        List<InsightRules.Window> peak = enoughData ? InsightRules.windows(util, open, false)
                : Collections.<InsightRules.Window>emptyList();
        List<InsightRules.Window> offPeak = enoughData ? InsightRules.windows(util, open, true)
                : Collections.<InsightRules.Window>emptyList();
        List<InsightRules.Anomaly> anomalies = enoughData ? InsightRules.anomalies(runs, machines, now, zone)
                : Collections.<InsightRules.Anomaly>emptyList();

        int weeks = (int) Math.min(InsightRules.HISTORY_WEEKS, Math.max(1, Math.round(historyDays / 7.0)));
        String method = "Thống kê lịch sử " + weeks + " tuần: hiệu suất theo thứ và giờ, ngưỡng "
                + InsightRules.MAINTENANCE_RUNS + " lượt / " + InsightRules.MAINTENANCE_DAYS
                + " ngày kể từ lần bảo trì, độ lệch so với thường lệ của từng máy";
        return new Insights(now, zone.getId(), historyFrom, now, historyDays, enoughData, method,
                InsightRules.MAINTENANCE_RUNS, InsightRules.MAINTENANCE_DAYS, InsightRules.round1(util), peak, offPeak,
                InsightRules.maintenance(machines, now, slot), anomalies);
    }

    /** Máy chưa thanh lý, kèm lần bảo trì đã xong gần nhất (lịch đã hủy không tính), số lượt kể từ đó, gián đoạn 30 ngày. */
    private List<InsightRules.MachineFacts> machines(Instant now) {
        Timestamp nowTs = Timestamp.from(now);
        Timestamp since30 = Timestamp.from(now.minus(Duration.ofDays(30)));
        return jdbc.query("select m.id, m.code, m.display_name, m.machine_type, m.admin_status, m.commissioned_at,"
                + " m.created_at, lm.last_maint,\n"
                + "       (select count(*) from " + RUNS + " where runs.machine_id = m.id\n"
                + "          and runs.started_at >= coalesce(lm.last_maint, m.commissioned_at, m.created_at)),\n"
                + "       (select count(*) from " + RUNS + " where runs.machine_id = m.id\n"
                + "          and runs.status = 'INTERRUPTED' and runs.started_at >= ?)\n"
                + "from machines m\n"
                + "left join lateral (select max(r.ends_at) last_maint from machine_reservations r\n"
                + "    where r.machine_id = m.id and r.kind = 'MAINTENANCE' and r.active and r.ends_at <= ?) lm on true\n"
                + "where m.admin_status <> 'RETIRED'\n"
                + "order by m.machine_type desc, m.display_order, m.code\n", new RowMapper<InsightRules.MachineFacts>() {
            @Override
            public InsightRules.MachineFacts mapRow(ResultSet rs, int rowNum) throws SQLException {
                return new InsightRules.MachineFacts(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), instant(rs.getTimestamp(6)), instant(rs.getTimestamp(7)),
                        instant(rs.getTimestamp(8)), rs.getLong(9), rs.getLong(10));
            }
        }, since30, nowTs);
    }

    private List<InsightRules.OpenSlot> openSlots() {
        List<InsightRules.OpenSlot> slots = new ArrayList<>();
        for (HourView h : store.hours(StoreHour.Kind.OPEN)) {
            slots.add(new InsightRules.OpenSlot(h.getDayOfWeek(), h.getOpensAt(), h.getClosesAt()));
        }
        return slots;
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
