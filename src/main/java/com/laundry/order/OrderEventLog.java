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
import java.util.List;
import java.util.Map;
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

        public EventView(String type, String fromStatus, String toStatus, String data, String actorType, java.time.Instant at) {
            this.type = type;
            this.fromStatus = fromStatus;
            this.toStatus = toStatus;
            this.data = data;
            this.actorType = actorType;
            this.at = at;
        }
    }

    public List<EventView> history(UUID orderId) {
        String sql = "select event_type, from_status, to_status, data::text, actor_type, created_at\n"
                + "from order_events where order_id = ? order by id\n";
        RowMapper<EventView> eventMapper = new RowMapper<EventView>() {
            @Override
            public EventView mapRow(ResultSet rs, int rowNum) throws SQLException {
                String eventType = rs.getString(1);
                String fromStatus = rs.getString(2);
                String toStatus = rs.getString(3);
                String data = rs.getString(4);
                String actorType = rs.getString(5);
                java.time.Instant at = rs.getTimestamp(6).toInstant();
                return new EventView(eventType, fromStatus, toStatus, data, actorType, at);
            }
        };
        return jdbc.query(sql, eventMapper, orderId);
    }
}
