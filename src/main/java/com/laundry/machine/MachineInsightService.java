package com.laundry.machine;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.laundry.machine.MachineDtos.MachineView;
import com.laundry.machine.MachineDtos.MaintenanceView;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Số liệu và lịch sử của một máy cho màn Chi tiết máy (chỉ đọc). Một "lượt chạy" là một chặng đơn (order_legs) mà máy
 * đã thật sự chạy (started_at có giá trị, không bị hủy); doanh thu tính theo giá chặng lúc đặt. Ngày tính theo múi giờ
 * cửa hàng (store_settings.timezone).
 */
@Service
@RequiredArgsConstructor
public class MachineInsightService {

    public static final int MAX_DAYS = 90;

    private final MachineService machines;
    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class DeviceInfo {
        private final String id;
        private final String linkState;
        private final boolean online;
        private final Instant lastSeenAt;
        private final String firmwareVersion;
        private final Integer rssi;
        private final String ip;
        private final String fingerprint;

        public DeviceInfo(String id, String linkState, boolean online, Instant lastSeenAt, String firmwareVersion, Integer rssi, String ip, String fingerprint) {
            this.id = id;
            this.linkState = linkState;
            this.online = online;
            this.lastSeenAt = lastSeenAt;
            this.firmwareVersion = firmwareVersion;
            this.rssi = rssi;
            this.ip = ip;
            this.fingerprint = fingerprint;
        }
    }

