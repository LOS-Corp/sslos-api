package com.laundry.report;

import com.laundry.store.StoreService;
import com.laundry.store.StoreSettings;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Gợi ý vận hành cho chủ cửa hàng, tính bằng thống kê trên lịch sử (không phải mô hình AI):
 * <ul>
 *   <li>Bảo trì: máy chạy nhiều lượt kể từ lần bảo trì gần nhất hoặc hay bị gián đoạn; đề xuất khung 2 giờ vắng khách
 *       nhất trong 7 ngày tới.</li>
 *   <li>Khuyến mãi giờ thấp điểm: các khung liên tiếp ≥ 2 giờ trong giờ mở cửa có hiệu suất thấp.</li>
 *   <li>Bất thường: lượt chạy dài / ngắn bất thường, tỷ lệ gián đoạn cao, số lượt trong ngày lệch xa thường lệ.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class InsightService {

    /** Số lượt kể từ lần bảo trì gần nhất thì nên bảo trì. */
    static final int MAINTENANCE_RUNS = 200;
    /** Số lượt bị gián đoạn trong 30 ngày thì nên kiểm tra. */
    static final int MAINTENANCE_INTERRUPTIONS = 2;
    /** Hiệu suất dưới mức này (% thời gian máy chạy) là giờ thấp điểm. */
    static final double OFF_PEAK_UTILIZATION = 25.0;
    static final int HISTORY_WEEKS = 8;

    private final JdbcTemplate jdbc;
    private final StoreService store;
    private final Clock clock;

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class MaintenanceSuggestion {
        private final UUID machineId;
        private final String code;
        private final String type;
        private final long runsSinceMaintenance;
        private final Instant lastMaintenanceAt;
        private final long interruptions30d;
        private final String reason;
        private final Instant suggestedStart;
        private final Instant suggestedEnd;

        public MaintenanceSuggestion(UUID machineId, String code, String type, long runsSinceMaintenance, Instant lastMaintenanceAt, long interruptions30d, String reason, Instant suggestedStart, Instant suggestedEnd) {
            this.machineId = machineId;
            this.code = code;
            this.type = type;
            this.runsSinceMaintenance = runsSinceMaintenance;
            this.lastMaintenanceAt = lastMaintenanceAt;
            this.interruptions30d = interruptions30d;
            this.reason = reason;
            this.suggestedStart = suggestedStart;
            this.suggestedEnd = suggestedEnd;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class PromotionSuggestion {
        private final DayOfWeek dayOfWeek;
        private final LocalTime from;
        private final LocalTime to;
        private final double averageUtilizationPercent;
        private final int suggestedDiscountPercent;
        private final String reason;

        public PromotionSuggestion(DayOfWeek dayOfWeek, LocalTime from, LocalTime to, double averageUtilizationPercent, int suggestedDiscountPercent, String reason) {
            this.dayOfWeek = dayOfWeek;
            this.from = from;
            this.to = to;
            this.averageUtilizationPercent = averageUtilizationPercent;
            this.suggestedDiscountPercent = suggestedDiscountPercent;
            this.reason = reason;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Anomaly {
        private final String kind;
        private final UUID machineId;
        private final String code;
        private final String severity;
        private final String detail;
        private final Instant at;

        public Anomaly(String kind, UUID machineId, String code, String severity, String detail, Instant at) {
            this.kind = kind;
            this.machineId = machineId;
            this.code = code;
            this.severity = severity;
            this.detail = detail;
            this.at = at;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Insights {
        private final Instant generatedAt;
        private final int historyWeeks;
        private final String method;
        private final List<MaintenanceSuggestion> maintenance;
        private final List<PromotionSuggestion> promotions;
        private final List<Anomaly> anomalies;

        public Insights(Instant generatedAt, int historyWeeks, String method, List<MaintenanceSuggestion> maintenance, List<PromotionSuggestion> promotions, List<Anomaly> anomalies) {
            this.generatedAt = generatedAt;
            this.historyWeeks = historyWeeks;
            this.method = method;
            this.maintenance = maintenance;
            this.promotions = promotions;
            this.anomalies = anomalies;
        }
    }

    @Transactional(readOnly = true)
    public Insights insights() {
        double[][] util = utilization();
        return new Insights(clock.instant(), HISTORY_WEEKS,
                "Thống kê lịch sử " + HISTORY_WEEKS + " tuần: hiệu suất theo thứ và giờ, ngưỡng lượt chạy / gián đoạn, "
                        + "độ lệch so với trung bình của từng máy",
                maintenance(util), promotions(util), anomalies());
    }

    // ==================================================================================
    // Bảo trì
    // ==================================================================================

    @Transactional(readOnly = true)
    public List<MaintenanceSuggestion> maintenance() {
        return maintenance(utilization());
    }

    private List<MaintenanceSuggestion> maintenance(double[][] util) {
        Instant now = clock.instant();
        Timestamp since30 = Timestamp.from(now.minus(Duration.ofDays(30)));
        List<MaintenanceSuggestion> out = new ArrayList<>();
        Instant[] slot = quietestWindow(util, 2);
        jdbc.query("""
                select m.id, m.code, m.machine_type,
                       (select max(r.ends_at) from machine_reservations r
                         where r.machine_id = m.id and r.kind = 'MAINTENANCE' and r.ends_at <= now()) last_maint,
                       m.created_at
                from machines m where m.admin_status in ('ACTIVE', 'ERROR')
                order by m.machine_type desc, m.display_order, m.code
                """, rs -> {
            UUID id = rs.getObject(1, UUID.class);
            Timestamp last = rs.getTimestamp(4);
            Timestamp from = last != null ? last : rs.getTimestamp(5);
            Long runs = jdbc.queryForObject("select count(*) from order_legs where machine_id = ? and started_at >= ?",
                    Long.class, id, from);
            Long interrupted = jdbc.queryForObject("""
                    select count(*) from order_legs where machine_id = ? and status = 'INTERRUPTED' and updated_at >= ?
                    """, Long.class, id, since30);
            long r = runs == null ? 0 : runs;
            long i = interrupted == null ? 0 : interrupted;
            String reason = null;
            if (r >= MAINTENANCE_RUNS) reason = r + " lượt kể từ lần bảo trì gần nhất";
            if (i >= MAINTENANCE_INTERRUPTIONS) {
                reason = (reason == null ? "" : reason + "; ") + i + " lượt bị gián đoạn trong 30 ngày";
            }
            if (reason != null) {
                out.add(new MaintenanceSuggestion(id, rs.getString(2), rs.getString(3), r,
                        last == null ? null : last.toInstant(), i, reason, slot == null ? null : slot[0],
                        slot == null ? null : slot[1]));
            }
        });
        return out;
    }

    /** Khung {@code hours} giờ liên tiếp trong giờ mở cửa, 7 ngày tới, có hiệu suất dự kiến thấp nhất. */
    private Instant[] quietestWindow(double[][] util, int hours) {
        ZoneId zone = store.settings().zone();
        Map<Integer, boolean[]> open = openHours();
        LocalDate today = LocalDate.ofInstant(clock.instant(), zone);
        Instant now = clock.instant();
        Instant best = null;
        double bestScore = Double.MAX_VALUE;
        for (int d = 0; d < 7; d++) {
            LocalDate date = today.plusDays(d);
            int dow = date.getDayOfWeek().getValue();
            boolean[] o = open.getOrDefault(dow, new boolean[24]);
            for (int h = 0; h + hours <= 24; h++) {
                boolean ok = true;
                double score = 0;
                for (int k = 0; k < hours; k++) {
                    ok &= o[h + k];
                    score += util[dow - 1][h + k];
                }
                Instant start = date.atTime(h, 0).atZone(zone).toInstant();
                if (!ok || !start.isAfter(now.plus(Duration.ofHours(1)))) continue;
                if (score < bestScore) {
                    bestScore = score;
                    best = start;
                }
            }
        }
        return best == null ? null : new Instant[]{best, best.plus(Duration.ofHours(hours))};
    }

    // ==================================================================================
    // Khuyến mãi giờ thấp điểm
    // ==================================================================================

    private List<PromotionSuggestion> promotions(double[][] util) {
        Map<Integer, boolean[]> open = openHours();
        List<PromotionSuggestion> out = new ArrayList<>();
        for (int dow = 1; dow <= 7; dow++) {
            boolean[] o = open.getOrDefault(dow, new boolean[24]);
            int h = 0;
            while (h < 24) {
                if (!o[h] || util[dow - 1][h] >= OFF_PEAK_UTILIZATION) {
                    h++;
                    continue;
                }
                int start = h;
                double sum = 0;
                while (h < 24 && o[h] && util[dow - 1][h] < OFF_PEAK_UTILIZATION) sum += util[dow - 1][h++];
                int len = h - start;
                if (len >= 2) {
                    double avg = Math.round(sum / len * 10) / 10.0;
                    int discount = avg < 10 ? 20 : avg < 20 ? 15 : 10;
                    out.add(new PromotionSuggestion(DayOfWeek.of(dow), LocalTime.of(start, 0),
                            h == 24 ? LocalTime.MAX : LocalTime.of(h, 0), avg, discount,
                            "Máy chỉ chạy khoảng " + avg + "% thời gian trong khung này"));
                }
            }
        }
        out.sort(Comparator.comparingDouble(PromotionSuggestion::getAverageUtilizationPercent));
        return out;
    }

    // ==================================================================================
    // Bất thường
    // ==================================================================================

    @Transactional(readOnly = true)
    public List<Anomaly> anomalies() {
        Instant now = clock.instant();
        List<Anomaly> out = new ArrayList<>();
        Timestamp since14 = Timestamp.from(now.minus(Duration.ofDays(14)));
        Timestamp since30 = Timestamp.from(now.minus(Duration.ofDays(30)));

        // 1. Lượt chạy dài hoặc ngắn bất thường so với thời gian chương trình (khách tự dừng không tính).
        jdbc.query("""
                select m.id, m.code, count(*) filter (where actual > planned * 1.5),
                       count(*) filter (where actual < planned * 0.5), max(l_end)
                from (select l.machine_id, l.finished_at l_end,
                             extract(epoch from (l.finished_at - l.started_at)) / 60 actual,
                             (l.cycle_minutes + l.extra_minutes) planned
                      from order_legs l
                      where l.started_at >= ? and l.finished_at is not null and not l.stopped_by_customer) x
                join machines m on m.id = x.machine_id
                group by m.id, m.code
                having count(*) filter (where actual > planned * 1.5) >= 2
                    or count(*) filter (where actual < planned * 0.5) >= 2
                """, rs -> {
            long longRuns = rs.getLong(3), shortRuns = rs.getLong(4);
            out.add(new Anomaly("RUN_DURATION", rs.getObject(1, UUID.class), rs.getString(2),
                    longRuns + shortRuns >= 5 ? "HIGH" : "MEDIUM",
                    (longRuns > 0 ? longRuns + " lượt chạy lâu hơn 1,5 lần thời gian chương trình" : "")
                            + (longRuns > 0 && shortRuns > 0 ? "; " : "")
                            + (shortRuns > 0 ? shortRuns + " lượt kết thúc sớm hơn một nửa thời gian" : "")
                            + " trong 14 ngày", ts(rs.getTimestamp(5))));
        }, since14);

        // 2. Tỷ lệ gián đoạn cao.
        jdbc.query("""
                select m.id, m.code, count(*) filter (where l.status = 'INTERRUPTED'), count(*), max(l.updated_at)
                from order_legs l join machines m on m.id = l.machine_id
                where l.started_at >= ?
                group by m.id, m.code
                having count(*) filter (where l.status = 'INTERRUPTED') >= 2
                   and count(*) filter (where l.status = 'INTERRUPTED') * 5 >= count(*)
                """, (RowCallbackHandler) rs -> out.add(new Anomaly("INTERRUPTION_RATE", rs.getObject(1, UUID.class),
                rs.getString(2), "HIGH", rs.getLong(3) + "/" + rs.getLong(4) + " lượt bị gián đoạn trong 30 ngày",
                ts(rs.getTimestamp(5)))), since30);

        // 3. Số lượt hôm qua lệch xa trung bình 28 ngày trước đó của chính máy (|z| >= 3), hoặc máy thường đông mà
        //    hôm qua không chạy lượt nào trong khi máy khác vẫn chạy.
        ZoneId zone = store.settings().zone();
        LocalDate yesterday = LocalDate.ofInstant(now, zone).minusDays(1);
        Timestamp a = Timestamp.from(yesterday.minusDays(28).atStartOfDay(zone).toInstant());
        Timestamp b = Timestamp.from(yesterday.atStartOfDay(zone).toInstant());
        Timestamp c = Timestamp.from(yesterday.plusDays(1).atStartOfDay(zone).toInstant());
        Long storeRunsYesterday = jdbc.queryForObject("select count(*) from order_legs where started_at >= ? and started_at < ?",
                Long.class, b, c);
        Map<UUID, double[]> stats = new HashMap<>();
        Map<UUID, String> codes = new LinkedHashMap<>();
        jdbc.query("""
                select m.id, m.code, d.day, coalesce(count(l.id), 0)
                from machines m
                cross join generate_series(?::date, ?::date, interval '1 day') d(day)
                left join order_legs l on l.machine_id = m.id and (l.started_at at time zone ?)::date = d.day::date
                where m.admin_status = 'ACTIVE' and m.created_at < ?
                group by m.id, m.code, d.day
                """, rs -> {
            UUID id = rs.getObject(1, UUID.class);
            codes.put(id, rs.getString(2));
            double[] s = stats.computeIfAbsent(id, k -> new double[4]);   // n, sum, sumSq, yesterday
            long runs = rs.getLong(4);
            if (rs.getDate(3).toLocalDate().equals(yesterday)) {
                s[3] = runs;
            } else {
                s[0]++;
                s[1] += runs;
                s[2] += runs * runs;
            }
        }, java.sql.Date.valueOf(yesterday.minusDays(28)), java.sql.Date.valueOf(yesterday), zone.getId(), a);
        Instant at = yesterday.atStartOfDay(zone).toInstant();
        for (Map.Entry<UUID, double[]> e : stats.entrySet()) {
            double[] s = e.getValue();
            if (s[0] < 7) continue;
            double mean = s[1] / s[0];
            double sd = Math.sqrt(Math.max(0, s[2] / s[0] - mean * mean));
            String code = codes.get(e.getKey());
            if (s[3] == 0 && mean >= 3 && storeRunsYesterday != null && storeRunsYesterday > 0) {
                out.add(new Anomaly("NO_RUNS", e.getKey(), code, "HIGH", "Hôm qua không chạy lượt nào (trung bình "
                        + round1(mean) + " lượt/ngày) trong khi máy khác vẫn chạy: kiểm tra máy có lỗi chưa báo", at));
            } else if (sd > 0 && Math.abs(s[3] - mean) / sd >= 3) {
                out.add(new Anomaly("USAGE_SPIKE", e.getKey(), code, "MEDIUM", "Hôm qua " + (long) s[3]
                        + " lượt, lệch xa trung bình " + round1(mean) + " lượt/ngày", at));
            }
        }
        out.sort(Comparator.comparing((Anomaly x) -> x.getSeverity().equals("HIGH") ? 0 : 1)
                .thenComparing(x -> x.getCode() == null ? "" : x.getCode()));
        return out;
    }

    // ==================================================================================
    // Nội bộ
    // ==================================================================================

    /** util[d][h]: % thời gian máy chạy trung bình theo thứ (0 = thứ Hai) và giờ, trong {@link #HISTORY_WEEKS} tuần. */
    double[][] utilization() {
        StoreSettings s = store.settings();
        ZoneId zone = s.zone();
        LocalDate today = LocalDate.ofInstant(clock.instant(), zone);
        Timestamp from = Timestamp.from(today.minusWeeks(HISTORY_WEEKS).atStartOfDay(zone).toInstant());
        Timestamp to = Timestamp.from(today.atStartOfDay(zone).toInstant());
        double[][] runs = new double[7][24];
        jdbc.query("""
                select extract(isodow from planned_start_at at time zone ?)::int,
                       extract(hour from planned_start_at at time zone ?)::int, count(*)
                from order_legs l join orders o on o.id = l.order_id
                where l.planned_start_at >= ? and l.planned_start_at < ? and o.status not in ('HOLD', 'EXPIRED')
                group by 1, 2
                """, rs -> {
            runs[rs.getInt(1) - 1][rs.getInt(2)] += rs.getLong(3);
        }, zone.getId(), zone.getId(), from, to);
        Integer machineCount = jdbc.queryForObject("select count(*) from machines where admin_status = 'ACTIVE'", Integer.class);
        Double cycle = jdbc.queryForObject("select avg(cycle_minutes) from machines where admin_status = 'ACTIVE'", Double.class);
        int machines = machineCount == null || machineCount == 0 ? 1 : machineCount;
        double avgCycle = cycle == null ? 45 : cycle;
        double[][] util = new double[7][24];
        for (int d = 0; d < 7; d++) {
            for (int h = 0; h < 24; h++) {
                double perWeek = runs[d][h] / HISTORY_WEEKS;
                util[d][h] = Math.min(100, round1(perWeek * avgCycle / (60.0 * machines) * 100));
            }
        }
        return util;
    }

    private Map<Integer, boolean[]> openHours() {
        Map<Integer, boolean[]> open = new HashMap<>();
        jdbc.query("select day_of_week, opens_at, closes_at from store_hours where kind = 'OPEN'", (RowCallbackHandler) rs -> {
            boolean[] hours = open.computeIfAbsent(rs.getInt(1), k -> new boolean[24]);
            LocalTime o = rs.getObject(2, LocalTime.class), c = rs.getObject(3, LocalTime.class);
            for (int h = 0; h < 24; h++) {
                LocalTime slotStart = LocalTime.of(h, 0);
                LocalTime slotEnd = h == 23 ? LocalTime.MAX : LocalTime.of(h + 1, 0);
                if (o.isBefore(slotEnd) && c.isAfter(slotStart)) hours[h] = true;
            }
        });
        return open;
    }

    private static Instant ts(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private static double round1(double v) {
        return Math.round(v * 10) / 10.0;
    }
}
