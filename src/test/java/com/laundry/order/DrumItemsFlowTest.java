package com.laundry.order;

import com.laundry.common.error.BusinessException;
import com.laundry.machine.Machine;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Khách trước quên check-out: khách sau xem lồng ở kiosk. Trống thì dùng tiếp; còn đồ thì máy khóa chờ nhân viên, khách
 * được đổi máy hoặc giữ đơn.
 */
class DrumItemsFlowTest extends OrderFlowTestBase {

    static final UUID KIOSK = null;

    @Autowired
    CheckInService checkIn;
    @Autowired
    DrumCheckService drums;
    @Autowired
    AvailabilityService availability;
    @Autowired
    OrderJobs.OfflineReassigner job;
    @Autowired
    OrderViews views;
    @Autowired
    tools.jackson.databind.ObjectMapper mapper;

    /** Khách trước ở máy {@code m} hết giờ lấy đồ mà không ai xác nhận lồng trống. */
    private OrderLeg forgotten(Machine m) {
        Order before = order(Order.Service.WASH, in(-40));
        OrderLeg l = leg(before, 1, m, OrderLeg.Status.DONE, -60, -1);
        l.setStartedAt(in(-50));
        l.setFinishedAt(in(-10));
        l.setDoneAt(in(-5));
        l.setDrumCheckDueAt(in(-1));
        before.setStatus(Order.Status.COMPLETED);
        orders.saveAndFlush(before);
        return legs.saveAndFlush(l);
    }

    /** Đơn app đã trả đủ, chưa đến; hạn check-in còn {@code deadline} phút. */
    private Order paid(int deadline) {
        Order o = order(Order.Service.WASH, in(deadline));
        o.setStatus(Order.Status.CONFIRMED);
        o.setCheckedInAt(null);
        o.setCheckinOpensAt(in(-1));
        return orders.saveAndFlush(o);
    }

    private CheckInService.Result scan(Order o) {
        flush();
        String phone = users.findById(customer).get().getPhone();
        return checkIn.scan(KIOSK, null, o.getCode(), phone.substring(phone.length() - 4));
    }

    private CheckInService.Result answer(Order o, boolean empty) {
        flush();
        UUID machineId = null;
        for (OrderLeg l : support.legs(o.getId())) {
            if (machineId == null && l.notStarted()) machineId = l.getMachineId();
        }
        return checkIn.drumChecked(KIOSK, o.getId(), machineId, empty);
    }

    private void flush() {
        orders.flush();
        legs.flush();
        machines.flush();
    }

    private boolean locked(Machine m) {
        return machines.findById(m.getId()).get().drumBlocked();
    }