    /** runMinutes: tổng phút máy thật sự chạy; interrupted: lượt bị ngắt giữa chừng (máy hỏng, mất điện). */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Kpi {
        private final int runs;
        private final long revenueVnd;
        private final int runMinutes;
        private final int interrupted;

        public Kpi(int runs, long revenueVnd, int runMinutes, int interrupted) {
            this.runs = runs;
            this.revenueVnd = revenueVnd;
            this.runMinutes = runMinutes;
            this.interrupted = interrupted;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class DayStat {
        private final LocalDate date;
        private final int runs;
        private final long revenueVnd;

        public DayStat(LocalDate date, int runs, long revenueVnd) {
            this.date = date;
            this.runs = runs;
            this.revenueVnd = revenueVnd;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Upcoming {
        private final String orderCode;
        private final String service;
        private final int legNo;
        private final String legStatus;
        private final Instant startsAt;
        private final Instant endsAt;

        public Upcoming(String orderCode, String service, int legNo, String legStatus, Instant startsAt, Instant endsAt) {
            this.orderCode = orderCode;
            this.service = service;
            this.legNo = legNo;
            this.legStatus = legStatus;
            this.startsAt = startsAt;
            this.endsAt = endsAt;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Insight {
        private final MachineView machine;
        private final DeviceInfo device;
        private final String timezone;
        private final int periodDays;
        private final Kpi today;
        private final Kpi period;
        private final List<DayStat> daily;
        private final List<Upcoming> upcoming;
        private final List<MaintenanceView> maintenance;

        public Insight(MachineView machine, DeviceInfo device, String timezone, int periodDays, Kpi today, Kpi period, List<DayStat> daily, List<Upcoming> upcoming, List<MaintenanceView> maintenance) {
            this.machine = machine;
            this.device = device;
            this.timezone = timezone;
            this.periodDays = periodDays;
            this.today = today;
            this.period = period;
            this.daily = daily;
            this.upcoming = upcoming;
            this.maintenance = maintenance;
        }
    }

    /**
     * Một dòng lịch sử. kind: RUN (lượt chạy), COMMAND (lệnh nhân viên gửi), ADMIN (đổi giá/trạng thái/bảo trì...),
     * DEVICE (gắn/gỡ bo). action: mã gốc (trạng thái chặng hoặc mã nhật ký) để giao diện dịch nhãn.
     */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ActivityItem {
        private final Instant at;
        private final String kind;
        private final String action;
        private final String reason;
        private final String actor;
        private final String orderCode;
        private final Long amountVnd;
        private final Integer minutes;
        private final Map<String, Object> data;

        public ActivityItem(Instant at, String kind, String action, String reason, String actor, String orderCode, Long amountVnd, Integer minutes, Map<String, Object> data) {
            this.at = at;
            this.kind = kind;
            this.action = action;
            this.reason = reason;
            this.actor = actor;
            this.orderCode = orderCode;
            this.amountVnd = amountVnd;
            this.minutes = minutes;
            this.data = data;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    private static final class Leg {
        private final Instant startedAt;
        private final Instant endedAt;
        private final long price;
        private final String status;

        /** Jackson đọc JSON qua constructor này (như record trước đây). */
        @JsonCreator
        private Leg(Instant startedAt, Instant endedAt, long price, String status) {
            this.startedAt = startedAt;
            this.endedAt = endedAt;
            this.price = price;
            this.status = status;
        }
    }

    @Transactional(readOnly = true)
    public Insight insight(UUID machineId, int requestedDays) {
        MachineView machine = machines.view(machineId);
        int days = Math.clamp(requestedDays, 1, MAX_DAYS);
        ZoneId zone = storeZone();
        Instant now = clock.instant();
        LocalDate today = LocalDate.ofInstant(now, zone);
        LocalDate first = today.minusDays(days - 1L);
        Instant periodStart = first.atStartOfDay(zone).toInstant();

        List<Leg> legs = jdbc.query("select started_at, coalesce(finished_at, done_at, expected_end_at) as ended_at,"
                        + " price_amount, status\n"
                        + "from order_legs\n"
                        + "where machine_id = :id and started_at is not null and status <> 'CANCELLED'"
                        + " and started_at >= :from\n",
                new MapSqlParameterSource("id", machineId).addValue("from", Timestamp.from(periodStart)),
                new RowMapper<Leg>() {
                    @Override
                    public Leg mapRow(ResultSet rs, int i) throws SQLException {
                        Instant startedAt = rs.getTimestamp(1).toInstant();
                        Instant endedAt = rs.getTimestamp(2) == null ? null : rs.getTimestamp(2).toInstant();
                        return new Leg(startedAt, endedAt, rs.getLong(3), rs.getString(4));
                    }
                });

        Map<LocalDate, long[]> byDay = new LinkedHashMap<>();
        for (LocalDate d = first; !d.isAfter(today); d = d.plusDays(1)) byDay.put(d, new long[2]);
        int[] periodTotals = new int[3];
        long periodRevenue = 0;
        int[] todayTotals = new int[3];
        long todayRevenue = 0;
        for (Leg leg : legs) {
            LocalDate day = LocalDate.ofInstant(leg.getStartedAt(), zone);
            int minutes = runMinutes(leg, now);
            boolean interrupted = "INTERRUPTED".equals(leg.getStatus());
            long[] bucket = byDay.get(day);
            if (bucket != null) {
                bucket[0]++;
                bucket[1] += leg.getPrice();
            }
            periodTotals[0]++;
            periodTotals[1] += minutes;
            if (interrupted) periodTotals[2]++;
            periodRevenue += leg.getPrice();
            if (day.equals(today)) {
                todayTotals[0]++;
                todayTotals[1] += minutes;
                if (interrupted) todayTotals[2]++;
                todayRevenue += leg.getPrice();
            }
        }
        List<DayStat> daily = new ArrayList<>();
        for (Map.Entry<LocalDate, long[]> e : byDay.entrySet()) {
            long[] totals = e.getValue();
            daily.add(new DayStat(e.getKey(), (int) totals[0], totals[1]));
        }

        List<Upcoming> upcoming = jdbc.query("select o.code, o.service, l.leg_no, l.status, r.starts_at, r.ends_at\n"
                        + "from order_legs l\n"
                        + "join orders o on o.id = l.order_id\n"
                        + "join machine_reservations r on r.id = l.reservation_id\n"
                        + "where l.machine_id = :id and r.active and r.ends_at > :now\n"
                        + "  and l.status in ('SCHEDULED', 'ACTIVATED', 'RUNNING', 'AWAITING_UNLOAD')\n"
                        + "order by r.starts_at\n"
                        + "limit 8\n",
                new MapSqlParameterSource("id", machineId).addValue("now", Timestamp.from(now)),
                new RowMapper<Upcoming>() {
                    @Override
                    public Upcoming mapRow(ResultSet rs, int i) throws SQLException {
                        return new Upcoming(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getString(4),
                                rs.getTimestamp(5).toInstant(), rs.getTimestamp(6).toInstant());
                    }
                });

        return new Insight(machine, device(machineId), zone.getId(), days,
                new Kpi(todayTotals[0], todayRevenue, todayTotals[1], todayTotals[2]),
                new Kpi(periodTotals[0], periodRevenue, periodTotals[1], periodTotals[2]),
                daily, upcoming, machines.maintenance(machineId));
    }

    /** Lịch sử mới nhất trước: lượt chạy, lệnh, thao tác quản lý và gắn/gỡ bo của máy. */
    @Transactional(readOnly = true)
    public List<ActivityItem> activity(UUID machineId, int requestedLimit) {
        machines.get(machineId);
        int limit = Math.clamp(requestedLimit, 1, 200);
        MapSqlParameterSource p = new MapSqlParameterSource("id", machineId)
                .addValue("idText", machineId.toString()).addValue("limit", limit);
        List<ActivityItem> runs = jdbc.query("select l.started_at, l.status, o.code, l.price_amount,"
                        + " l.cycle_minutes + l.extra_minutes,\n"
                        + "       l.interruption_reason, l.stopped_by_customer\n"
                        + "from order_legs l join orders o on o.id = l.order_id\n"
                        + "where l.machine_id = :id and l.started_at is not null\n"
                        + "order by l.started_at desc\n"
                        + "limit :limit\n", p,
                new RowMapper<ActivityItem>() {
                    @Override
                    public ActivityItem mapRow(ResultSet rs, int i) throws SQLException {
                        Map<String, Object> data = new LinkedHashMap<>();
                        if (rs.getBoolean(7)) data.put("stoppedByCustomer", true);
                        return new ActivityItem(rs.getTimestamp(1).toInstant(), "RUN", rs.getString(2),
                                rs.getString(6), null, rs.getString(3), rs.getLong(4), rs.getInt(5), data);
                    }
                });
        List<ActivityItem> logs = jdbc.query("select a.occurred_at, a.action, a.reason,"
                        + " coalesce(u.full_name, a.actor_type) as actor,\n"
                        + "       a.entity_type, a.after_data::text, a.before_data::text\n"
                        + "from audit_logs a left join users u on u.id = a.actor_user_id\n"
                        + "where (a.entity_type = 'machine' and a.entity_id = :idText)\n"
                        + "   or (a.entity_type = 'device' and a.action in ('DEVICE_BOUND', 'DEVICE_UNBOUND')\n"
                        + "       and (a.after_data ->> 'machineId' = :idText"
                        + " or a.before_data ->> 'machineId' = :idText))\n"
                        + "order by a.occurred_at desc\n"
                        + "limit :limit\n", p,
                new RowMapper<ActivityItem>() {
                    @Override
                    public ActivityItem mapRow(ResultSet rs, int i) throws SQLException {
                        String action = rs.getString(2);
                        String kind;
                        if ("device".equals(rs.getString(5))) {
                            kind = "DEVICE";
                        } else if ("MACHINE_COMMAND".equals(action)) {
                            kind = "COMMAND";
                        } else {
                            kind = "ADMIN";
                        }
                        Map<String, Object> data = new LinkedHashMap<>();
                        if (rs.getString(6) != null) data.put("after", rs.getString(6));
                        if (rs.getString(7) != null) data.put("before", rs.getString(7));
                        return new ActivityItem(rs.getTimestamp(1).toInstant(), kind, action, rs.getString(3),
                                rs.getString(4), null, null, null, data);
                    }
                });
        List<ActivityItem> all = new ArrayList<>(runs.size() + logs.size());
        all.addAll(runs);
        all.addAll(logs);
        // Mới nhất trước.
        Collections.sort(all, new Comparator<ActivityItem>() {
            @Override
            public int compare(ActivityItem a, ActivityItem b) {
                return b.getAt().compareTo(a.getAt());
            }
        });
        return all.size() > limit ? all.subList(0, limit) : all;
    }

    private DeviceInfo device(UUID machineId) {
        List<DeviceInfo> found = jdbc.query("select id, link_state, online, last_seen_at, firmware_version, last_rssi,"
                        + " last_ip, key_fingerprint\n"
                        + "from devices where machine_id = :id\n", new MapSqlParameterSource("id", machineId),
                new RowMapper<DeviceInfo>() {
                    @Override
                    public DeviceInfo mapRow(ResultSet rs, int i) throws SQLException {
                        String id = rs.getString(1);
                        String linkState = rs.getString(2);
                        boolean online = rs.getBoolean(3);
                        Instant lastSeenAt = rs.getTimestamp(4) == null ? null : rs.getTimestamp(4).toInstant();
                        return new DeviceInfo(id, linkState, online, lastSeenAt,
                                rs.getString(5), (Integer) rs.getObject(6), rs.getString(7), rs.getString(8));
                    }
                });
        return found.isEmpty() ? null : found.getFirst();
    }

    private ZoneId storeZone() {
        List<String> tz = jdbc.queryForList("select timezone from store_settings where id = 1", Map.of(), String.class);
        try {
            return tz.isEmpty() ? ZoneId.of("Asia/Ho_Chi_Minh") : ZoneId.of(tz.getFirst());
        } catch (RuntimeException e) {
            return ZoneId.of("Asia/Ho_Chi_Minh");
        }
    }

    /** Phút máy đã chạy: tới lúc kết thúc, hoặc tới bây giờ nếu đang chạy. */
    private static int runMinutes(Leg leg, Instant now) {
        Instant end = leg.getEndedAt() == null || leg.getEndedAt().isAfter(now) ? now : leg.getEndedAt();
        return (int) Math.max(0, Duration.between(leg.getStartedAt(), end).toMinutes());
    }
}
