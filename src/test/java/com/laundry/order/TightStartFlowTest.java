package com.laundry.order;

import com.laundry.common.error.BusinessException;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineReservation;
import com.laundry.store.StoreDtos;
import com.laundry.store.StoreService;
import com.laundry.store.StoreSettings;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;

/**
 * Đặt máy theo giờ trống thật: giờ bắt đầu là phút bất kỳ kể cả ngay bây giờ, lượt sau bắt đầu đúng phút lượt trước hết giờ
 * tối đa, không còn check-in sớm. Lượt giữ 19 phút = check-in 10 + bấm chạy 3 + chu trình 1 + lấy đồ 2 + dọn máy 3.
 */
class TightStartFlowTest extends OrderFlowTestBase {

    @MockitoSpyBean
    StoreService store;
    @Autowired
    CheckInService checkIn;
    @Autowired
    AvailabilityService availability;

    /** Phút 00 của một giờ sau đây 2 - 3 tiếng, thay cho 12:00 trong ví dụ của cửa hàng. */
    final Instant noon = Instant.now().truncatedTo(ChronoUnit.HOURS).plus(Duration.ofHours(3));

    @BeforeEach
    void storeOpenAllDayWithTheExampleTimes() {
        doNothing().when(store).requireReady();
        doReturn(new StoreDtos.Readiness(true, List.of())).when(store).readiness();
        jdbc.update("delete from store_hours");
        for (int d = 1; d <= 7; d++) {
            jdbc.update("insert into store_hours (kind, day_of_week, opens_at, closes_at) values ('OPEN', ?, '00:00', '23:59')", d);
        }
        StoreSettings s = store.settings();
        s.setWashEnabled(true);
        s.setDryEnabled(true);
        s.setWashDryEnabled(true);
        s.setAdvanceQuotaPercent(100);
        s.setMaxAdvanceBookingHours(48);
        s.setGraceMinutes(10);
        s.setStartWindowMinutes(3);
        s.setUnloadMinutes(2);
        s.setCleanupMinutes(3);
        s.setTransferMinutes(2);
        for (Machine m : List.of(w1, w2, d1)) {
            m.setCycleMinutes(1);
            machines.saveAndFlush(m);
        }
    }

    /** Mỗi lượt một khách: một khách chỉ giữ được một đơn chờ thanh toán ({@link HoldLimits}). */
    private Order wash(Instant start) {
        return booking.createAdvance(anotherCustomer(), Order.Service.WASH, start, w1.getId(), null);
    }

    private MachineReservation held(Order o, int legNo) {
        return support.reservation(support.legs(o.getId()).get(legNo - 1));
    }

    private static Instant plus(Instant t, int minutes) {
        return t.plus(Duration.ofMinutes(minutes));
    }

    @Test
    void theNextBookingStartsInTheVeryMinuteTheLongestTurnEnds() {
        Order first = wash(noon);
        assertThat(held(first, 1).getEndsAt()).isEqualTo(plus(noon, 19));
        assertThat(first.getCheckinDeadlineAt()).isEqualTo(plus(noon, 10));

        assertThatThrownBy(() -> wash(plus(noon, 18))).isInstanceOf(BusinessException.class)
                .hasMessageContaining("Máy đã có lượt");
        Order second = wash(plus(noon, 19));
        assertThat(second.getScheduledStartAt()).isEqualTo(plus(noon, 19));
        assertThat(held(second, 1).getStartsAt()).isEqualTo(plus(noon, 19));
    }

    @Test
    void aGapOfElevenMinutesTakesNoTurn() {
        wash(noon);
        wash(plus(noon, 30));
        for (int minute = 1; minute < 49; minute++) {
            Instant t = plus(noon, minute);
            assertThatThrownBy(() -> wash(t)).as("phút " + minute).isInstanceOf(BusinessException.class);
        }
        assertThat(wash(plus(noon, 49)).getStatus()).isEqualTo(Order.Status.HOLD);
    }

    @Test
    void checkInOpensAtTheStartAndNotBefore() {
        Order later = wash(noon);
        assertThat(later.getCheckinOpensAt()).isEqualTo(noon);
        later.setStatus(Order.Status.CONFIRMED);
        assertThat(checkIn.staffActivate(later.getId(), "Thử đến sớm").getOutcome()).isEqualTo(CheckInService.Outcome.TOO_EARLY);
    }