    private long count(String sql, Object... args) {
        flush();
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private AvailabilityService.Option walkIn(Machine m) {
        flush();
        for (AvailabilityService.Option o : availability.walkIn(
                m.getMachineType() == Machine.Type.WASHER ? Order.Service.WASH : Order.Service.DRY, null)) {
            if (o.getMachineId().equals(m.getId())) return o;
        }
        throw new AssertionError("no option for " + m.getCode());
    }

    private void takeAllOthers(Machine keep, int from, int to) {
        for (Machine m : machines.findByMachineTypeOrderByDisplayOrderAscCodeAsc(keep.getMachineType())) {
            if (!m.getId().equals(keep.getId())) support.reserve(m.getId(), in(from), in(to));
        }
    }

    // ---- Trước khi thanh toán ở kiosk

    @Test
    void theKioskListTellsWhichDrumIsUncheckedAndTheMachineIsStillSold() {
        forgotten(w1);
        assertThat(walkIn(w1).isNeedsDrumCheck()).isTrue();
        assertThat(walkIn(w2).isNeedsDrumCheck()).isFalse();
    }

    @Test
    void aCustomerWhoSeesAnEmptyDrumClearsTheFlagBeforePaying() {
        OrderLeg old = forgotten(w1);
        drums.checkedAtKiosk(w1.getId(), true);
        assertThat(old.getDrumCheckedAt()).isNotNull();
        assertThat(walkIn(w1).isNeedsDrumCheck()).isFalse();
        assertThat(locked(w1)).isFalse();
        assertThat(count("select count(*) from order_events where order_id = ? and event_type = 'DRUM_CHECKED'"
                + " and data->>'result' = 'EMPTY_BY_CUSTOMER'", old.getOrderId())).isEqualTo(1);
    }

    @Test
    void aCustomerWhoSeesItemsBeforePayingLocksTheMachineUntilStaffClearIt() {
        forgotten(w1);
        drums.checkedAtKiosk(w1.getId(), false);
        AvailabilityService.Option o = walkIn(w1);
        assertThat(o.isAvailable()).isFalse();
        assertThat(o.getReason()).isEqualTo(AvailabilityService.DRUM_ITEMS_REASON);
        // Khách khác không tự mở khóa được.
        assertThatThrownBy(() -> drums.checkedAtKiosk(w1.getId(), true)).isInstanceOf(BusinessException.class);
        assertThat(locked(w1)).isTrue();

        assertThat(drums.confirmEmpty(w1.getId())).isEqualTo(1);
        assertThat(locked(w1)).isFalse();
        assertThat(walkIn(w1).getReason()).isNotEqualTo(AvailabilityService.DRUM_ITEMS_REASON);
    }

    @Test
    void aMachineThatWasNotFlaggedCannotBeLockedWithoutAnOrder() {
        assertThatThrownBy(() -> drums.checkedAtKiosk(w1.getId(), false)).isInstanceOf(BusinessException.class);
        drums.checkedAtKiosk(w1.getId(), true);
        assertThat(locked(w1)).isFalse();
    }

    @Test
    void aLockedMachineIsClosedTodayButOpenTomorrow() {
        forgotten(w1);
        drums.checkedAtKiosk(w1.getId(), false);
        flush();
        Instant noon = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh")).plusDays(1).atTime(12, 0)
                .atZone(java.time.ZoneId.of("Asia/Ho_Chi_Minh")).toInstant();
        assertThat(advance(Instant.now()).getReason()).isEqualTo(AvailabilityService.DRUM_ITEMS_REASON);
        String tomorrow = advance(noon).getReason();
        assertThat(tomorrow).isNotEqualTo(AvailabilityService.DRUM_ITEMS_REASON);
    }

    private AvailabilityService.Option advance(Instant start) {
        for (AvailabilityService.Option o : availability.advance(Order.Service.WASH, start, null, null).getWashers()) {
            if (o.getMachineId().equals(w1.getId())) return o;
        }
        throw new AssertionError("w1 missing");
    }

    // ---- Khách đã đặt, quét vé

    @Test
    void scanningAsksToLookInTheDrumBeforeTheStartTimeRuns() {
        forgotten(w1);
        Order o = paid(8);
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 0, 70);
        CheckInService.Result r = scan(o);
        assertThat(r.getOutcome()).isEqualTo(CheckInService.Outcome.DRUM_CHECK);
        assertThat(r.getMachineCode()).isEqualTo("G1W1");
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.SCHEDULED);

