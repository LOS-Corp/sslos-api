package com.laundry.order;

import com.laundry.machine.MachineReservation;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** UAT G29: khách đến sớm mà máy còn bận, chọn máy chạy lâu hơn thì khách đặt sau trên máy đó vẫn giữ đúng giờ. */
class EarlyAlternativeFlowTest extends OrderFlowTestBase {

    @Autowired
    CheckInService checkIn;

    private List<String> offered(Order o) {
        orders.flush();
        legs.flush();
        CheckInService.Result r = checkIn.staffActivate(o.getId(), "Kiểm thử G29");
        assertThat(r.getOutcome()).isEqualTo(CheckInService.Outcome.MACHINE_BUSY);
        List<String> codes = new ArrayList<>();
        for (CheckInService.Alternative a : r.getAlternatives()) {
            if (a.getCode().startsWith("G1")) codes.add(a.getCode());
        }
        return codes;
    }

    private static OrderLeg legOf(MachineReservation r) {
        OrderLeg l = new OrderLeg();
        l.setReservationId(r.getId());
        return l;
    }

    @Test
    void aSlowerMachineIsOfferedOnlyWhenItsWholeCycleFitsBeforeTheNextCustomer() {
        w2.setCycleMinutes(60);
        machines.saveAndFlush(w2);
        support.reserve(w1.getId(), in(-30), in(10));
        Order o = order(Order.Service.WASH, in(20));
        o.setStatus(Order.Status.CONFIRMED);
        o.setCheckedInAt(null);
        // Máy 30 phút giữ tới phút 73 = 20 + 3 + 30 + 15 + 5; máy 60 phút cần tới phút 103.
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 10, 73);
        MachineReservation next = support.reserve(w2.getId(), in(80), in(150));
        assertThat(offered(o)).isEmpty();
        assertThatThrownBy(() -> checkIn.switchMachine(null, o.getId(), w2.getId()))
                .isInstanceOf(com.laundry.common.error.BusinessException.class);

        support.release(legOf(next));
        support.reserve(w2.getId(), in(105), in(150));
        assertThat(offered(o)).containsExactly("G1W2");
        assertThat(checkIn.switchMachine(null, o.getId(), w2.getId()).getOutcome())
                .isEqualTo(CheckInService.Outcome.ACTIVATED);
        assertThat(l.getMachineId()).isEqualTo(w2.getId());
        assertThat(l.getCycleMinutes()).isEqualTo(60);
        assertThat(support.reservation(l).getEndsAt()).isBeforeOrEqualTo(in(105));
    }
}
