package com.laundry.report;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Chủ cửa hàng: cảnh báo cần xử lý (máy lỗi, mất kết nối, bị chặn, sắp / cần bảo trì, báo lỗi của khách, tủ locker,
 * đơn giặt hộ trễ) và gợi ý vận hành (bảo trì, khuyến mãi giờ thấp điểm, bất thường).
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "Chủ cửa hàng · Cảnh báo và gợi ý")
public class OwnerAlertController {

    /** Bo im lặng quá lâu thì coi là mất kết nối (giống job chuyển lượt khỏi máy mất kết nối). */
    static final Duration OFFLINE_GRACE = Duration.ofMinutes(2);

    private final JdbcTemplate jdbc;
    private final InsightService insights;
    private final Clock clock;

    public enum Severity { HIGH, MEDIUM, INFO }

    /** {@code refType}: MACHINE, LOCKER, ISSUE, ORDER. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Alert {
        private final String kind;
        private final Severity severity;
        private final String title;
        private final String detail;
        private final String refType;
        private final UUID refId;
        private final Instant at;

        public Alert(String kind, Severity severity, String title, String detail, String refType, UUID refId, Instant at) {
            this.kind = kind;
            this.severity = severity;
            this.title = title;
            this.detail = detail;
            this.refType = refType;
            this.refId = refId;
            this.at = at;
        }
    }

    @GetMapping("/api/owner/reports/insights")
    @Operation(summary = "Gợi ý bảo trì (khung giờ vắng nhất), khuyến mãi giờ thấp điểm, máy dùng bất thường (thống kê)")
    public InsightService.Insights insights() {
        return insights.insights();
    }

    @GetMapping("/api/owner/alerts")
    @Operation(summary = "Cảnh báo cần xử lý, sắp theo mức độ: máy lỗi / mất kết nối / bị chặn, bảo trì, báo lỗi, tủ, giặt hộ")
    @Transactional(readOnly = true)
    public List<Alert> alerts() {
        final Instant now = clock.instant();
        final List<Alert> out = new ArrayList<>();

        // Máy đang báo lỗi.
        jdbc.query("select id, code, coalesce(status_reason, ''), updated_at from machines"
                + " where admin_status = 'ERROR'\n", new RowCallbackHandler() {
            @Override
            public void processRow(ResultSet rs) throws SQLException {
                String title = "Máy " + rs.getString(2) + " đang lỗi";
                String detail = rs.getString(3);
                UUID machineId = rs.getObject(1, UUID.class);
                out.add(new Alert("MACHINE_ERROR", Severity.HIGH, title, detail, "MACHINE", machineId,
                        ts(rs.getTimestamp(4))));
            }
        });

        // Máy đang bán mà bo chưa gắn hoặc mất kết nối.
        jdbc.query("select m.id, m.code, d.id, d.last_seen_at from machines m\n"
                + "left join devices d on d.machine_id = m.id and d.link_state = 'BOUND'\n"
                + "where m.admin_status = 'ACTIVE'\n"
                + "  and (d.id is null or (not d.online and coalesce(d.last_seen_at, 'epoch') < ?))\n",
                new RowCallbackHandler() {
                    @Override
                    public void processRow(ResultSet rs) throws SQLException {
                        String title = "Máy " + rs.getString(2)
                                + (rs.getString(3) == null ? " chưa gắn thiết bị" : " mất kết nối");
                        String detail = rs.getTimestamp(4) == null
                                ? "Chưa thấy tín hiệu"
                                : "Tín hiệu cuối lúc " + rs.getTimestamp(4).toInstant();
                        UUID machineId = rs.getObject(1, UUID.class);
                        out.add(new Alert("MACHINE_OFFLINE", Severity.HIGH, title, detail, "MACHINE", machineId,
                                ts(rs.getTimestamp(4))));
                    }
                }, Timestamp.from(now.minus(OFFLINE_GRACE)));

        // Máy bị chặn: lệnh kích hoạt / mở máy thất bại liên tiếp trong 24 giờ.
        jdbc.query("select m.id, m.code, count(*), max(c.created_at) from device_commands c\n"
                + "join devices d on d.id = c.device_id join machines m on m.id = d.machine_id\n"
                + "where c.created_at >= ? and c.command_type in ('AUTHORIZE_START', 'START_APPROVAL')\n"
                + "  and c.status in ('FAILED', 'TIMEOUT')\n"
                + "group by m.id, m.code having count(*) >= 2\n", new RowCallbackHandler() {
            @Override
            public void processRow(ResultSet rs) throws SQLException {
                String title = "Máy " + rs.getString(2) + " không nhận lệnh kích hoạt";
                String detail = rs.getLong(3) + " lệnh thất bại trong 24 giờ";
                UUID machineId = rs.getObject(1, UUID.class);
                out.add(new Alert("MACHINE_BLOCKED", Severity.HIGH, title, detail, "MACHINE", machineId,
                        ts(rs.getTimestamp(4))));
            }
        }, Timestamp.from(now.minus(Duration.ofHours(24))));

        // Lượt bị gián đoạn trong 24 giờ.
        jdbc.query("select m.id, m.code, count(*), max(l.updated_at) from order_legs l"
                + " join machines m on m.id = l.machine_id\n"
                + "where l.status = 'INTERRUPTED' and l.updated_at >= ? group by m.id, m.code\n",
                new RowCallbackHandler() {
                    @Override
                    public void processRow(ResultSet rs) throws SQLException {
                        String title = "Máy " + rs.getString(2) + " có lượt bị gián đoạn";
                        String detail = rs.getLong(3) + " lượt trong 24 giờ";
                        UUID machineId = rs.getObject(1, UUID.class);
                        out.add(new Alert("RUN_INTERRUPTED", Severity.MEDIUM, title, detail, "MACHINE", machineId,
                                ts(rs.getTimestamp(4))));
                    }
                }, Timestamp.from(now.minus(Duration.ofHours(24))));

        // Bảo trì đang diễn ra hoặc bắt đầu trong 24 giờ tới.
        jdbc.query("select m.id, m.code, r.starts_at, r.ends_at, r.note from machine_reservations r\n"
                + "join machines m on m.id = r.machine_id\n"
                + "where r.kind = 'MAINTENANCE' and r.active and r.ends_at > ? and r.starts_at < ?\n"
                + "order by r.starts_at\n", new RowCallbackHandler() {
            @Override
            public void processRow(ResultSet rs) throws SQLException {
                boolean running = rs.getTimestamp(3).toInstant().isBefore(now);
                String title = "Máy " + rs.getString(2) + (running ? " đang bảo trì" : " sắp bảo trì");
                String detail = rs.getString(5);
                UUID machineId = rs.getObject(1, UUID.class);
                out.add(new Alert("MAINTENANCE_SCHEDULED", Severity.INFO, title, detail, "MACHINE", machineId,
                        ts(rs.getTimestamp(3))));
            }
        }, Timestamp.from(now), Timestamp.from(now.plus(Duration.ofHours(24))));

        // Máy nên bảo trì (theo thống kê).
        for (InsightService.MaintenanceSuggestion s : insights.maintenance()) {
            out.add(new Alert("MAINTENANCE_DUE", Severity.MEDIUM, "Máy " + s.getCode() + " nên bảo trì", s.getReason(),
                    "MACHINE", s.getMachineId(), s.getSuggestedStart()));
        }

        // Yêu cầu của khách gửi chủ cửa hàng (hoàn tiền, giặt hộ, dịch vụ) chưa xử lý xong.
        jdbc.query("select id, category, description, created_at from issue_reports\n"
                + "where status in ('OPEN', 'IN_PROGRESS') and target = 'STORE' order by created_at\n",
                new RowCallbackHandler() {
                    @Override
                    public void processRow(ResultSet rs) throws SQLException {
                        boolean refund = "REFUND".equals(rs.getString(2));
                        Severity severity = refund ? Severity.HIGH : Severity.MEDIUM;
                        String title = refund
                                ? "Khách yêu cầu hoàn tiền"
                                : "Yêu cầu của khách (" + rs.getString(2) + ")";
                        String detail = truncate(rs.getString(3));
                        UUID issueId = rs.getObject(1, UUID.class);
                        out.add(new Alert("CUSTOMER_ISSUE", severity, title, detail, "ISSUE", issueId,
                                ts(rs.getTimestamp(4))));
                    }
                });

        // Tủ locker mất kết nối / ngăn ngừng dùng.
        jdbc.query("select l.id, l.code, d.id, d.last_seen_at from lockers l\n"
                + "left join devices d on d.locker_id = l.id and d.link_state = 'BOUND'\n"
                + "where l.admin_status = 'ACTIVE'\n"
                + "  and (d.id is null or (not d.online and coalesce(d.last_seen_at, 'epoch') < ?))\n",
                new RowCallbackHandler() {
                    @Override
                    public void processRow(ResultSet rs) throws SQLException {
                        String title = "Tủ " + rs.getString(2)
                                + (rs.getString(3) == null ? " chưa gắn thiết bị" : " mất kết nối");
                        UUID lockerId = rs.getObject(1, UUID.class);
                        out.add(new Alert("LOCKER_OFFLINE", Severity.HIGH, title,
                                "Khách không gửi / nhận đồ giặt hộ được", "LOCKER", lockerId,
                                ts(rs.getTimestamp(4))));
                    }
                }, Timestamp.from(now.minus(OFFLINE_GRACE)));

        // Đơn giặt hộ trễ hạn trả hoặc đồ để trong tủ quá thời gian lưu.
        jdbc.query("select j.order_id, o.code, j.stage, j.due_at, j.free_storage_until from laundry_jobs j\n"
                + "join orders o on o.id = j.order_id\n"
                + "where (j.stage in ('RECEIVED', 'QUOTED', 'PROCESSING') and j.due_at < ?)\n"
                + "   or (j.stage = 'READY' and j.free_storage_until < ?)\n", new RowCallbackHandler() {
            @Override
            public void processRow(ResultSet rs) throws SQLException {
                boolean ready = "READY".equals(rs.getString(3));
                String kind = ready ? "LAUNDRY_UNCLAIMED" : "LAUNDRY_OVERDUE";
                Severity severity = ready ? Severity.INFO : Severity.MEDIUM;
                String title = "Đơn giặt hộ " + rs.getString(2) + (ready ? " chưa được nhận" : " trễ hạn trả");
                String detail = ready ? "Đồ để trong tủ quá thời gian lưu miễn phí" : "Quá hạn hẹn trả đồ";
                UUID orderId = rs.getObject(1, UUID.class);
                out.add(new Alert(kind, severity, title, detail, "ORDER", orderId,
                        ts(rs.getTimestamp(ready ? 5 : 4))));
            }
        }, Timestamp.from(now), Timestamp.from(now));

        final Map<Severity, Integer> rank = Map.of(Severity.HIGH, 0, Severity.MEDIUM, 1, Severity.INFO, 2);
        // Sắp theo mức độ, rồi theo thời điểm (không có thời điểm thì xếp cuối).
        Collections.sort(out, new Comparator<Alert>() {
            @Override
            public int compare(Alert first, Alert second) {
                Integer firstRank = rank.get(first.getSeverity());
                Integer secondRank = rank.get(second.getSeverity());
                int byRank = firstRank.compareTo(secondRank);
                if (byRank != 0) {
                    return byRank;
                }
                Instant firstAt = first.getAt() == null ? Instant.MAX : first.getAt();
                Instant secondAt = second.getAt() == null ? Instant.MAX : second.getAt();
                return firstAt.compareTo(secondAt);
            }
        });
        return out;
    }

    private static Instant ts(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private static String truncate(String s) {
        return s == null || s.length() <= 160 ? s : s.substring(0, 157) + "...";
    }
}