        assertThat(answer(o, true).getOutcome()).isEqualTo(CheckInService.Outcome.ACTIVATED);
        assertThat(l.getStatus()).isEqualTo(OrderLeg.Status.ACTIVATED);
        assertThat(l.getMachineId()).isEqualTo(w1.getId());
    }

    @Test
    void lookingInTheDrumAtTheLastMinuteDoesNotLoseTheTurn() {
        forgotten(w1);
        Order o = paid(0);
        o.setCheckinDeadlineAt(Instant.now().plusSeconds(20));
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 0, 70);
        assertThat(scan(o).getOutcome()).isEqualTo(CheckInService.Outcome.DRUM_CHECK);
        assertThat(l.getStartDeadlineAt()).isAfter(Instant.now().plusSeconds(150));
    }

    @Test
    void itemsInTheDrumMoveTheCustomerToAFreeMachineAtNoExtraCost() {
        forgotten(w1);
        w2.setPriceVnd(45_000L);
        machines.saveAndFlush(w2);
        for (Machine m : machines.findByMachineTypeOrderByDisplayOrderAscCodeAsc(Machine.Type.WASHER)) {
            if (!m.getId().equals(w1.getId()) && !m.getId().equals(w2.getId())) support.reserve(m.getId(), in(-5), in(200));
        }
        Order o = paid(8);
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 0, 70);
        scan(o);
        CheckInService.Result r = answer(o, false);
        assertThat(r.getOutcome()).isEqualTo(CheckInService.Outcome.ACTIVATED);
        assertThat(l.getMachineId()).isEqualTo(w2.getId());
        assertThat(l.getPriceAmount()).isEqualTo(30_000);
        assertThat(o.remainingAmount()).isZero();
        assertThat(locked(w1)).isTrue();
        assertThat(locked(w2)).isFalse();
    }

    @Test
    void theReplacementPrefersAMachineWhoseDrumIsKnownEmpty() {
        forgotten(w1);
        forgotten(w2);
        Machine w3 = machine("G1W3", Machine.Type.WASHER, 30);
        w3.setPriceVnd(40_000L);
        machines.saveAndFlush(w3);
        for (Machine m : machines.findByMachineTypeOrderByDisplayOrderAscCodeAsc(Machine.Type.WASHER)) {
            if (!java.util.Set.of(w1.getId(), w2.getId(), w3.getId()).contains(m.getId())) {
                support.reserve(m.getId(), in(-5), in(200));
            }
        }
        Order o = paid(8);
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 0, 70);
        scan(o);
        answer(o, false);
        assertThat(l.getMachineId()).isEqualTo(w3.getId());
    }

    @Test
    void itemsFoundAfterTheMachineOpenedAlsoLockItAndMoveTheCustomer() {
        Order o = paid(8);
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 0, 70);
        assertThat(scan(o).getOutcome()).isEqualTo(CheckInService.Outcome.ACTIVATED);
        CheckInService.Result r = answer(o, false);
        assertThat(r.getOutcome()).isEqualTo(CheckInService.Outcome.ACTIVATED);
        assertThat(l.getMachineId()).isNotEqualTo(w1.getId());
        assertThat(locked(w1)).isTrue();
    }

    @Test
    void aTicketThatNeverOpenedTheMachineCannotLockIt() {
        Order o = paid(8);
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 0, 70);
        assertThatThrownBy(() -> answer(o, false)).isInstanceOf(BusinessException.class);
        assertThat(locked(w1)).isFalse();
    }

    // ---- Hết máy: giữ đơn

    /** Khách tới, lồng còn đồ, không máy nào trống. */
    private OrderLeg waiting(Order o, int reservedTo) {
        forgotten(w1);
        takeAllOthers(w1, -5, 200);
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 0, reservedTo);
        scan(o);
        CheckInService.Result r = answer(o, false);
        assertThat(r.getOutcome()).isEqualTo(CheckInService.Outcome.DRUM_WAIT);
        return l;
    }

    @Test
    void withNoFreeMachineTheOrderIsHeldFifteenMinutesOnceAndEndsAsAStoreFault() {
        Order o = paid(5);
        OrderLeg l = waiting(o, 58);
        assertThat(Duration.between(Instant.now(), l.getStartDeadlineAt()).toMinutes()).isBetween(14L, 15L);
        assertThat(o.getCheckinDeadlineAt()).isEqualTo(l.getStartDeadlineAt());
        assertThat(support.reservation(l).getEndsAt()).isAfter(in(67));
        Instant until = l.getStartDeadlineAt();

        // Quét lại không cộng thêm giờ, đơn còn giữ.
        assertThat(scan(o).getOutcome()).isEqualTo(CheckInService.Outcome.DRUM_WAIT);
        assertThat(l.getStartDeadlineAt()).isEqualTo(until);
        booking.noShow(o.getId());
        assertThat(o.isOpen()).isTrue();

        o.setCheckinDeadlineAt(Instant.now().minusSeconds(31));
        l.setStartDeadlineAt(o.getCheckinDeadlineAt());
        booking.noShow(o.getId());
        assertThat(o.getCancellationKind()).isEqualTo(Order.CancellationKind.STORE_FAULT);
        assertThat(violation(o)).isFalse();
    }

    @Test
    void theHoldNeverPushesTheNextBooking() {
        Order o = paid(5);
        support.reserve(w1.getId(), in(65), in(140));
        OrderLeg l = waiting(o, 58);
        // 65 phút trừ bấm START 3, giặt 30, lấy đồ 15, dọn 5: chờ được tối đa 12 phút.
        assertThat(l.getStartDeadlineAt()).isBetween(in(10), in(12));
        assertThat(support.reservation(l).getEndsAt()).isBeforeOrEqualTo(in(65));
    }

    @Test
    void whenStaffClearTheDrumTheWaitingCustomerGetsTenMinutesAndANotice() {
        Order o = paid(5);
        OrderLeg l = waiting(o, 70);
        l.setStartDeadlineAt(Instant.now().plusSeconds(60));
        o.setCheckinDeadlineAt(l.getStartDeadlineAt());
        flush();
        drums.confirmEmpty(w1.getId());
        assertThat(Duration.between(Instant.now(), l.getStartDeadlineAt()).toMinutes()).isBetween(9L, 10L);
        assertThat(count("select count(*) from notifications where order_id = ? and channel = 'IN_APP'"
                + " and payload->>'title' = 'Máy G1W1 đã sẵn sàng'", o.getId())).isEqualTo(1);
        assertThat(scan(o).getOutcome()).isEqualTo(CheckInService.Outcome.ACTIVATED);
        assertThat(l.getMachineId()).isEqualTo(w1.getId());
    }

    @Test
    void theJobMovesAWaitingOrderWhenAnotherMachineFreesUpAndGivesTimeToComeBack() {
        Order o = paid(5);
        OrderLeg l = waiting(o, 70);
        l.setStartDeadlineAt(Instant.now().plusSeconds(60));
        o.setCheckinDeadlineAt(l.getStartDeadlineAt());
        Machine w3 = machine("G1W3", Machine.Type.WASHER, 30);
        flush();
        assertThat(job.candidates(Instant.now())).contains(l.getId());
        job.reassign(l.getId());
        assertThat(l.getMachineId()).isEqualTo(w3.getId());
        assertThat(Duration.between(Instant.now(), l.getStartDeadlineAt()).toMinutes()).isBetween(9L, 10L);
    }

    @Test
    void aBookingOnALockedMachineWaitsForStaffAndIsANoShowOnlyIfTheMachineWasReady() {
        Order o = paid(8);
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 0, 70);
        takeAllOthers(w1, -5, 200);
        forgotten(w1);
        drums.checkedAtKiosk(w1.getId(), false);
        flush();
        Instant deadline = l.getStartDeadlineAt();
        job.reassign(l.getId());
        assertThat(l.getStartDeadlineAt()).isEqualTo(deadline);
        assertThat(o.isOpen()).isTrue();

        drums.confirmEmpty(w1.getId());
        o.setCheckinDeadlineAt(Instant.now().minusSeconds(31));
        l.setStartDeadlineAt(o.getCheckinDeadlineAt());
        booking.noShow(o.getId());
        assertThat(o.getStatus()).isEqualTo(Order.Status.NO_SHOW);
    }

    @Test
    void ordersSayTheyWaitForTheDrum() {
        Order o = paid(5);
        waiting(o, 70);
        flush();
        assertThat(views.view(o, false).getLegs().get(0).isDrumBlocked()).isTrue();
        drums.confirmEmpty(w1.getId());
        flush();
        assertThat(views.view(o, false).getLegs().get(0).isDrumBlocked()).isFalse();
    }

    // ---- Máy sấy của giặt + sấy

    private OrderLeg washDone(Order o) {
        OrderLeg wash = leg(o, 1, w1, OrderLeg.Status.RUNNING, -30, 25);
        wash.setStartedAt(in(-30));
        OrderLeg dry = leg(o, 2, d1, OrderLeg.Status.SCHEDULED, 0, 65);
        flush();
        runs.finish(wash);
        return dry;
    }

    private void lockDryer() {
        forgotten(d1);
        drums.checkedAtKiosk(d1.getId(), false);
    }

    @Test
    void aLockedDryerWaitsWhenTheWashEndsAndOpensOnceStaffClearIt() {
        takeAllOthers(d1, -5, 300);
        lockDryer();
        Order o = order(Order.Service.WASH_DRY, in(-40));
        OrderLeg dry = washDone(o);
        assertThat(dry.getStatus()).isEqualTo(OrderLeg.Status.SCHEDULED);
        assertThat(Duration.between(Instant.now(), dry.getStartDeadlineAt()).toMinutes()).isBetween(14L, 15L);
        runs.activateDryerIfDue(dry.getId());
        assertThat(dry.getStatus()).isEqualTo(OrderLeg.Status.SCHEDULED);

        drums.confirmEmpty(d1.getId());
        runs.activateDryerIfDue(dry.getId());
        assertThat(dry.getStatus()).isEqualTo(OrderLeg.Status.ACTIVATED);
        assertThat(dry.getMachineId()).isEqualTo(d1.getId());
    }

    @Test
    void aLockedDryerIsReplacedWhenAnotherIsFree() {
        lockDryer();
        Machine d2 = machine("G1D2", Machine.Type.DRYER, 40);
        Order o = order(Order.Service.WASH_DRY, in(-40));
        OrderLeg dry = washDone(o);
        assertThat(dry.getMachineId()).isNotEqualTo(d1.getId());
        assertThat(d2.drumBlocked()).isFalse();
        assertThat(dry.getStatus()).isEqualTo(OrderLeg.Status.ACTIVATED);
    }

    @Test
    void aDryerThatStaysLockedEndsTheDryLegWithoutAViolation() {
        takeAllOthers(d1, -5, 300);
        lockDryer();
        Order o = order(Order.Service.WASH_DRY, in(-40));
        OrderLeg dry = washDone(o);
        dry.setStartDeadlineAt(Instant.now().minusSeconds(5));
        flush();
        runs.activateDryerIfDue(dry.getId());
        assertThat(dry.getStatus()).isEqualTo(OrderLeg.Status.CANCELLED);
        assertThat(violation(o)).isFalse();
    }

    // ---- Nhân viên

    @Test
    void staffSeeReportedMachinesFirstEvenWithoutAnOlderFlag() {
        forgotten(w2);
        Order o = paid(8);
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 0, 70);
        scan(o);
        answer(o, false);
        flush();
        java.util.List<DrumCheckService.DrumCheck> list = drums.pending();
        assertThat(list.get(0).getMachineCode()).isEqualTo("G1W1");
        assertThat(list.get(0).getItemsReportedAt()).isNotNull();
        assertThat(list).filteredOn(d -> d.getMachineCode().equals("G1W2")).singleElement()
                .satisfies(d -> assertThat(d.getItemsReportedAt()).isNull());
        assertThat(drums.confirmEmpty(w1.getId())).isEqualTo(1);
        flush();
        assertThat(drums.pending()).noneMatch(d -> d.getMachineCode().equals("G1W1"));
    }

    @Test
    void anAnswerAboutAnotherMachineIsNotRecordedForTheCurrentOne() {
        forgotten(w2);
        Order o = paid(8);
        leg(o, 1, w2, OrderLeg.Status.SCHEDULED, 0, 70);
        flush();
        for (boolean empty : new boolean[]{true, false}) {
            CheckInService.Result r = checkIn.drumChecked(KIOSK, o.getId(), w1.getId(), empty);
            assertThat(r.getOutcome()).isEqualTo(CheckInService.Outcome.DRUM_CHECK);
            assertThat(locked(w1)).isFalse();
            assertThat(locked(w2)).isFalse();
            assertThat(walkIn(w2).isNeedsDrumCheck()).isTrue();
        }
    }

    @Test
    void aCustomerChoosingALaterTurnCannotLockAMachineOpenForSomeoneElse() {
        forgotten(w1);
        Order o = paid(8);
        leg(o, 1, w1, OrderLeg.Status.ACTIVATED, 0, 70);
        flush();
        drums.checkedAtKiosk(w1.getId(), true);
        assertThat(support.drumUnchecked(java.util.List.of(w1.getId()))).contains(w1.getId());
        assertThatThrownBy(() -> drums.checkedAtKiosk(w1.getId(), false)).hasMessageContaining("đang có khách khác dùng");
        assertThat(locked(w1)).isFalse();
    }

    @Test
    void theKioskBodiesAreReadFromJson() {
        String json = "{\"machineId\":\"" + w1.getId() + "\",\"empty\":false}";
        assertThat(mapper.readValue(json, KioskController.OrderDrumAnswerBody.class))
                .isEqualTo(new KioskController.OrderDrumAnswerBody(w1.getId(), false));
        assertThat(mapper.readValue("{\"empty\":true}", KioskController.DrumAnswerBody.class).getEmpty()).isTrue();
        assertThat(mapper.readValue("{}", KioskController.DrumAnswerBody.class).getEmpty()).isNull();
    }

    @Test
    void anOldFlagDisappearsOnceTheNextCustomerUsedTheMachine() {
        forgotten(w1);
        Order later = order(Order.Service.WASH, in(-2));
        OrderLeg l = leg(later, 1, w1, OrderLeg.Status.DONE, 0, 1);
        l.setStartedAt(in(-3));
        l.setDoneAt(in(-1));
        flush();
        assertThat(walkIn(w1).isNeedsDrumCheck()).isFalse();
    }
}
