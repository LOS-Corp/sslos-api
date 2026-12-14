package com.laundry.machine;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Trạng thái hiển thị của máy (§16): Sẵn sàng · Đã giữ cho đơn · Chờ bấm START · Đang chạy · Xong, chờ lấy đồ ·
 * Cần kiểm tra lồng · Lỗi · Bảo trì · Mất kết nối. Suy ra từ admin_status + thiết bị + chặng đang mở + lịch giữ máy, không lưu trùng.
 */
@Component
@RequiredArgsConstructor
public class MachineStatusResolver {

    /** SETUP (UAT B9a): máy đang lắp đặt (gắn bo / self-test), chưa đưa vào hoạt động nên chưa mở cho khách. */
    public enum DisplayStatus { READY, RESERVED, AWAITING_START, RUNNING, AWAITING_UNLOAD, NEEDS_CHECK, ERROR, MAINTENANCE, OFFLINE, SETUP, RETIRED }

    /** Máy đã từng mở cho khách: đang hoạt động hoặc đang bảo trì. Các bước lắp đặt khác chưa mở (UAT B9a). */
    public static boolean opened(Machine.DeploymentStatus d) {
        return d == null || d == Machine.DeploymentStatus.ACTIVE || d == Machine.DeploymentStatus.MAINTENANCE;
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Live {
        private final DisplayStatus status;
        private final boolean online;
        private final String deviceId;
        private final Integer remainingSeconds;
        private final Instant busyUntil;

        public Live(DisplayStatus status, boolean online, String deviceId, Integer remainingSeconds, Instant busyUntil) {
            this.status = status;
            this.online = online;
            this.deviceId = deviceId;
            this.remainingSeconds = remainingSeconds;
            this.busyUntil = busyUntil;
        }
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;

    public Map<UUID, Live> resolve(Collection<Machine> machines) {
        Map<UUID, Live> out = new HashMap<>();
        if (machines.isEmpty()) return out;
        List<UUID> ids = new ArrayList<>();
        for (Machine machine : machines) {
            ids.add(machine.getId());
        }
        Instant now = clock.instant();
        MapSqlParameterSource p = new MapSqlParameterSource("ids", ids).addValue("now", Timestamp.from(now));

        final Map<UUID, Object[]> devices = new HashMap<>();
        jdbc.query("select machine_id, id, online, (last_status->>'remainingSeconds')::int\n"
                + "from devices where machine_id in (:ids) and link_state = 'BOUND'\n", p, new RowCallbackHandler() {
            @Override
            public void processRow(ResultSet rs) throws SQLException {
                devices.put(rs.getObject(1, UUID.class), new Object[]{rs.getString(2), rs.getBoolean(3),
                        (Integer) rs.getObject(4)});
            }
        });

        final Map<UUID, String> legs = new HashMap<>();
        jdbc.query("select machine_id, status from order_legs\n"
                + "where machine_id in (:ids) and status in ('ACTIVATED', 'RUNNING', 'AWAITING_UNLOAD')\n", p,
                new RowCallbackHandler() {
                    @Override
                    public void processRow(ResultSet rs) throws SQLException {
                        UUID id = rs.getObject(1, UUID.class);
                        String status = rs.getString(2);
                        mergeByRank(legs, id, status);
                    }
                });
        // Giặt hộ: nhân viên chạy máy (AUTHORIZED = chờ bấm START).
        jdbc.query("select machine_id, case status when 'AUTHORIZED' then 'ACTIVATED' else status end"
                + " from laundry_machine_runs\n"
                + "where machine_id in (:ids) and status in ('AUTHORIZED', 'RUNNING')\n", p, new RowCallbackHandler() {
            @Override
            public void processRow(ResultSet rs) throws SQLException {
                UUID id = rs.getObject(1, UUID.class);
                String status = rs.getString(2);
                mergeByRank(legs, id, status);
            }
        });

        // Hết giờ lấy đồ mà không ai xác nhận lồng trống: chờ nhân viên ra xem lồng (DrumCheckService).
        final java.util.Set<UUID> drumChecks = new java.util.HashSet<>();
        jdbc.query("select distinct l.machine_id from order_legs l\n"
                + "where l.machine_id in (:ids) and l.drum_check_due_at is not null and l.drum_checked_at is null\n"
                + "  and l.done_at > cast(:now as timestamptz) - interval '24 hours'\n"
                + "  and not exists (select 1 from order_legs x where x.machine_id = l.machine_id"
                + " and x.started_at > l.done_at)\n", p, new RowCallbackHandler() {
            @Override
            public void processRow(ResultSet rs) throws SQLException {
                drumChecks.add(rs.getObject(1, UUID.class));
            }
        });

        final Map<UUID, Object[]> reservations = new HashMap<>();
        jdbc.query("select machine_id, kind, ends_at from machine_reservations\n"
                + "where machine_id in (:ids) and active and starts_at <= :now and ends_at > :now\n", p,
                new RowCallbackHandler() {
                    @Override
                    public void processRow(ResultSet rs) throws SQLException {
                        reservations.put(rs.getObject(1, UUID.class), new Object[]{rs.getString(2),
                                rs.getTimestamp(3).toInstant()});
                    }
                });

        for (Machine m : machines) {
            Object[] d = devices.get(m.getId());
            boolean online = d != null && (Boolean) d[1];
            String deviceId = d == null ? null : (String) d[0];
            Integer remaining = d == null ? null : (Integer) d[2];
            Object[] r = reservations.get(m.getId());
            Instant busyUntil = r == null ? null : (Instant) r[1];
            DisplayStatus status;
            if (m.getAdminStatus() == Machine.AdminStatus.RETIRED) status = DisplayStatus.RETIRED;
            else if (m.getAdminStatus() == Machine.AdminStatus.ERROR) status = DisplayStatus.ERROR;
            else if (m.getAdminStatus() == Machine.AdminStatus.MAINTENANCE
                    || m.getDeploymentStatus() == Machine.DeploymentStatus.MAINTENANCE
                    || (r != null && "MAINTENANCE".equals(r[0]))) status = DisplayStatus.MAINTENANCE;
            else if (!online) status = DisplayStatus.OFFLINE;
            else if (!opened(m.getDeploymentStatus())) status = DisplayStatus.SETUP;
            else {
                String leg = legs.get(m.getId());
                if ("RUNNING".equals(leg)) status = DisplayStatus.RUNNING;
                else if ("AWAITING_UNLOAD".equals(leg)) status = DisplayStatus.AWAITING_UNLOAD;
                else if ("ACTIVATED".equals(leg)) status = DisplayStatus.AWAITING_START;
                else if (m.drumBlocked() || drumChecks.contains(m.getId())) status = DisplayStatus.NEEDS_CHECK;
                else if (r != null) status = DisplayStatus.RESERVED;
                else status = DisplayStatus.READY;
            }
            out.put(m.getId(), new Live(status, online, deviceId,
                    status == DisplayStatus.RUNNING ? remaining : null, busyUntil));
        }
        return out;
    }

    public Live resolve(Machine m) {
        return resolve(List.of(m)).get(m.getId());
    }

    /** Giữ trạng thái có hạng cao hơn cho mỗi máy (khi bằng hạng thì giữ giá trị đã có). */
    private static void mergeByRank(Map<UUID, String> legs, UUID id, String status) {
        String existing = legs.get(id);
        if (existing == null) {
            legs.put(id, java.util.Objects.requireNonNull(status));
            return;
        }
        if (rank(existing) >= rank(status)) {
            legs.put(id, existing);
        } else {
            legs.put(id, status);
        }
    }

    private static int rank(String status) {
        switch (status) {
            case "RUNNING":
                return 3;
            case "ACTIVATED":
                return 2;
            default:
                return 1;
        }
    }
}
