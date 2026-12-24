package com.laundry.order;

import com.laundry.security.Actor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Lịch sử vòng đời đơn (order_events, chỉ thêm). */
@Component
@RequiredArgsConstructor
public class OrderEventLog {

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final com.laundry.realtime.RealtimePublisher realtime;

    public void record(UUID orderId, String type, Order.Status from, Order.Status to, Map<String, ?> data) {
        String actorType = "SYSTEM";
        String actorId = null;
        Actor actor = Actor.current();
        if (actor instanceof Actor.User) {
            Actor.User u = (Actor.User) actor;
            actorType = "USER";
            actorId = u.getId().toString();
        } else if (actor instanceof Actor.Kiosk) {
            Actor.Kiosk k = (Actor.Kiosk) actor;
            actorType = "KIOSK";
            actorId = k.getId().toString();
        }
        String sql = "insert into order_events (order_id, event_type, from_status, to_status, data, actor_type, actor_id)\n"
                + "values (?, ?, ?, ?, cast(? as jsonb), ?, ?)\n";
        String fromName = from == null ? null : from.name();
        String toName = to == null ? null : to.name();
        String json = data == null ? null : mapper.writeValueAsString(data);
        jdbc.update(sql, orderId, type, fromName, toName, json, actorType, actorId);
        realtime.orderChanged(orderId, type);
    }

    /** Khách đã check-out máy của lượt {@code legNo} ở kiosk (xác nhận lấy hết đồ, lồng sạch), không phải bấm trên điện thoại. */
    public boolean checkedOutAtKiosk(UUID orderId, int legNo) {
        return Boolean.TRUE.equals(jdbc.queryForObject("select exists (select 1 from order_events where order_id = ?"
                + " and event_type = 'UNLOADED_BY_CUSTOMER' and actor_type = 'KIOSK' and data->>'legNo' = ? and data->>'via' is null)",
                Boolean.class, orderId, String.valueOf(legNo)));
    }

    public boolean has(UUID orderId, String type) {
        return Boolean.TRUE.equals(jdbc.queryForObject("select exists (select 1 from order_events where order_id = ? and event_type = ?)",
                Boolean.class, orderId, type));
    }

    /** Lần chạy hiện tại của lượt kết thúc vì nhân viên dừng máy, chưa chạy hết chu trình (HT1-14). */
    public boolean stoppedByStaff(OrderLeg leg) {
        if (leg.getInterruptionReason() == null || leg.getStartedAt() == null) return false;
        return Boolean.TRUE.equals(jdbc.queryForObject("select exists (select 1 from order_events where order_id = ?"
                        + " and event_type = 'LEG_STOPPED_BY_STAFF' and data->>'legNo' = ? and created_at >= ?)", Boolean.class,
                leg.getOrderId(), String.valueOf(leg.getLegNo()), java.sql.Timestamp.from(leg.getStartedAt())));
    }

    /** Lúc khách của đơn báo lồng máy này trống trước khi trả tiền ({@link DrumCheckService#rememberSeenEmpty}); null = không có. */
    public java.time.Instant seenEmptyAt(UUID orderId, UUID machineId) {
        String at = jdbc.queryForObject("select max(data->>'seenAt') from order_events where order_id = ? and event_type = ?"
                + " and data->>'machineId' = ?", String.class, orderId, DrumCheckService.SEEN_EMPTY, machineId.toString());
        return at == null ? null : java.time.Instant.parse(at);
    }

