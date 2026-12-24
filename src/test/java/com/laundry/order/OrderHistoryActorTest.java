package com.laundry.order;

import com.laundry.realtime.RealtimePublisher;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** UAT A7b: diễn biến cho nhân viên kèm tên người làm; diễn biến cho khách không lộ tên nhân viên. */
class OrderHistoryActorTest {
    @SuppressWarnings("unchecked")
    private EventRow read(boolean withActors) throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        OrderEventLog log = new OrderEventLog(jdbc, mock(ObjectMapper.class), mock(RealtimePublisher.class));
        log.history(UUID.randomUUID(), withActors);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<RowMapper<OrderEventLog.EventView>> mapper = ArgumentCaptor.forClass(RowMapper.class);
        verify(jdbc).query(sql.capture(), mapper.capture(), any(Object[].class));
        ResultSet rs = mock(ResultSet.class);
        when(rs.getString(1)).thenReturn("QUOTED");
        when(rs.getString(5)).thenReturn("USER");
        when(rs.getTimestamp(6)).thenReturn(Timestamp.from(Instant.parse("2026-12-10T18:15:00Z")));
        when(rs.getString(7)).thenReturn("Nam");
        when(rs.getString(8)).thenReturn("STAFF");
        return new EventRow(sql.getValue(), mapper.getValue().mapRow(rs, 0));
    }

    record EventRow(String sql, OrderEventLog.EventView view) { }

    @Test
    void staffHistoryNamesTheActor() throws Exception {
        EventRow row = read(true);
        assertThat(row.sql()).contains("left join users u on e.actor_type = 'USER' and u.id::text = e.actor_id");
        assertThat(row.view().getActorName()).isEqualTo("Nam");
        assertThat(row.view().getActorRole()).isEqualTo("STAFF");
    }

    /** KT-13, KT-24: sự kiện kỹ thuật của tủ chỉ cửa hàng thấy. */
    @Test
    @SuppressWarnings("unchecked")
    void customerHistoryHidesTechnicalLockerEvents() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        OrderEventLog log = new OrderEventLog(jdbc, mock(ObjectMapper.class), mock(RealtimePublisher.class));
        List<OrderEventLog.EventView> rows = List.of("LOCKER_OPENED", "LOCKER_DOOR_LEFT_OPEN", "LOCKER_AUTH_DEVICE_MISMATCH").stream()
                .map(t -> new OrderEventLog.EventView(t, null, null, null, "DEVICE", Instant.EPOCH)).toList();
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(rows);
        assertThat(log.history(UUID.randomUUID())).extracting(OrderEventLog.EventView::getType).containsExactly("LOCKER_OPENED");
        assertThat(log.history(UUID.randomUUID(), true)).hasSize(3);
    }

    @SuppressWarnings("unchecked")
    private static OrderEventLog logOf(List<OrderEventLog.EventView> rows) {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(rows);
        return new OrderEventLog(jdbc, tools.jackson.databind.json.JsonMapper.builder().build(), mock(RealtimePublisher.class));
    }

    @Test
    void customerHistoryHidesNames() {
        OrderEventLog log = logOf(List.of(new OrderEventLog.EventView("QUOTED", null, null, null, "USER", Instant.EPOCH, "Nam", "STAFF")));
        assertThat(log.history(UUID.randomUUID())).singleElement().satisfies(e -> {
            assertThat(e.getActorName()).isNull();
            assertThat(e.getActorRole()).isNull();
            assertThat(e.getActorType()).isEqualTo("USER");
        });
    }

    /** L3-04: ngăn không mở được khi nhân viên thao tác là việc của cửa hàng; lần khách tự mở hỏng thì khách vẫn thấy. */
    @Test
    void customerHistoryHidesALockerThatFailedForStaff() {
        OrderEventLog log = logOf(List.of(
                failed("{\"purpose\":\"STAFF_FOUND_STORE\",\"reason\":\"JAMMED\"}", "DEVICE", null),
                failed("{\"purpose\":\"STAFF_RETURN\"}", "DEVICE", null),
                failed("{\"problem\":\"Tủ mất kết nối\"}", "USER", "STAFF"),
                failed("{\"purpose\":\"PICKUP\"}", "DEVICE", null),
                failed("{\"problem\":\"Tủ mất kết nối\"}", "KIOSK", null)));
        assertThat(log.history(UUID.randomUUID())).extracting(OrderEventLog.EventView::getData)
                .containsExactly("{\"purpose\":\"PICKUP\"}", "{\"problem\":\"Tủ mất kết nối\"}");
        assertThat(log.history(UUID.randomUUID(), true)).hasSize(5);
    }

    /** L4-08: tủ không mở cho nhân viên thì khách không thấy dòng "nhân viên mở ngăn" của lần đó; lần mở được vẫn thấy. */
    @Test
    void customerHistoryHidesAStaffOpeningTheLockerRefused() {
        OrderEventLog.EventView done = opened("{\"purpose\":\"STAFF_COLLECT\",\"n\":1}");
        OrderEventLog.EventView own = opened("{\"purpose\":\"PICKUP\"}");
        OrderEventLog log = logOf(List.of(done, own, opened("{\"purpose\":\"STAFF_COLLECT\",\"n\":2}"),
                failed("{\"purpose\":\"STAFF_COLLECT\",\"reason\":\"BUSY\"}", "DEVICE", null)));
        assertThat(log.history(UUID.randomUUID())).extracting(OrderEventLog.EventView::getData)
                .containsExactly(done.getData(), own.getData());
        assertThat(log.history(UUID.randomUUID(), true)).hasSize(4);
    }

    private static OrderEventLog.EventView opened(String data) {
        return new OrderEventLog.EventView("LOCKER_OPENED", null, null, data, "USER", Instant.EPOCH, "Nam", "STAFF");
    }

    private static OrderEventLog.EventView failed(String data, String actorType, String role) {
        return new OrderEventLog.EventView("LOCKER_OPEN_FAILED", null, null, data, actorType, Instant.EPOCH, null, role);
    }
}
