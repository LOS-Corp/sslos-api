package com.laundry.audit;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** UAT B4: nhật ký thao tác tra tên cho sự cố, mã khuyến mãi, yêu cầu, đồ bỏ quên, bo thiết bị, ngày nghỉ thay vì hiện UUID. */
class AuditNamesTest {

    @Test
    void namesTheEntityTypesTheAuditLogWrites() {
        assertThat(AuditNames.ENTITY_SQL).containsKeys("incident", "promotion", "issue_report", "found_item", "device", "store_closure");
        assertThat(AuditNames.ENTITY_SQL.get("issue_report")).contains("upper(left(id::text, 6))");
    }

    @Test
    void looksUpDevicesByTheirTextIdAndOthersByUuid() {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        UUID incident = UUID.randomUUID();
        when(jdbc.queryForList(eq(AuditNames.ENTITY_SQL.get("device")), any(MapSqlParameterSource.class)))
                .thenAnswer(call -> {
                    MapSqlParameterSource p = call.getArgument(1);
                    assertThat(List.copyOf((Set<?>) p.getValue("ids"))).isEqualTo(List.of("ESP-06B8D89698F7"));
                    return List.of(Map.of("id", "ESP-06B8D89698F7", "label", "Bo ESP-06B8D89698F7 · máy W-001"));
                });
        when(jdbc.queryForList(eq(AuditNames.ENTITY_SQL.get("incident")), any(MapSqlParameterSource.class)))
                .thenReturn(List.of(Map.of("id", incident.toString(), "label", "INC-00002")));
        AuditLog device = log("device", "ESP-06B8D89698F7");
        AuditLog inc = log("incident", incident.toString());

        AuditNames.Names names = new AuditNames(jdbc).of(List.of(device, inc));

        assertThat(names.entity(device)).isEqualTo("Bo ESP-06B8D89698F7 · máy W-001");
        assertThat(names.entity(inc)).isEqualTo("INC-00002");
    }

    private static AuditLog log(String type, String id) {
        AuditLog l = new AuditLog();
        l.setEntityType(type);
        l.setEntityId(id);
        l.setActorType("SYSTEM");
        l.setAction("TEST");
        l.setOccurredAt(Instant.now());
        return l;
    }
}
