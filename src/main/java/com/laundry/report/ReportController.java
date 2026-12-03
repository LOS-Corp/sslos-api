package com.laundry.report;

import com.laundry.common.PageResponse;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.store.StoreService;
import com.laundry.store.StoreSettings;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Chủ cửa hàng: báo cáo doanh thu, lợi nhuận ước tính, hiệu suất máy; danh sách giao dịch; dự báo nhu cầu theo giờ.
 * Doanh thu = tiền thực nhận (payments CAPTURED) − tiền đã hoàn. Lợi nhuận ước tính =
 * doanh thu − số lượt máy × chi phí một lượt (Chủ cửa hàng nhập trong tham số cửa hàng).
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "Chủ cửa hàng · Báo cáo")
public class ReportController {

    private static final int MAX_DAYS = 366;

    private final JdbcTemplate jdbc;
    private final StoreService store;
    private final Clock clock;

    // ==================================================================================
    // Doanh thu, lợi nhuận, hiệu suất
    // ==================================================================================

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Totals {
        private final long machineRevenueVnd;
        private final long grossVnd;
        private final long refundedVnd;
        private final long netVnd;
        private final long runs;
        private final long washRuns;
        private final long dryRuns;
        private final long estimatedCostVnd;
        private final long estimatedProfitVnd;
        private final long orders;
        private final long completedOrders;
        private final long cancelledOrders;
        private final long noShowOrders;
        private final long averageOrderVnd;

        public Totals(long machineRevenueVnd, long grossVnd, long refundedVnd, long netVnd, long runs, long washRuns, long dryRuns, long estimatedCostVnd, long estimatedProfitVnd, long orders, long completedOrders, long cancelledOrders, long noShowOrders, long averageOrderVnd) {
            this.machineRevenueVnd = machineRevenueVnd;
            this.grossVnd = grossVnd;
            this.refundedVnd = refundedVnd;
            this.netVnd = netVnd;
            this.runs = runs;
            this.washRuns = washRuns;
            this.dryRuns = dryRuns;
            this.estimatedCostVnd = estimatedCostVnd;
            this.estimatedProfitVnd = estimatedProfitVnd;
            this.orders = orders;
            this.completedOrders = completedOrders;
            this.cancelledOrders = cancelledOrders;
            this.noShowOrders = noShowOrders;
            this.averageOrderVnd = averageOrderVnd;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class DayRow {
        private final LocalDate date;
        private final long grossVnd;
        private final long refundedVnd;
        private final long netVnd;
        private final long runs;
        private final long orders;

        public DayRow(LocalDate date, long grossVnd, long refundedVnd, long netVnd, long runs, long orders) {
            this.date = date;
            this.grossVnd = grossVnd;
            this.refundedVnd = refundedVnd;
            this.netVnd = netVnd;
            this.runs = runs;
            this.orders = orders;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ServiceRow {
        private final String service;
        private final long revenueVnd;
        private final long count;

        public ServiceRow(String service, long revenueVnd, long count) {
            this.service = service;
            this.revenueVnd = revenueVnd;
            this.count = count;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class MachineRow {
        private final UUID machineId;
        private final String code;
        private final String displayName;
        private final String type;
        private final long runs;
        private final long runMinutes;
        private final long revenueVnd;
        private final long interrupted;
        private final double utilizationPercent;

        public MachineRow(UUID machineId, String code, String displayName, String type, long runs, long runMinutes, long revenueVnd, long interrupted, double utilizationPercent) {
            this.machineId = machineId;
            this.code = code;
            this.displayName = displayName;
            this.type = type;
            this.runs = runs;
            this.runMinutes = runMinutes;
            this.revenueVnd = revenueVnd;
            this.interrupted = interrupted;
            this.utilizationPercent = utilizationPercent;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class HourRow {
        private final int hour;
        private final long runs;
        private final double utilizationPercent;

        public HourRow(int hour, long runs, double utilizationPercent) {
            this.hour = hour;
            this.runs = runs;
            this.utilizationPercent = utilizationPercent;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class RevenueReport {
        private final LocalDate from;
        private final LocalDate to;
        private final String timezone;
        private final long openMinutes;
        private final Totals totals;
        private final Totals previous;
        private final List<DayRow> daily;
        private final List<ServiceRow> byService;
        private final List<MachineRow> byMachine;
        private final List<HourRow> byHour;
        private final long washCostPerRunVnd;
        private final long dryCostPerRunVnd;

        public RevenueReport(LocalDate from, LocalDate to, String timezone, long openMinutes, Totals totals, Totals previous, List<DayRow> daily, List<ServiceRow> byService, List<MachineRow> byMachine, List<HourRow> byHour, long washCostPerRunVnd, long dryCostPerRunVnd) {
            this.from = from;
            this.to = to;
            this.timezone = timezone;
            this.openMinutes = openMinutes;
            this.totals = totals;
            this.previous = previous;
            this.daily = daily;
            this.byService = byService;
            this.byMachine = byMachine;
            this.byHour = byHour;
            this.washCostPerRunVnd = washCostPerRunVnd;
            this.dryCostPerRunVnd = dryCostPerRunVnd;
        }
    }

    @GetMapping("/api/owner/reports/revenue")
    @Operation(summary = "Doanh thu, lợi nhuận ước tính, hiệu suất máy trong [from, to] (ngày theo giờ cửa hàng); kèm kỳ trước cùng độ dài")
    @Transactional(readOnly = true)
    public RevenueReport revenue(@RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to) {
        StoreSettings s = store.settings();
        ZoneId zone = s.zone();
        LocalDate today = LocalDate.ofInstant(clock.instant(), zone);
        LocalDate end = to != null ? to : today;
        LocalDate start = from != null ? from : end.minusDays(29);
        if (end.isBefore(start)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Ngày kết thúc phải sau ngày bắt đầu");
        }
        long span = ChronoUnit.DAYS.between(start, end) + 1;
        if (span > MAX_DAYS) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Tối đa " + MAX_DAYS + " ngày mỗi báo cáo");
        }
        Timestamp a = ts(start, zone);
        Timestamp b = ts(end.plusDays(1), zone);
        String tz = zone.getId();

        Totals totals = totals(s, a, b);
        Totals previous = totals(s, ts(start.minusDays(span), zone), a);

        final Map<LocalDate, long[]> days = new LinkedHashMap<>();
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            days.put(d, new long[4]);
        }
        jdbc.query("select d, sum(gross), sum(refunded) from (\n"
                + "    select (received_at at time zone ?)::date d, amount gross, 0 refunded from payments\n"
                + "    where status = 'CAPTURED' and received_at >= ? and received_at < ?\n"
                + "    union all\n"
                + "    select (created_at at time zone ?)::date, 0, amount from refunds\n"
                + "    where status in ('APPROVED', 'COMPLETED') and created_at >= ? and created_at < ?\n"
                + ") x group by d\n", new RowCallbackHandler() {
            @Override
            public void processRow(ResultSet rs) throws SQLException {
                long[] v = days.get(rs.getObject(1, LocalDate.class));
                if (v != null) {
                    v[0] = rs.getLong(2);
                    v[1] = rs.getLong(3);
                }
            }
        }, tz, a, b, tz, a, b);
        jdbc.query("select (started_at at time zone ?)::date, count(*) from order_legs\n"
                + "where started_at >= ? and started_at < ? group by 1\n", new RowCallbackHandler() {
            @Override
            public void processRow(ResultSet rs) throws SQLException {
                long[] v = days.get(rs.getObject(1, LocalDate.class));
                if (v != null) {
                    v[2] = rs.getLong(2);
                }
            }
        }, tz, a, b);
        jdbc.query("select (created_at at time zone ?)::date, count(*) from orders\n"
                + "where created_at >= ? and created_at < ? and status not in ('HOLD', 'EXPIRED') group by 1\n",
                new RowCallbackHandler() {
                    @Override
                    public void processRow(ResultSet rs) throws SQLException {
                        long[] v = days.get(rs.getObject(1, LocalDate.class));
                        if (v != null) {
                            v[3] = rs.getLong(2);
                        }
                    }
                }, tz, a, b);
        List<DayRow> daily = new ArrayList<>();
        for (Map.Entry<LocalDate, long[]> e : days.entrySet()) {
            long[] v = e.getValue();
            daily.add(new DayRow(e.getKey(), v[0], v[1], v[0] - v[1], v[2], v[3]));
        }

        List<ServiceRow> serviceRows = jdbc.query("select o.service, coalesce(sum(p.amount), 0), count(distinct o.id)"
                + " from payments p join orders o on o.id = p.order_id\n"
                + "where p.status = 'CAPTURED' and p.received_at >= ? and p.received_at < ? group by o.service\n",
                new RowMapper<ServiceRow>() {
                    @Override
                    public ServiceRow mapRow(ResultSet rs, int rowNum) throws SQLException {
                        return new ServiceRow(rs.getString(1), rs.getLong(2), rs.getLong(3));
                    }
                }, a, b);
        List<ServiceRow> byService = new ArrayList<>(serviceRows);
        // Doanh thu giảm dần.
        Collections.sort(byService, new Comparator<ServiceRow>() {
            @Override
            public int compare(ServiceRow first, ServiceRow second) {
                return Long.compare(second.getRevenueVnd(), first.getRevenueVnd());
            }
        });

        final long openMinutes = openMinutes(start, end);
        List<MachineRow> byMachine = jdbc.query("select m.id, m.code, m.display_name, m.machine_type,\n"
                + "       count(l.id) filter (where l.started_at is not null),\n"
                + "       coalesce(sum(extract(epoch from (coalesce(l.finished_at, least(l.expected_end_at, now())) - l.started_at)) / 60)\n"
                + "                filter (where l.started_at is not null), 0)::bigint,\n"
                + "       coalesce(sum(l.price_amount) filter (where l.status in ('RUNNING', 'AWAITING_UNLOAD', 'DONE')), 0),\n"
                + "       count(l.id) filter (where l.status = 'INTERRUPTED')\n"
                + "from machines m\n"
                + "left join order_legs l on l.machine_id = m.id and l.started_at >= ? and l.started_at < ?\n"
                + "where m.admin_status <> 'RETIRED' or l.id is not null\n"
                + "group by m.id, m.code, m.display_name, m.machine_type, m.display_order\n"
                + "order by m.machine_type desc, m.display_order, m.code\n", new RowMapper<MachineRow>() {
            @Override
            public MachineRow mapRow(ResultSet rs, int rowNum) throws SQLException {
                long minutes = Math.max(0, rs.getLong(6));
                return new MachineRow(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getLong(5), minutes, rs.getLong(7), rs.getLong(8), percent(minutes, openMinutes));
            }
        }, a, b);

        long machines = Math.max(1, byMachine.size());
        final long[] hourRuns = new long[24];
        jdbc.query("select extract(hour from started_at at time zone ?)::int, count(*) from order_legs\n"
                + "where started_at >= ? and started_at < ? group by 1\n", new RowCallbackHandler() {
            @Override
            public void processRow(ResultSet rs) throws SQLException {
                hourRuns[rs.getInt(1)] = rs.getLong(2);
            }
        }, tz, a, b);
        double avgCycle = averageCycle(a, b);
        List<HourRow> byHour = new ArrayList<>();
        for (int h = 0; h < 24; h++) {
            double busy = hourRuns[h] * avgCycle;
            byHour.add(new HourRow(h, hourRuns[h], percent((long) busy, span * 60 * machines)));
        }
        return new RevenueReport(start, end, tz, openMinutes, totals, previous, daily, byService, byMachine, byHour,
                s.getWashCostPerRunVnd(), s.getDryCostPerRunVnd());
    }

    private Totals totals(final StoreSettings s, Timestamp a, Timestamp b) {
        return jdbc.queryForObject("select (select coalesce(sum(amount), 0) from payments where status = 'CAPTURED' and received_at >= ? and received_at < ?),\n"
                + "       (select coalesce(sum(amount), 0) from refunds where status in ('APPROVED', 'COMPLETED') and created_at >= ? and created_at < ?),\n"
                + "       (select count(*) filter (where machine_type = 'WASHER') from order_legs where started_at >= ? and started_at < ?),\n"
                + "       (select count(*) filter (where machine_type = 'DRYER') from order_legs where started_at >= ? and started_at < ?),\n"
                + "       (select count(*) from orders where created_at >= ? and created_at < ? and status not in ('HOLD', 'EXPIRED')),\n"
                + "       (select count(*) from orders where created_at >= ? and created_at < ? and status = 'COMPLETED'),\n"
                + "       (select count(*) from orders where created_at >= ? and created_at < ? and status = 'CANCELLED'),\n"
                + "       (select count(*) from orders where created_at >= ? and created_at < ? and status = 'NO_SHOW')\n",
                new RowMapper<Totals>() {
                    @Override
                    public Totals mapRow(ResultSet rs, int rowNum) throws SQLException {
                        long gross = rs.getLong(1);
                        long refunded = rs.getLong(2);
                        long wash = rs.getLong(3);
                        long dry = rs.getLong(4);
                        long net = gross - refunded;
                        long cost = wash * s.getWashCostPerRunVnd() + dry * s.getDryCostPerRunVnd();
                        long orders = rs.getLong(5);
                        long averageOrder = orders == 0 ? 0 : Math.round(gross / (double) orders);
                        return new Totals(gross, gross, refunded, net, wash + dry, wash, dry, cost, net - cost, orders,
                                rs.getLong(6), rs.getLong(7), rs.getLong(8), averageOrder);
                    }
                }, a, b, a, b, a, b, a, b, a, b, a, b, a, b, a, b);
    }

    /** Tổng số phút mở cửa trong khoảng ngày theo khung giờ OPEN (không trừ ngày nghỉ đột xuất). */
    private long openMinutes(LocalDate start, LocalDate end) {
        final Map<Integer, Long> perDay = new HashMap<>();
        jdbc.query("select day_of_week, opens_at, closes_at from store_hours where kind = 'OPEN'",
                new RowCallbackHandler() {
                    @Override
                    public void processRow(ResultSet rs) throws SQLException {
                        LocalTime open = rs.getObject(2, LocalTime.class);
                        LocalTime close = rs.getObject(3, LocalTime.class);
                        Integer dayOfWeek = rs.getInt(1);
                        long minutes = Duration.between(open, close).toMinutes();
                        // Cộng dồn số phút của các khung OPEN trong cùng một thứ.
                        Long current = perDay.get(dayOfWeek);
                        if (current == null) {
                            perDay.put(dayOfWeek, minutes);
                        } else {
                            perDay.put(dayOfWeek, current + minutes);
                        }
                    }
                });
        long total = 0;
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            total += perDay.getOrDefault(d.getDayOfWeek().getValue(), 0L);
        }
        return total;
    }

    private double averageCycle(Timestamp a, Timestamp b) {
        Double avg = jdbc.queryForObject(
                "select avg(cycle_minutes + extra_minutes) from order_legs where started_at >= ? and started_at < ?",
                Double.class, a, b);
        if (avg != null) {
            return avg;
        }
        Double machines = jdbc.queryForObject(
                "select avg(cycle_minutes) from machines where admin_status = 'ACTIVE'", Double.class);
        return machines == null ? 45 : machines;
    }

    // ==================================================================================
    // Giao dịch
    // ==================================================================================

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class TransactionRow {
        private final String source;
        private final UUID id;
        private final String reference;
        private final String orderCode;
        private final String service;
        private final String method;
        private final String status;
        private final long amountVnd;
        private final Instant at;
        private final String note;

        public TransactionRow(String source, UUID id, String reference, String orderCode, String service, String method, String status, long amountVnd, Instant at, String note) {
            this.source = source;
            this.id = id;
            this.reference = reference;
            this.orderCode = orderCode;
            this.service = service;
            this.method = method;
            this.status = status;
            this.amountVnd = amountVnd;
            this.at = at;
            this.note = note;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class TransactionPage {
        private final PageResponse<TransactionRow> page;
        private final long capturedVnd;
        private final long rejectedVnd;
        private final long refundedVnd;

        public TransactionPage(PageResponse<TransactionRow> page, long capturedVnd, long rejectedVnd, long refundedVnd) {
            this.page = page;
            this.capturedVnd = capturedVnd;
            this.rejectedVnd = rejectedVnd;
            this.refundedVnd = refundedVnd;
        }
    }

    @GetMapping("/api/owner/payments")
    @Operation(summary = "Giao dịch thu tiền (payOS, SePay, ví) và hoàn tiền trong khoảng ngày; kind=IN|REFUND|ALL")
    @Transactional(readOnly = true)
    public TransactionPage payments(@RequestParam(required = false) LocalDate from,
                                    @RequestParam(required = false) LocalDate to,
                                    @RequestParam(defaultValue = "ALL") String kind,
                                    @RequestParam(required = false) String q,
                                    @RequestParam(defaultValue = "0") int page,
                                    @RequestParam(defaultValue = "50") int size) {
        ZoneId zone = store.settings().zone();
        LocalDate end = to != null ? to : LocalDate.ofInstant(clock.instant(), zone);
        LocalDate start = from != null ? from : end.minusDays(6);
        if (end.isBefore(start) || ChronoUnit.DAYS.between(start, end) >= MAX_DAYS) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Khoảng ngày không hợp lệ (tối đa " + MAX_DAYS + " ngày)");
        }
        Timestamp a = ts(start, zone);
        Timestamp b = ts(end.plusDays(1), zone);
        String union ="select 'PAYMENT'::text source, p.id, p.receipt_no::text reference, o.code::text order_code,\n"
                + "       o.service::text service, p.method::text method, p.status::text status, p.amount,\n"
                + "       p.received_at at_time, p.reject_reason::text note\n"
                + "from payments p left join orders o on o.id = p.order_id\n"
                + "where p.received_at >= ? and p.received_at < ?\n"
                + "union all\n"
                + "select 'REFUND', r.id, r.reason_code, o.code::text, o.service, r.destination, r.status, r.amount, r.created_at,\n"
                + "       r.reason_text\n"
                + "from refunds r left join orders o on o.id = r.order_id\n"
                + "where r.created_at >= ? and r.created_at < ?\n";
        String filter;
        switch (kind.toUpperCase()) {
            case "IN":
                filter = " where source = 'PAYMENT'";
                break;
            case "REFUND":
                filter = " where source = 'REFUND'";
                break;
            default:
                filter = " where true";
                break;
        }
        List<Object> args = new ArrayList<>(List.of(a, b, a, b));
        if (q != null && !q.isBlank()) {
            filter += " and (lower(coalesce(reference, '')) like ? or lower(coalesce(order_code, '')) like ?"
                    + " or lower(coalesce(note, '')) like ?)";
            String like = "%" + q.trim().toLowerCase() + "%";
            args.add(like);
            args.add(like);
            args.add(like);
        }
        int limit = Math.min(Math.max(size, 1), 200);
        int offset = Math.max(page, 0) * limit;
        String base = "from (" + union + ") t" + filter;
        Long total = jdbc.queryForObject("select count(*) " + base, Long.class, args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(limit);
        pageArgs.add(offset);
        List<TransactionRow> rows = jdbc.query("select * " + base + " order by at_time desc limit ? offset ?",
                new RowMapper<TransactionRow>() {
                    @Override
                    public TransactionRow mapRow(ResultSet rs, int rowNum) throws SQLException {
                        return new TransactionRow(rs.getString(1), rs.getObject(2, UUID.class), rs.getString(3),
                                rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getLong(8),
                                rs.getTimestamp(9).toInstant(), rs.getString(10));
                    }
                }, pageArgs.toArray());
        final long[] sums = new long[3];
        jdbc.query("select source, status, coalesce(sum(amount), 0) from (" + union + ") t group by source, status",
                new RowCallbackHandler() {
                    @Override
                    public void processRow(ResultSet rs) throws SQLException {
                        String source = rs.getString(1);
                        String status = rs.getString(2);
                        long amount = rs.getLong(3);
                        if ("PAYMENT".equals(source) && "CAPTURED".equals(status)) {
                            sums[0] += amount;
                        }
                        if ("PAYMENT".equals(source) && "REJECTED".equals(status)) {
                            sums[1] += amount;
                        }
                        if ("REFUND".equals(source) && ("APPROVED".equals(status) || "COMPLETED".equals(status))) {
                            sums[2] += amount;
                        }
                    }
                }, a, b, a, b);
        long totalItems = total == null ? 0 : total;
        return new TransactionPage(new PageResponse<>(rows, Math.max(page, 0), limit, totalItems,
                (int) Math.ceil(totalItems / (double) limit)), sums[0], sums[1], sums[2]);
    }

    // ==================================================================================
    // Dự báo nhu cầu (thống kê, không phải mô hình AI)
    // ==================================================================================

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class HourForecast {
        private final int hour;
        private final double expectedRuns;
        private final double utilizationPercent;
        private final boolean open;

        public HourForecast(int hour, double expectedRuns, double utilizationPercent, boolean open) {
            this.hour = hour;
            this.expectedRuns = expectedRuns;
            this.utilizationPercent = utilizationPercent;
            this.open = open;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class DayForecast {
        private final LocalDate date;
        private final DayOfWeek dayOfWeek;
        private final double expectedRuns;
        private final List<HourForecast> hours;
        private final List<Integer> peakHours;

        public DayForecast(LocalDate date, DayOfWeek dayOfWeek, double expectedRuns, List<HourForecast> hours, List<Integer> peakHours) {
            this.date = date;
            this.dayOfWeek = dayOfWeek;
            this.expectedRuns = expectedRuns;
            this.hours = hours;
            this.peakHours = peakHours;
        }
    }

    /** heatmap[d][h]: số lượt trung bình có trọng số, d = 0 thứ Hai ... 6 Chủ nhật. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Forecast {
        private final String method;
        private final int historyWeeks;
        private final long historyRuns;
        private final String confidence;
        private final double trendFactor;
        private final int machines;
        private final double averageCycleMinutes;
        private final List<DayForecast> days;
        private final double[][] heatmap;
        private final List<String> notes;

        public Forecast(String method, int historyWeeks, long historyRuns, String confidence, double trendFactor, int machines, double averageCycleMinutes, List<DayForecast> days, double[][] heatmap, List<String> notes) {
            this.method = method;
            this.historyWeeks = historyWeeks;
            this.historyRuns = historyRuns;
            this.confidence = confidence;
            this.trendFactor = trendFactor;
            this.machines = machines;
            this.averageCycleMinutes = averageCycleMinutes;
            this.days = days;
            this.heatmap = heatmap;
            this.notes = notes;
        }
    }

    @GetMapping("/api/owner/reports/forecast")
    @Operation(summary = "Dự báo số lượt máy theo giờ cho `days` ngày tới, từ lịch sử `weeks` tuần (trung bình có trọng số)")
    @Transactional(readOnly = true)
    public Forecast forecast(@RequestParam(defaultValue = "7") int days, @RequestParam(defaultValue = "8") int weeks) {
        int horizon = Math.max(1, Math.min(days, 14));
        final int history = Math.max(2, Math.min(weeks, 26));
        StoreSettings s = store.settings();
        ZoneId zone = s.zone();
        final LocalDate today = LocalDate.ofInstant(clock.instant(), zone);
        LocalDate historyStart = today.minusWeeks(history);
        Timestamp a = ts(historyStart, zone);
        Timestamp b = ts(today, zone);

        // counts[w][d][h]: tuần w (0 = gần nhất), thứ d, giờ h. Lượt tính theo giờ bắt đầu dự kiến của chặng.
        final long[][][] counts = new long[history][7][24];
        final long[] total = new long[1];
        jdbc.query("select (l.planned_start_at at time zone ?)::date,"
                + " extract(hour from l.planned_start_at at time zone ?)::int, count(*)\n"
                + "from order_legs l join orders o on o.id = l.order_id\n"
                + "where l.planned_start_at >= ? and l.planned_start_at < ? and o.status not in ('HOLD', 'EXPIRED')\n"
                + "group by 1, 2\n", new RowCallbackHandler() {
            @Override
            public void processRow(ResultSet rs) throws SQLException {
                LocalDate d = rs.getObject(1, LocalDate.class);
                int week = (int) (ChronoUnit.DAYS.between(d, today) - 1) / 7;
                if (week < 0 || week >= history) {
                    return;
                }
                long n = rs.getLong(3);
                counts[week][d.getDayOfWeek().getValue() - 1][rs.getInt(2)] += n;
                total[0] += n;
            }
        }, zone.getId(), zone.getId(), a, b);

        double[][] heat = new double[7][24];
        double weightSum = 0;
        for (int w = 0; w < history; w++) {
            weightSum += history - w;
        }
        for (int d = 0; d < 7; d++) {
            for (int h = 0; h < 24; h++) {
                double v = 0;
                for (int w = 0; w < history; w++) {
                    v += (history - w) * counts[w][d][h];
                }
                heat[d][h] = round2(v / weightSum);
            }
        }

        // Xu hướng: 2 tuần gần nhất so với trung bình các tuần trước, giới hạn 0,7–1,3 để không phóng đại.
        double recent = 0;
        double older = 0;
        for (int w = 0; w < history; w++) {
            long sum = 0;
            for (int d = 0; d < 7; d++) {
                for (int h = 0; h < 24; h++) {
                    sum += counts[w][d][h];
                }
            }
            if (w < 2) {
                recent += sum;
            } else {
                older += sum;
            }
        }
        double trend = 1.0;
        if (history > 2 && older > 0) {
            double ratio = (recent / 2.0) / (older / (history - 2.0));
            trend = Math.max(0.7, Math.min(1.3, ratio));
        }
        trend = round2(trend);

        final Map<Integer, boolean[]> openHours = new HashMap<>();
        jdbc.query("select day_of_week, opens_at, closes_at from store_hours where kind = 'OPEN'",
                new RowCallbackHandler() {
                    @Override
                    public void processRow(ResultSet rs) throws SQLException {
                        Integer dayOfWeek = rs.getInt(1);
                        boolean[] hours = openHours.get(dayOfWeek);
                        if (hours == null) {
                            hours = new boolean[24];
                            openHours.put(dayOfWeek, hours);
                        }
                        LocalTime open = rs.getObject(2, LocalTime.class);
                        LocalTime close = rs.getObject(3, LocalTime.class);
                        for (int h = 0; h < 24; h++) {
                            LocalTime slotStart = LocalTime.of(h, 0);
                            LocalTime slotEnd = h == 23 ? LocalTime.MAX : LocalTime.of(h + 1, 0);
                            if (open.isBefore(slotEnd) && close.isAfter(slotStart)) {
                                hours[h] = true;
                            }
                        }
                    }
                });
        Integer machineCount = jdbc.queryForObject(
                "select count(*) from machines where admin_status = 'ACTIVE'", Integer.class);
        int machines = machineCount == null ? 0 : machineCount;
        Double cycle = jdbc.queryForObject(
                "select avg(cycle_minutes) from machines where admin_status = 'ACTIVE'", Double.class);
        double avgCycle = cycle == null ? 45 : cycle;

        List<DayForecast> out = new ArrayList<>();
        for (int i = 0; i < horizon; i++) {
            LocalDate date = today.plusDays(i);
            int d = date.getDayOfWeek().getValue() - 1;
            boolean[] open = openHours.getOrDefault(d + 1, new boolean[24]);
            List<HourForecast> hours = new ArrayList<>();
            double sum = 0;
            for (int h = 0; h < 24; h++) {
                double expected = round2(heat[d][h] * trend);
                sum += expected;
                double util = machines == 0 ? 0 : Math.min(100, round2(expected * avgCycle / (60.0 * machines) * 100));
                hours.add(new HourForecast(h, expected, util, open[h]));
            }
            List<Integer> peaks = peakHours(hours);
            out.add(new DayForecast(date, date.getDayOfWeek(), round2(sum), hours, peaks));
        }

        List<String> notes = new ArrayList<>();
        String confidence;
        if (total[0] < 30) {
            confidence = "LOW";
            notes.add("Lịch sử còn ít (" + total[0] + " lượt trong " + history + " tuần): dự báo chỉ mang tính tham khảo.");
        } else if (total[0] < 200) {
            confidence = "MEDIUM";
        } else {
            confidence = "HIGH";
        }
        if (trend != 1.0) {
            notes.add("Hai tuần gần nhất " + (trend > 1 ? "đông hơn" : "vắng hơn") + " trung bình; đã nhân hệ số "
                    + trend + ".");
        }
        notes.add("Không tính ngày lễ, thời tiết hay khuyến mãi; ngày nghỉ đột xuất vẫn hiện dự báo.");
        String method = "Trung bình có trọng số theo thứ và giờ trong " + history
                + " tuần gần nhất (tuần gần hơn nặng hơn), nhân hệ số xu hướng";
        return new Forecast(method, history, total[0], confidence, trend, machines, round2(avgCycle), out, heat, notes);
    }

    /** Tối đa 3 giờ đông nhất (số lượt dự kiến > 0), trả về theo thứ tự giờ tăng dần. */
    private static List<Integer> peakHours(List<HourForecast> hours) {
        List<HourForecast> busy = new ArrayList<>();
        for (HourForecast hour : hours) {
            if (hour.getExpectedRuns() > 0) {
                busy.add(hour);
            }
        }
        // Số lượt dự kiến giảm dần (sắp xếp ổn định: giờ bằng nhau giữ thứ tự cũ).
        Collections.sort(busy, new Comparator<HourForecast>() {
            @Override
            public int compare(HourForecast first, HourForecast second) {
                return Double.compare(second.getExpectedRuns(), first.getExpectedRuns());
            }
        });
        List<Integer> peaks = new ArrayList<>();
        for (int i = 0; i < busy.size() && i < 3; i++) {
            peaks.add(busy.get(i).getHour());
        }
        Collections.sort(peaks);
        return peaks;
    }

    private static Timestamp ts(LocalDate date, ZoneId zone) {
        return Timestamp.from(date.atStartOfDay(zone).toInstant());
    }

    private static double percent(long part, long whole) {
        return whole <= 0 ? 0 : Math.min(100, round2(part * 100.0 / whole));
    }

    private static double round2(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
