package com.laundry.audit;

import com.fasterxml.jackson.annotation.JsonCreator;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Tên dễ đọc cho một trang nhật ký: tên người làm (tài khoản, kiosk) và tên đối tượng (mã máy, tên profile, mã đơn…).
 * Mỗi loại tra một câu cho cả trang. Bản ghi đã xóa (máy, profile…) thì không có tên, giao diện hiện mã.
 */
@Component
@RequiredArgsConstructor
class AuditNames {

    private final NamedParameterJdbcTemplate jdbc;

    /**
     * entity_type → câu tra tên theo danh sách id (:ids, uuid). UAT B4: thêm sự cố, mã khuyến mãi, yêu cầu của khách
     * (mã 6 ký tự như IssueControllers.reference), đồ bỏ quên, bo thiết bị và ngày nghỉ để nhật ký không hiện UUID.
     */
    static final Map<String, String> ENTITY_SQL = Map.ofEntries(
            Map.entry("machine", "select id::text as id, code as label from machines where id in (:ids)"),
            Map.entry("price_profile", "select id::text as id, name as label from price_profiles where id in (:ids)"),
            Map.entry("locker", "select id::text as id, coalesce(name, code) as label from lockers where id in (:ids)"),
            Map.entry("kiosk", "select id::text as id, coalesce(name, code) as label from kiosks where id in (:ids)"),
            Map.entry("user", "select id::text as id, full_name as label from users where id in (:ids)"),
            Map.entry("order", "select id::text as id, code as label from orders where id in (:ids)"),
            Map.entry("payment", "select p.id::text as id, 'Đơn ' || o.code as label from payment_intents p join orders o on o.id = p.order_id where p.id in (:ids)"),
            Map.entry("payment_receipt", "select id::text as id, 'Biên nhận ' || receipt_no as label from payments where id in (:ids)"),
            Map.entry("machine_brand", "select id::text as id, name as label from machine_brands where id in (:ids)"),
            Map.entry("machine_model", "select id::text as id, name as label from machine_models where id in (:ids)"),
            Map.entry("incident", "select id::text as id, code as label from incidents where id in (:ids)"),
            Map.entry("promotion", "select id::text as id, 'Mã khuyến mãi ' || code as label from promotions where id in (:ids)"),
            Map.entry("issue_report", "select id::text as id, 'Yêu cầu ' || upper(left(id::text, 6)) as label from issue_reports where id in (:ids)"),
            Map.entry("found_item", "select id::text as id, 'Đồ bỏ quên: ' || left(description, 40) as label from found_items where id in (:ids)"),
            Map.entry("device", "select d.id::text as id, 'Bo ' || d.id || coalesce(' · máy ' || m.code, ' · tủ ' || coalesce(l.name, l.code), '') as label"
                    + " from devices d left join machines m on m.id = d.machine_id left join lockers l on l.id = d.locker_id where d.id in (:ids)"),
            Map.entry("store_closure", "select id::text as id, 'Ngày nghỉ ' || to_char(starts_at at time zone 'Asia/Ho_Chi_Minh', 'DD/MM/YYYY') as label"
                    + " from store_closures where id in (:ids)"));

    /** Loại có id dạng chữ (bo thiết bị: ESP-…), không phải uuid. */
    static final Set<String> TEXT_ID_TYPES = Set.of("device");

    @Getter
    @EqualsAndHashCode
    @ToString
    static final class Names {
        private final Map<UUID, String> users;
        private final Map<String, String> kiosks;
        private final Map<String, Map<String, String>> entities;

        /** Jackson đọc JSON qua constructor này (như record trước đây). */
        @JsonCreator
        Names(Map<UUID, String> users, Map<String, String> kiosks, Map<String, Map<String, String>> entities) {
            this.users = users;
            this.kiosks = kiosks;
            this.entities = entities;
        }

        String actor(AuditLog l) {
            if (l.getActorUserId() != null) return users.get(l.getActorUserId());
            if ("KIOSK".equals(l.getActorType()) && l.getActorRef() != null) return kiosks.get(l.getActorRef());
            return null;
        }

        String entity(AuditLog l) {
            if (l.getEntityType() == null || l.getEntityId() == null) return null;
            return entities.getOrDefault(l.getEntityType(), Map.of()).get(l.getEntityId());
        }
    }

    Names of(Collection<AuditLog> logs) {
        Set<UUID> userIds = new HashSet<>();
        Set<UUID> kioskIds = new HashSet<>();
        Map<String, Set<Object>> byType = new HashMap<>();
        for (AuditLog l : logs) {
            if (l.getActorUserId() != null) userIds.add(l.getActorUserId());
            if ("KIOSK".equals(l.getActorType())) {
                UUID kioskId = uuid(l.getActorRef());
                if (kioskId != null) {
                    kioskIds.add(kioskId);
                }
            }
            if (l.getEntityType() != null && ENTITY_SQL.containsKey(l.getEntityType())) {
                Object entityId = TEXT_ID_TYPES.contains(l.getEntityType()) ? l.getEntityId() : uuid(l.getEntityId());
                if (entityId != null) {
                    Set<Object> ids = byType.get(l.getEntityType());
                    if (ids == null) {
                        ids = new HashSet<>();
                        byType.put(l.getEntityType(), ids);
                    }
                    ids.add(entityId);
                }
            }
        }
        Map<UUID, String> users = new HashMap<>();
        Map<String, String> userNames = lookup(ENTITY_SQL.get("user"), userIds);
        for (Map.Entry<String, String> e : userNames.entrySet()) {
            users.put(UUID.fromString(e.getKey()), e.getValue());
        }
        Map<String, Map<String, String>> entities = new HashMap<>();
        for (Map.Entry<String, Set<Object>> e : byType.entrySet()) {
            String type = e.getKey();
            entities.put(type, lookup(ENTITY_SQL.get(type), e.getValue()));
        }
        return new Names(users, lookup(ENTITY_SQL.get("kiosk"), kioskIds), entities);
    }

    private Map<String, String> lookup(String sql, Set<?> ids) {
        Map<String, String> out = new HashMap<>();
        if (ids.isEmpty()) return out;
        List<Map<String, Object>> rows = jdbc.queryForList(sql, new MapSqlParameterSource("ids", ids));
        for (Map<String, Object> r : rows) {
            Object label = r.get("label");
            if (label != null) out.put((String) r.get("id"), label.toString());
        }
        return out;
    }

    /** UUID từ chuỗi; null nếu chuỗi trống hoặc không phải UUID. */
    private static UUID uuid(String value) {
        if (value == null) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