    /** "Đặt ngay": không gửi giờ, máy chủ lấy phút hiện tại; trả xong là check-in được liền. */
    @Test
    void bookingNowStartsThisMinuteAndChecksInAtOnce() {
        Instant before = Instant.now().truncatedTo(ChronoUnit.MINUTES);
        Order o = booking.createAdvance(customer, Order.Service.WASH, null, w1.getId(), null);
        assertThat(o.getScheduledStartAt()).isBetween(before, plus(before, 1));
        assertThat(o.getCheckinDeadlineAt()).isEqualTo(plus(o.getScheduledStartAt(), 10));
        assertThat(held(o, 1).getEndsAt()).isEqualTo(plus(o.getScheduledStartAt(), 19));

        o.setStatus(Order.Status.CONFIRMED);
        o.setPaidAmount(o.getTotalAmount());
        assertThat(checkIn.staffActivate(o.getId(), "Đặt ngay").getOutcome()).isEqualTo(CheckInService.Outcome.ACTIVATED);
    }

    /** Lượt trước hết giờ giữa phút này: "đặt ngay" lấy phút kế tiếp, không báo trùng. */
    @Test
    void bookingNowSkipsToTheNextMinuteWhenTheLastTurnEndsMidMinute() {
        Instant minute = Instant.now().truncatedTo(ChronoUnit.MINUTES);
        support.reserve(w1.getId(), minute.minusSeconds(600), minute.plusMillis(1));
        Order o = booking.createAdvance(customer, Order.Service.WASH, null, w1.getId(), null);
        assertThat(o.getScheduledStartAt()).isBetween(plus(minute, 1), plus(minute, 2));
    }

    /** Giặt + sấy: máy sấy được giữ từ lúc giặt xong muộn nhất; cả hai máy nhận lượt kế tiếp sát nhau. */
    @Test
    void washAndDryTurnsFollowEachOtherWithoutAGap() {
        Order first = booking.createAdvance(customer, Order.Service.WASH_DRY, noon, w1.getId(), d1.getId());
        assertThat(held(first, 1).getEndsAt()).isEqualTo(plus(noon, 19));
        assertThat(held(first, 2).getStartsAt()).isEqualTo(plus(noon, 14));
        assertThat(held(first, 2).getEndsAt()).isEqualTo(plus(noon, 22));

        Order second = booking.createAdvance(anotherCustomer(), Order.Service.WASH_DRY, plus(noon, 19), w1.getId(), d1.getId());
        assertThat(held(second, 2).getStartsAt()).isEqualTo(plus(noon, 33));
    }

    /** Khách xong sớm, bấm "Đã lấy hết đồ": máy đặt ngay được; đơn đã đặt sau đó giữ nguyên giờ. */
    @Test
    void finishingEarlyFreesTheMachineNowAndLeavesOtherBookingsAlone() {
        Order running = order(Order.Service.WASH, in(10));
        OrderLeg leg = leg(running, 1, w1, OrderLeg.Status.RUNNING, -5, 25);
        leg.setStartedAt(in(-2));
        Order next = wash(noon);
        LocalDate today = LocalDate.now(store.settings().zone());
        assertThat(availability.machineDay(w1.getId(), today).getNow()).isNull();

        runs.finish(leg);
        runs.unloadedByCustomer(running.getId());

        assertThat(availability.machineDay(w1.getId(), today).getNow()).isNotNull();
        assertThat(next.getScheduledStartAt()).isEqualTo(noon);
        assertThat(held(next, 1).getStartsAt()).isEqualTo(noon);
    }

    /** Đơn đặt trước bản này vẫn đọc được: ảnh chụp tham số cũ còn số phút check-in sớm. */
    @Test
    void policyOfOlderOrdersStillReads() {
        Order o = wash(noon);
        o.setPolicySnapshot(o.getPolicySnapshot().replaceFirst("\\{", "{\"earlyCheckinMinutes\":15,"));
        assertThat(support.policy(o).getGraceMinutes()).isEqualTo(10);
    }

    @Test
    void reschedulingOpensCheckInAtTheNewStart() {
        Order o = wash(noon);
        o.setStatus(Order.Status.CONFIRMED);
        booking.reschedule(o.getCustomerId(), o.getId(), plus(noon, 7), null, null);
        assertThat(o.getScheduledStartAt()).isEqualTo(plus(noon, 7));
        assertThat(o.getCheckinOpensAt()).isEqualTo(plus(noon, 7));
    }
}
