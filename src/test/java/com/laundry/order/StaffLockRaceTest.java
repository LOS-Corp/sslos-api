package com.laundry.order;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceEvents;
import com.laundry.machine.Machine;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import tools.jackson.databind.json.JsonMapper;

import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Một giao dịch khác ghi xong đúng lúc câu khóa đang chờ: đọc thường rồi mới khóa thì Hibernate thấy lệch version và báo xung đột,
 * khóa thẳng thì đọc được bản mới (F10, cùng loại với UAT KIO-18).
 */
class StaffLockRaceTest extends OrderFlowTestBase {

    @Autowired
    StaffOrderService staff;
    @Autowired
    ApplicationEventPublisher events;
    @Autowired
    EntityManager em;

    /** Chạy {@code work}; ngay trước câu khóa đầu tiên trên {@code table} thì {@code other} ghi xuống DB như một giao dịch khác. */
    private void race(String table, Runnable other, Runnable work) {
        em.flush();
        em.clear();
        Pattern locking = Pattern.compile("from\\s+" + table + "\\s.*for (no key )?update", Pattern.DOTALL);
        boolean[] hit = {false};
        AppenderBase<ILoggingEvent> hook = new AppenderBase<>() {
            @Override
            protected void append(ILoggingEvent e) {
                if (hit[0] || !locking.matcher(e.getFormattedMessage()).find()) return;
                hit[0] = true;
                other.run();
            }
        };
        Logger sql = (Logger) LoggerFactory.getLogger("org.hibernate.SQL");
        Level before = sql.getLevel();
        hook.start();
        sql.setLevel(Level.DEBUG);
        sql.addAppender(hook);
        try {
            work.run();
            em.flush();
        } finally {
            sql.detachAppender(hook);
            sql.setLevel(before);
        }
        assertThat(hit[0]).as("có câu khóa trên " + table).isTrue();
        em.clear();
    }

    /** Bo ghi giờ xong của lượt. */
    private Runnable telemetry(UUID legId) {
        return () -> assertThat(jdbc.update("update order_legs set expected_end_at = now() + interval '7 minutes', version = version + 1"
                + " where id = ?", legId)).isEqualTo(1);
    }

    private OrderLeg started(Order o, OrderLeg.Status status) {
        OrderLeg l = leg(o, 1, w1, status, -20, 40);
        l.setStartedAt(in(-20));
        l.setExpectedEndAt(in(10));
        return legs.saveAndFlush(l);
    }

    private OrderLeg reload(OrderLeg l) {
        return legs.findById(l.getId()).orElseThrow();
    }

    @Test
    void staffStopsAMachineWhileItsBoardReportsTheEndTime() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = started(o, OrderLeg.Status.RUNNING);
        race("order_legs", telemetry(l.getId()), () -> staff.stop(o.getId(), 1, true, "Máy kêu lạ"));
        assertThat(reload(l).getStatus()).isEqualTo(OrderLeg.Status.INTERRUPTED);
    }

    @Test
    void staffRerunsALegWhileItChanges() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = started(o, OrderLeg.Status.INTERRUPTED);
        race("order_legs", telemetry(l.getId()), () -> {
            try {
                staff.rerun(o.getId(), 1, w2.getId(), false, "Chạy lại máy khác");
            } catch (BusinessException e) {
                // Bo giả lập không nhận lệnh mở máy: đã qua bước khóa lượt.
                assertThat(e.code()).isEqualTo(ErrorCode.DEVICE_NOT_CONNECTED);
            }
        });
        assertThat(reload(l).getMachineId()).isEqualTo(w2.getId());
    }

    @Test
    void staffCancelsALegWhileItChanges() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = started(o, OrderLeg.Status.INTERRUPTED);
        race("order_legs", telemetry(l.getId()), () -> staff.cancelLeg(o.getId(), 1, "Khách không giặt nữa"));
        assertThat(reload(l).getStatus()).isEqualTo(OrderLeg.Status.CANCELLED);
    }

    @Test
    void staffSwitchesTheMachineOfALegWhileItChanges() {
        Order o = order(Order.Service.WASH, in(40));
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 30, 93);
        race("order_legs", telemetry(l.getId()), () -> staff.switchMachine(o.getId(), 1, w2.getId(), "Máy kêu lạ"));
        assertThat(reload(l).getMachineId()).isEqualTo(w2.getId());
    }

    /** Bo báo lỗi của lượt đã gián đoạn đúng lúc nhân viên đưa máy vào hoạt động lại: tin không bị bỏ, máy về Lỗi. */
    @Test
    void aBoardFaultIsKeptWhenStaffPutTheMachineBackAtThatMoment() {
        Order o = order(Order.Service.WASH, in(-40));
        OrderLeg l = started(o, OrderLeg.Status.INTERRUPTED);
        w1.setAdminStatus(Machine.AdminStatus.ERROR);
        w1.setStatusReason("Máy tự báo lỗi");
        w1.setStatusChangedAt(now);
        machines.saveAndFlush(w1);
        race("machines", () -> assertThat(jdbc.update("update machines set admin_status = 'ACTIVE', version = version + 1 where id = ?",
                w1.getId())).isEqualTo(1), () -> events.publishEvent(new DeviceEvents.Snapshot("ESP-TEST", w1.getId(), null, "status",
                JsonMapper.builder().build().readTree("{\"status\":\"ERROR\",\"phase\":\"ERROR\",\"running\":false,\"error\":\"DOOR_OPEN\","
                        + "\"runId\":\"" + l.getId() + "\"}"))));
        assertThat(machines.findById(w1.getId()).orElseThrow().getAdminStatus()).isEqualTo(Machine.AdminStatus.ERROR);
    }
}