    public void device(UUID orderId, String type, String deviceId, Map<String, ?> data) {
        String sql = "insert into order_events (order_id, event_type, data, actor_type, actor_id)\n"
                + "values (?, ?, cast(? as jsonb), 'DEVICE', ?)\n";
        String json = data == null ? null : mapper.writeValueAsString(data);
        jdbc.update(sql, orderId, type, json, deviceId);
        realtime.orderChanged(orderId, type);
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class EventView {
        private final String type;
        private final String fromStatus;
        private final String toStatus;
        private final String data;
        private final String actorType;
        private final java.time.Instant at;
        /** Chỉ màn nhân viên / chủ: tên người làm và vai trò (CUSTOMER hoặc STAFF = nhân viên, chủ, admin). UAT A7b. */
        private final String actorName;
        private final String actorRole;

        public EventView(String type, String fromStatus, String toStatus, String data, String actorType, java.time.Instant at) {
            this(type, fromStatus, toStatus, data, actorType, at, null, null);
        }

        public EventView(String type, String fromStatus, String toStatus, String data, String actorType, java.time.Instant at,
                         String actorName, String actorRole) {
            this.actorName = actorName;
            this.actorRole = actorRole;
            this.type = type;
            this.fromStatus = fromStatus;
            this.toStatus = toStatus;
            this.data = data;
            this.actorType = actorType;
            this.at = at;
        }
    }

    /** Sự kiện kỹ thuật của tủ, máy chỉ cho cửa hàng, không hiện trong diễn biến của khách. */
    private static final Set<String> STAFF_ONLY = Set.of("LOCKER_AUTH_DEVICE_MISMATCH", "LOCKER_DOOR_LEFT_OPEN",
            "MACHINE_RUNNING_INTO_NEXT_BOOKING", "LAUNDRY_STAND_IN", DrumCheckService.SEEN_EMPTY);

    /** Diễn biến cho khách: không lộ tên nhân viên, không có sự kiện kỹ thuật {@link #STAFF_ONLY}. */
    public List<EventView> history(UUID orderId) {
        return history(orderId, false);
    }

    /**
     * {@code withActors}: kèm tên và vai trò người làm (actor_id đã lưu sẵn) cho màn nhân viên / chủ. UAT A7b: diễn biến chỉ
     * ghi "Người dùng", không biết ai tiếp nhận, cân, báo giá.
     */
    public List<EventView> history(UUID orderId, boolean withActors) {
        String sql = "select e.event_type, e.from_status, e.to_status, e.data::text, e.actor_type, e.created_at,\n"
                + "       u.full_name,\n"
                + "       case when u.id is null then null\n"
                + "            when exists (select 1 from user_roles r where r.user_id = u.id and r.role <> 'CUSTOMER') then 'STAFF'\n"
                + "            else 'CUSTOMER' end\n"
                + "from order_events e\n"
                + "left join users u on e.actor_type = 'USER' and u.id::text = e.actor_id\n"
                + "where e.order_id = ? order by e.id\n";
        RowMapper<EventView> eventMapper = new RowMapper<EventView>() {
            @Override
            public EventView mapRow(ResultSet rs, int rowNum) throws SQLException {
                String eventType = rs.getString(1);
                String fromStatus = rs.getString(2);
                String toStatus = rs.getString(3);
                String data = rs.getString(4);
                String actorType = rs.getString(5);
                java.time.Instant at = rs.getTimestamp(6).toInstant();
                return new EventView(eventType, fromStatus, toStatus, data, actorType, at, rs.getString(7), rs.getString(8));
            }
        };
        List<EventView> all = jdbc.query(sql, eventMapper, orderId);
        if (withActors) return all;
        List<EventView> visible = new ArrayList<>();
        // Khách không thấy tên và vai trò người làm.
        java.util.Set<EventView> refused = refusedStaffOpens(all);
        for (EventView e : all) {
            if (!STAFF_ONLY.contains(e.getType()) && !staffOpenFailed(e) && !refused.contains(e)) visible.add(new EventView(e.getType(), e.getFromStatus(), e.getToStatus(),
                    e.getData(), e.getActorType(), e.getAt()));
        }
        return visible;
    }

    /**
     * Lần nhân viên mở ngăn mà tủ báo không mở được: dòng "nhân viên mở ngăn" ghi lúc gửi lệnh nên không đúng với khách (L4-08). Tủ
     * trả lời ngay, nên lần hỏng là của lệnh mở gần nhất cùng mục đích.
     */
    private java.util.Set<EventView> refusedStaffOpens(List<EventView> all) {
        java.util.Set<EventView> refused = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (int i = 0; i < all.size(); i++) {
            String purpose = "LOCKER_OPEN_FAILED".equals(all.get(i).getType()) ? purposeOf(all.get(i)) : "";
            if (!purpose.startsWith("STAFF_")) continue;
            for (int k = i - 1; k >= 0; k--) {
                EventView opened = all.get(k);
                if (!"LOCKER_OPENED".equals(opened.getType()) || refused.contains(opened) || !purpose.equals(purposeOf(opened))) continue;
                refused.add(opened);
                break;
            }
        }
        return refused;
    }

    private String purposeOf(EventView e) {
        return e.getData() == null ? "" : mapper.readTree(e.getData()).path("purpose").asString("");
    }

    /** Ngăn tủ không mở được khi nhân viên đang cất / lấy đồ: việc của cửa hàng, khách không cần thấy (L3-04). */
    private boolean staffOpenFailed(EventView e) {
        if (!"LOCKER_OPEN_FAILED".equals(e.getType())) return false;
        if ("STAFF".equals(e.getActorRole())) return true;
        return purposeOf(e).startsWith("STAFF_");
    }
}
