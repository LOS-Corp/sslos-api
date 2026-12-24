package com.laundry.report;

import com.laundry.common.Search;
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
 * Chủ cửa hàng: báo cáo doanh thu, hiệu suất máy; danh sách giao dịch.
 * Doanh thu gộp = tiền thực nhận (payments CAPTURED, theo received_at). Thực thu = gộp − hoàn tiền / bồi thường chủ cửa
 * hàng ghi trên phiếu báo lỗi (issue_compensations, theo decided_at, mọi cách trả).
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "Chủ cửa hàng · Báo cáo")
public class ReportController {

    private static final int MAX_DAYS = 366;
    /** Khoảng mặc định (ngày, tính cả hôm nay) của báo cáo doanh thu và danh sách giao dịch. */
    static final int DEFAULT_DAYS = 30;

    private final JdbcTemplate jdbc;
    private final StoreService store;
    private final Clock clock;

    // ==================================================================================
    // Doanh thu, hiệu suất
    // ==================================================================================

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Totals {
        private final long machineRevenueVnd;
        private final long grossVnd;
        /** Giảm giá của các đơn có khoản thu đầu tiên trong kỳ, trừ đơn hủy / không đến (HT7-01). */
        private final long discountVnd;
        /** Giá niêm yết = {@link #grossVnd} + {@link #discountVnd}. */
        private final long listedVnd;
        private final long runs;
        private final long washRuns;
        private final long dryRuns;
        private final long orders;
        private final long completedOrders;
        private final long cancelledOrders;
        private final long noShowOrders;
        /** Trung bình mỗi đơn có thu tiền trong kỳ = đã thu ÷ {@link #paidOrders} (UAT OWN-05). */
        private final long averageOrderVnd;
        /** Số đơn có ít nhất một khoản tiền về trong kỳ (cùng cách đếm với bảng theo dịch vụ). */
        private final long paidOrders;
        /** Hoàn tiền / bồi thường ghi trong kỳ (theo ngày quyết định), mọi cách trả. */
        private final long compensationVnd;
        /** Phần của {@link #compensationVnd} trả bằng tiền mặt. */
        private final long cashCompensationVnd;
        /** Thực thu = {@link #grossVnd} − {@link #compensationVnd}; có thể âm khi kỳ chỉ có khoản hoàn. */
        private final long netVnd;

        public Totals(long machineRevenueVnd, long grossVnd, long runs, long washRuns, long dryRuns, long orders, long completedOrders, long cancelledOrders, long noShowOrders, long averageOrderVnd, long paidOrders, long compensationVnd, long cashCompensationVnd, long discountVnd) {
            this.discountVnd = discountVnd;
            this.listedVnd = grossVnd + discountVnd;
            this.cashCompensationVnd = cashCompensationVnd;
            this.machineRevenueVnd = machineRevenueVnd;
            this.grossVnd = grossVnd;
            this.runs = runs;
            this.washRuns = washRuns;
            this.dryRuns = dryRuns;
            this.orders = orders;
            this.completedOrders = completedOrders;
            this.cancelledOrders = cancelledOrders;
            this.noShowOrders = noShowOrders;
            this.averageOrderVnd = averageOrderVnd;
            this.paidOrders = paidOrders;
            this.compensationVnd = compensationVnd;
            this.netVnd = grossVnd - compensationVnd;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class DayRow {
        private final LocalDate date;
        private final long grossVnd;
        /** Như {@link Totals#getDiscountVnd()}. */
        private final long discountVnd;
        private final long runs;
        private final long orders;

        public DayRow(LocalDate date, long grossVnd, long discountVnd, long runs, long orders) {
            this.discountVnd = discountVnd;
            this.date = date;
            this.grossVnd = grossVnd;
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
        /** Lượt bị gián đoạn hoặc bỏ dở; đã nằm trong {@link #runs}. */
        private final long interrupted;
        /** Mẻ giặt hộ; đã nằm trong {@link #runs}, không có giá theo lượt. */
        private final long assistedRuns;
        private final double utilizationPercent;

        public MachineRow(UUID machineId, String code, String displayName, String type, long runs, long runMinutes, long revenueVnd, long interrupted, long assistedRuns, double utilizationPercent) {
            this.assistedRuns = assistedRuns;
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

        public RevenueReport(LocalDate from, LocalDate to, String timezone, long openMinutes, Totals totals, Totals previous, List<DayRow> daily, List<ServiceRow> byService, List<MachineRow> byMachine, List<HourRow> byHour) {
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
        }
    }

    @GetMapping("/api/owner/reports/revenue")
    @Operation(summary = "Doanh thu, hiệu suất máy trong [from, to] (ngày theo giờ cửa hàng); kèm kỳ trước cùng độ dài")
    @Transactional(readOnly = true)
    public RevenueReport revenue(@RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to) {
        StoreSettings s = store.settings();
        ZoneId zone = s.zone();
        LocalDate today = LocalDate.ofInstant(clock.instant(), zone);
        LocalDate end = to != null ? to : today;
        LocalDate start = from != null ? from : end.minusDays(DEFAULT_DAYS - 1);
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

        Totals totals = totals(a, b);
        Totals previous = totals(ts(start.minusDays(span), zone), a);

        final Map<LocalDate, long[]> days = new LinkedHashMap<>();
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            days.put(d, new long[4]);
        }
        jdbc.query("select (received_at at time zone ?)::date d, sum(amount) from payments\n"
                + "where status = 'CAPTURED' and received_at >= ? and received_at < ? group by d\n", new RowCallbackHandler() {
            @Override
            public void processRow(ResultSet rs) throws SQLException {
                long[] v = days.get(rs.getObject(1, LocalDate.class));
                if (v != null) {
                    v[0] = rs.getLong(2);
                }
            }
        }, tz, a, b);
        jdbc.query("select (started_at at time zone ?)::date, count(*) from " + RUNS + "\n"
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
        jdbc.query("select (first_paid at time zone ?)::date, sum(discount_amount) from " + DISCOUNTS + "\n"
                + "where first_paid >= ? and first_paid < ? group by 1\n", (RowCallbackHandler) rs -> {
            long[] v = days.get(rs.getObject(1, LocalDate.class));
            if (v != null) {
                v[1] = rs.getLong(2);
            }
        }, tz, a, b);
        List<DayRow> daily = new ArrayList<>();
        for (Map.Entry<LocalDate, long[]> e : days.entrySet()) {
            long[] v = e.getValue();
            daily.add(new DayRow(e.getKey(), v[0], v[1], v[2], v[3]));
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
                + "       count(runs.id) filter (where runs.started_at is not null),\n"
                + "       coalesce(sum(" + ReportSql.RUN_SECONDS + "), 0) / 60,\n"
                + "       coalesce(sum(" + ReportSql.RUN_VALUE + "), 0),\n"
                + "       count(runs.id) filter (where " + ReportSql.STOPPED_EARLY + "),\n"
                + "       count(runs.id) filter (where runs.assisted)\n"
                + "from machines m\n"
                + "left join " + RUNS + " on runs.machine_id = m.id and runs.started_at >= ? and runs.started_at < ?\n"
                + "where m.admin_status <> 'RETIRED' or runs.id is not null\n"
                + "group by m.id, m.code, m.display_name, m.machine_type, m.display_order\n"
                + "order by m.machine_type desc, m.display_order, m.code\n", new RowMapper<MachineRow>() {
            @Override
            public MachineRow mapRow(ResultSet rs, int rowNum) throws SQLException {
                long minutes = Math.round(rs.getDouble(6));
                return new MachineRow(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getLong(5), minutes, rs.getLong(7), rs.getLong(8), rs.getLong(9), percent(minutes, openMinutes));
            }
        }, a, b);

        long machines = Math.max(1, byMachine.size());
        final long[] hourRuns = new long[24];
        jdbc.query("select extract(hour from started_at at time zone ?)::int, count(*) from " + RUNS + "\n"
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
        return new RevenueReport(start, end, tz, openMinutes, totals, previous, daily, byService, byMachine, byHour);
    }

    private static final String RUNS = ReportSql.RUNS;
    /** Mỗi đơn dùng mã giảm giá một dòng, theo lúc thu khoản đầu tiên; đơn hủy / không đến thì chưa bán gì nên không tính. */
    private static final String DISCOUNTS = "(select o.discount_amount, min(p.received_at) as first_paid\n"
            + "  from orders o join payments p on p.order_id = o.id and p.status = 'CAPTURED'\n"
            + "  where o.discount_amount > 0 and o.status not in ('CANCELLED', 'NO_SHOW', 'EXPIRED') group by o.id, o.discount_amount) discounts";

    private Totals totals(Timestamp a, Timestamp b) {
        return jdbc.queryForObject("select (select coalesce(sum(amount), 0) from payments where status = 'CAPTURED' and received_at >= ? and received_at < ?),\n"
                + "       (select count(*) filter (where machine_type = 'WASHER') from " + RUNS + " where started_at >= ? and started_at < ?),\n"
                + "       (select count(*) filter (where machine_type = 'DRYER') from " + RUNS + " where started_at >= ? and started_at < ?),\n"
                + "       (select count(*) from orders where created_at >= ? and created_at < ? and status not in ('HOLD', 'EXPIRED')),\n"
                + "       (select count(*) from orders where created_at >= ? and created_at < ? and status = 'COMPLETED'),\n"
                + "       (select count(*) from orders where created_at >= ? and created_at < ? and status = 'CANCELLED'),\n"
                + "       (select count(*) from orders where created_at >= ? and created_at < ? and status = 'NO_SHOW'),\n"
                + "       (select count(distinct order_id) from payments where status = 'CAPTURED' and order_id is not null and received_at >= ? and received_at < ?),\n"
                + "       (select coalesce(sum(amount), 0) from issue_compensations where decided_at >= ? and decided_at < ?),\n"
                + "       (select coalesce(sum(amount), 0) from issue_compensations where method = 'CASH' and decided_at >= ? and decided_at < ?),\n"
                + "       (select coalesce(sum(discount_amount), 0) from " + DISCOUNTS + " where first_paid >= ? and first_paid < ?)\n",
                new RowMapper<Totals>() {
                    @Override
                    public Totals mapRow(ResultSet rs, int rowNum) throws SQLException {
                        long gross = rs.getLong(1);
                        long wash = rs.getLong(2);
                        long dry = rs.getLong(3);
                        long orders = rs.getLong(4);
                        long paidOrders = rs.getLong(8);
                        return new Totals(gross, gross, wash + dry, wash, dry, orders,
                                rs.getLong(5), rs.getLong(6), rs.getLong(7), averagePerPaidOrder(gross, paidOrders), paidOrders,
                                rs.getLong(9), rs.getLong(10), rs.getLong(11));
                    }
                }, a, b, a, b, a, b, a, b, a, b, a, b, a, b, a, b, a, b, a, b, a, b);
    }

    /**
     * UAT OWN-05: trung bình chia cho đơn có thu tiền trong kỳ, không chia cho đơn hủy / không đến (không trả đồng nào), để
     * khớp với bảng theo dịch vụ.
     */
    static long averagePerPaidOrder(long grossVnd, long paidOrders) {
        return paidOrders <= 0 ? 0 : Math.round(grossVnd / (double) paidOrders);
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
                        // Khung đóng 23:59 là mở tới nửa đêm (StoreCalendar): 00:00–23:59 = 1440 phút.
                        long minutes = close.isBefore(LocalTime.of(23, 59))
                                ? Duration.between(open, close).toMinutes()
                                : Duration.between(open, LocalTime.MAX).toMinutes() + 1;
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
                "select avg(cycle_minutes) from " + RUNS + " where started_at >= ? and started_at < ?",
                Double.class, a, b);
        if (avg != null) {
            return avg;
        }
        Double machines = jdbc.queryForObject(
                "select avg(cycle_minutes) from machines where admin_status = 'ACTIVE'", Double.class);
        return machines == null ? 45 : machines;
    }

    // ==================================================================================
    // Hoàn tiền / bồi thường
    // ==================================================================================

    /** Một khoản hoàn / bồi thường trong kỳ (HT6-12). */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class CompensationRow {
        private final UUID id;
        private final UUID issueId;
        /** Mã phiếu 6 ký tự khách đọc được. */
        private final String issueReference;
        private final UUID orderId;
        private final String orderCode;
        private final long amountVnd;
        private final String method;
        private final String transferReference;
        private final String recipientName;
        private final String note;
        private final String decidedByName;
        private final Instant decidedAt;

        public CompensationRow(UUID id, UUID issueId, UUID orderId, String orderCode, long amountVnd, String method, String transferReference, String recipientName, String note, String decidedByName, Instant decidedAt) {
            this.id = id;
            this.issueId = issueId;
            this.issueReference = issueId.toString().substring(0, 6).toUpperCase();
            this.orderId = orderId;
            this.orderCode = orderCode;
            this.amountVnd = amountVnd;
            this.method = method;
            this.transferReference = transferReference;
            this.recipientName = recipientName;
            this.note = note;
            this.decidedByName = decidedByName;
            this.decidedAt = decidedAt;
        }
    }

    @GetMapping("/api/owner/reports/compensations")
    @Operation(summary = "Từng khoản hoàn tiền / bồi thường ghi trong [from, to], mới trước; tổng khớp compensationVnd của báo cáo doanh thu")
    @Transactional(readOnly = true)
    public PageResponse<CompensationRow> compensations(@RequestParam(required = false) LocalDate from,
                                                       @RequestParam(required = false) LocalDate to,
                                                       @RequestParam(defaultValue = "0") int page,
                                                       @RequestParam(defaultValue = "50") int size) {
        ZoneId zone = store.settings().zone();
        LocalDate end = to != null ? to : LocalDate.ofInstant(clock.instant(), zone);
        LocalDate start = from != null ? from : end.minusDays(DEFAULT_DAYS - 1);
        if (end.isBefore(start) || ChronoUnit.DAYS.between(start, end) >= MAX_DAYS) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Khoảng ngày không hợp lệ (tối đa " + MAX_DAYS + " ngày)");
        }
        Timestamp a = ts(start, zone);
        Timestamp b = ts(end.plusDays(1), zone);
        int limit = Math.min(Math.max(size, 1), 200);
        int number = Math.max(page, 0);
        Long total = jdbc.queryForObject("select count(*) from issue_compensations where decided_at >= ? and decided_at < ?", Long.class, a, b);
        List<CompensationRow> rows = jdbc.query("select c.id, c.issue_id, r.order_id, o.code, c.amount, c.method, c.transfer_reference,\n"
                + "       c.recipient_name, c.note, u.full_name, c.decided_at\n"
                + "from issue_compensations c join issue_reports r on r.id = c.issue_id\n"
                + "left join orders o on o.id = r.order_id left join users u on u.id = c.decided_by\n"
                + "where c.decided_at >= ? and c.decided_at < ? order by c.decided_at desc, c.id limit ? offset ?",
                (rs, n) -> new CompensationRow(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                        rs.getString(4), rs.getLong(5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9),
                        rs.getString(10), rs.getTimestamp(11).toInstant()),
                a, b, limit, (long) number * limit);
        long count = total == null ? 0 : total;
        return new PageResponse<>(rows, number, limit, count, (int) ((count + limit - 1) / limit));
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

        public TransactionPage(PageResponse<TransactionRow> page, long capturedVnd, long rejectedVnd) {
            this.page = page;
            this.capturedVnd = capturedVnd;
            this.rejectedVnd = rejectedVnd;
        }
    }

    @GetMapping("/api/owner/payments")
    @Operation(summary = "Giao dịch thu tiền (payOS, SePay, ví) trong khoảng ngày, kể cả tiền về bị từ chối (muộn / sai số)")
    @Transactional(readOnly = true)
    public TransactionPage payments(@RequestParam(required = false) LocalDate from,
                                    @RequestParam(required = false) LocalDate to,
                                    @RequestParam(required = false) String q,
                                    @RequestParam(defaultValue = "0") int page,
                                    @RequestParam(defaultValue = "50") int size) {
        ZoneId zone = store.settings().zone();
        LocalDate end = to != null ? to : LocalDate.ofInstant(clock.instant(), zone);
        // UAT OWN-05: cùng mặc định 30 ngày với báo cáo doanh thu để hai thẻ đối chiếu được.
        LocalDate start = from != null ? from : end.minusDays(DEFAULT_DAYS - 1);
        if (end.isBefore(start) || ChronoUnit.DAYS.between(start, end) >= MAX_DAYS) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Khoảng ngày không hợp lệ (tối đa " + MAX_DAYS + " ngày)");
        }
        Timestamp a = ts(start, zone);
        Timestamp b = ts(end.plusDays(1), zone);
        String union ="select 'PAYMENT'::text source, p.id, p.receipt_no::text reference, o.code::text order_code,\n"
                + "       o.service::text service, p.method::text method, p.status::text status, p.amount,\n"
                + "       p.received_at at_time, p.reject_reason::text note\n"
                + "from payments p left join orders o on o.id = p.order_id\n"
                + "where p.received_at >= ? and p.received_at < ?\n";
        String filter = " where true";
        List<Object> args = new ArrayList<>(List.of(a, b));
        if (q != null && !q.isBlank()) {
            filter += " and (lower(coalesce(reference, '')) like ? or lower(coalesce(order_code, '')) like ?"
                    + " or " + Search.sql("coalesce(note, '')") + " like ?)";
            String like = Search.like(q);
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
        final long[] sums = new long[2];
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
                    }
                }, a, b);
        long totalItems = total == null ? 0 : total;
        return new TransactionPage(new PageResponse<>(rows, Math.max(page, 0), limit, totalItems,
                (int) Math.ceil(totalItems / (double) limit)), sums[0], sums[1]);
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
