package com.laundry.order;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.laundry.machine.MachineDtos;
import com.laundry.machine.MachineService;
import com.laundry.machine.MachineStatusResolver;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** HT3-16: thẻ máy "Chờ khởi động" của nhân viên có mã đơn và hạn bấm START; danh sách cho khách thì không. */
class MachineStartFlowTest extends OrderFlowTestBase {

    @Autowired
    MachineService machineService;

    private static MachineDtos.MachineView of(List<MachineDtos.MachineView> all, UUID id) {
        return all.stream().filter(v -> v.getId().equals(id)).findFirst().orElseThrow();
    }

    @Test
    void staffSeeWhoseStartTheMachineWaitsFor() {
        Order o = order(Order.Service.WASH, in(-1));
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.ACTIVATED, -1, 40);
        Instant by = in(9);
        l.setActivationExpiresAt(by);
        legs.flush();
        jdbc.update("insert into devices (id, device_type, public_key, key_fingerprint, link_state, machine_id, online)"
                + " values (?, 'WASHER', 'test-key', ?, 'BOUND', ?, true)", "ESP-AAAAAAAAAA02", "A1B2-C3D4", w1.getId());
        MachineDtos.MachineView staff = of(machineService.list(false), w1.getId());
        assertThat(staff.getDisplayStatus()).isEqualTo(MachineStatusResolver.DisplayStatus.AWAITING_START);
        assertThat(staff.getStartOrderCode()).isEqualTo(o.getCode());
        assertThat(staff.getStartBy()).isEqualTo(by);
        assertThat(of(machineService.list(false), d1.getId()).getStartOrderCode()).isNull();

        MachineDtos.MachineView shown = of(machineService.listPublic(), w1.getId());
        assertThat(shown.getStartOrderCode()).isNull();
        assertThat(shown.getStartBy()).isNull();
    }
}
