package com.laundry.order;

import com.laundry.assisted.LockerAssignment;
import com.laundry.assisted.LockerAssignmentRepository;
import com.laundry.device.DeviceCommandService;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import com.laundry.user.User;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** Test mù vòng 2, lô 3: đổi chủ đồ, đồ tìm thấy ngoài máy, đối chiếu khi trả, kiểm cửa khi cất tủ, tìm kiếm, số đếm. */
class FoundItemOwnerFlowTest extends OrderFlowTestBase {

    @Autowired
    FoundItemService found;
    @Autowired
    FoundItemRepository items;
    @Autowired
    LockerAssignmentRepository assignments;
    @Autowired
    OrderEventLog events;
    @Autowired
    EntityManager em;

    UUID lockerId;

    @BeforeEach
    void lockerAndStaff() {
        jdbc.update("update lockers set admin_status = 'MAINTENANCE'");
        jdbc.update("update locker_assignments set active = false where active and purpose = 'FOUND_ITEM'");
        lockerId = UUID.randomUUID();
        jdbc.update("insert into lockers (id, code, name) values (?, 'T8', 'Tủ test')", lockerId);
        for (int no = 1; no <= 4; no++) {
            jdbc.update("insert into locker_compartments (locker_id, compartment_no) values (?, ?)", lockerId, no);
        }
        jdbc.update("insert into devices (id, device_type, public_key, key_fingerprint, link_state, locker_id)"
                + " values ('ESP-0000000000F8', 'LOCKER', 'k', 'TEST', 'BOUND', ?)", lockerId);
        when(devices.isLockerOnline(lockerId)).thenReturn(true);
        when(devices.lockerTarget(any())).thenReturn(new DeviceCommandService.Target("ESP-0000000000F8", "T8"));
        Actor.User staff = new Actor.User(anotherCustomer(), "nv@test.local", Set.of(Role.STAFF));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(staff, null, List.of()));
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    /** Đơn giặt đã xong hẳn ở máy w1, lượt kết thúc {@code minutesAgo} phút trước. */
    private Order finished(UUID owner, int minutesAgo) {
        Order o = order(Order.Service.WASH, in(-minutesAgo - 60));
        o.setCustomerId(owner);
        o.setStatus(Order.Status.COMPLETED);
        o.setCompletedAt(in(-minutesAgo));
        OrderLeg l = leg(o, 1, w1, OrderLeg.Status.DONE, -minutesAgo - 10, -minutesAgo);
        l.setFinishedAt(in(-minutesAgo));
        legs.saveAndFlush(l);
        return orders.saveAndFlush(o);
    }

    private Order guest(Order o, String phone) {
        o.setChannel(Order.Channel.KIOSK);
        o.setCustomerId(null);
        o.setGuestPhone(phone);
        return orders.saveAndFlush(o);
    }

    private static List<FoundItemService.ItemCount> clothes() {
        return List.of(new FoundItemService.ItemCount(FoundItem.Category.CLOTHES, 3));
    }

    private FoundItemService.StaffView onShelf(Order o) {
        return found.record(w1.getId(), o == null ? null : o.getId(), clothes(), null, "Kệ A", null, false);
    }

    /** Tiêu đề các tin đồ bỏ quên khách của đơn còn thấy trong hộp. */
    private List<String> visible(Order o) {
        em.flush();
        return jdbc.queryForList("select payload->>'title' from notifications where order_id = ? and channel = 'IN_APP'"
                + " and type = 'FOUND_ITEM_NOTICE' and status in ('PENDING', 'SENT') order by created_at", String.class, o.getId());
    }

    private boolean audited(String action, UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("select exists (select 1 from audit_logs where action = ? and entity_id = ?)",
                Boolean.class, action, id.toString()));
    }

    private String last4(UUID user) {
        String phone = users.findById(user).get().getPhone();
        return phone.substring(phone.length() - 4);
    }

    // ---------------------------------------------------------------- đổi chủ (HT5-03, HT5-16)

    /** Người bấm đang thấy đúng chủ hiện tại. */
    private FoundItemService.StaffView changeOwner(java.util.UUID id, java.util.UUID orderId) {
        return found.changeOwner(id, orderId, items.findById(id).get().getOrderId());
    }

    /** L3-02: hai người cùng đổi chủ một món, người sau đang xem chủ cũ thì không ghi đè. */
    @Test
    void anOwnerChangedBySomeoneElseMeanwhileIsNotOverwritten() {
        Order first = finished(customer, 90);
        Order second = finished(anotherCustomer(), 20);
        FoundItemService.StaffView v = onShelf(first);
        found.changeOwner(v.getId(), second.getId(), first.getId());
        assertThatThrownBy(() -> found.changeOwner(v.getId(), null, first.getId()))
                .isInstanceOf(com.laundry.common.error.BusinessException.class)
                .hasMessage("Món này vừa được người khác đổi chủ. Tải lại để xem.")
                .satisfies(e -> assertThat(((com.laundry.common.error.BusinessException) e).code())
                        .isEqualTo(com.laundry.common.error.ErrorCode.CONFLICT));
        assertThatThrownBy(() -> found.changeOwner(v.getId(), first.getId(), null)).hasMessageContaining("vừa được người khác");
        assertThat(items.findById(v.getId()).get().getOrderId()).isEqualTo(second.getId());
        assertThat(found.changeOwner(v.getId(), null, second.getId()).getOrderId()).isNull();
    }

    @Test
    void theWrongOwnerIsCorrectedAndTheRightCustomerIsTold() {
        Order wrong = finished(customer, 90);
        Order right = finished(anotherCustomer(), 20);
        FoundItemService.StaffView v = onShelf(wrong);
        assertThat(visible(wrong)).containsExactly("Đồ bỏ quên của bạn đang được giữ");

        FoundItemService.StaffView moved = changeOwner(v.getId(), right.getId());

        assertThat(moved.getOrderCode()).isEqualTo(right.getCode());
        assertThat(moved.getNoticeCount()).isEqualTo(1);
        assertThat(found.ofOrder(wrong.getId())).isEmpty();
        assertThat(found.ofOrder(right.getId())).hasSize(1);
        assertThat(visible(wrong)).containsExactly("Đính chính: món đồ không phải của bạn");
        assertThat(visible(right)).containsExactly("Đồ bỏ quên của bạn đang được giữ");
        assertThat(events.has(wrong.getId(), "FOUND_ITEM_OWNER_CORRECTED")).isTrue();
        assertThat(events.has(right.getId(), "FOUND_ITEM_STORED")).isTrue();
        assertThat(audited("FOUND_ITEM_OWNER_CHANGED", v.getId())).isTrue();
    }

    @Test
    void theFirstCustomerIsToldAgainWhenTheItemComesBack() {
        Order a = finished(customer, 90);
        Order b = finished(anotherCustomer(), 20);
        FoundItemService.StaffView v = onShelf(a);
        changeOwner(v.getId(), b.getId());
        changeOwner(v.getId(), a.getId());
        assertThat(visible(a)).contains("Đồ bỏ quên của bạn đang được giữ");
        assertThat(visible(b)).containsExactly("Đính chính: món đồ không phải của bạn");
    }

    @Test
    void anUnknownOwnerCanBeSetAndLaterNamed() {
        Order o = finished(customer, 20);
        FoundItemService.StaffView v = onShelf(o);
        assertThat(changeOwner(v.getId(), null).getOrderId()).isNull();
        assertThat(visible(o)).containsExactly("Đính chính: món đồ không phải của bạn");
        assertThatThrownBy(() -> changeOwner(v.getId(), null)).hasMessageContaining("đang để là chưa rõ chủ");
        assertThat(changeOwner(v.getId(), o.getId()).getOrderCode()).isEqualTo(o.getCode());
        assertThatThrownBy(() -> changeOwner(v.getId(), o.getId())).hasMessageContaining("đang ghi cho đơn " + o.getCode());
    }

    @Test
    void onlyAnOrderThatRanOnTheMachineBeforeTheFindCanOwnIt() {
        Order o = finished(customer, 20);
        FoundItemService.StaffView v = onShelf(o);
        FoundItem f = items.findById(v.getId()).get();
        f.setFoundAt(in(-10));
        items.saveAndFlush(f);
        Order later = finished(anotherCustomer(), 5);
        assertThatThrownBy(() -> changeOwner(v.getId(), later.getId())).hasMessageContaining("vào lúc tìm thấy");
        Order elsewhere = order(Order.Service.WASH, in(-100));
        leg(elsewhere, 1, w2, OrderLeg.Status.DONE, -90, -40);
        assertThatThrownBy(() -> changeOwner(v.getId(), elsewhere.getId())).hasMessageContaining("không dùng máy");
    }

    @Test
    void aReturnedItemKeepsItsOwner() {
        Order o = finished(customer, 20);
        FoundItemService.StaffView v = onShelf(o);
        found.giveBack(v.getId(), null, o.getCode(), false);
        assertThatThrownBy(() -> changeOwner(v.getId(), null)).hasMessageContaining("đã được trả cho khách");
    }

    @Test
    void theRightCustomerGetsAtLeastADayWhenTheKeepTimeIsNearlyOver() {
        Order wrong = finished(customer, 90);
        Order right = finished(anotherCustomer(), 80);
        FoundItemService.StaffView v = onShelf(wrong);
        FoundItem f = items.findById(v.getId()).get();
        f.setDisposeAfter(in(30));
        items.saveAndFlush(f);
        assertThat(changeOwner(v.getId(), right.getId()).getDisposeAfter()).isAfter(Instant.now().plusSeconds(23 * 3600));
    }

    @Test
    void anItemInTheLockerFollowsTheNewOwnerOnly() {
        Order wrong = finished(customer, 90);
        Order right = finished(anotherCustomer(), 20);
        FoundItemService.StaffView v = found.record(w1.getId(), wrong.getId(), clothes(), null, null, null, true);
        found.storedInLocker(v.getId());
        em.flush();

        assertThatThrownBy(() -> changeOwner(v.getId(), null)).hasMessageContaining("Chuyển ra kệ");
        changeOwner(v.getId(), right.getId());
        em.flush();

        LockerAssignment a = assignments.findById(items.findById(v.getId()).get().getLockerAssignmentId()).get();
        assertThat(a.isActive()).isTrue();
        assertThat(a.getOrderId()).isEqualTo(right.getId());
        assertThatThrownBy(() -> found.openByOwner(wrong.getId())).hasMessageContaining("không ở trong tủ");
        assertThat(found.openByOwner(right.getId()).isOpened()).isTrue();
        // Khách vừa mở ngăn: có thể đã lấy đồ, phải xem ngăn trước khi đổi chủ.
        assertThatThrownBy(() -> changeOwner(v.getId(), wrong.getId())).hasMessageContaining("Khách vừa mở ngăn");
    }

    @Test
    void theOwnerListTellsWhichCustomerAlreadyTookTheirClothes() {
        Order took = finished(customer, 90);
        events.record(took.getId(), "UNLOADED_BY_CUSTOMER", null, null, java.util.Map.of("legNo", 1));
        Order left = finished(anotherCustomer(), 20);
        FoundItemService.StaffView v = onShelf(took);
        List<FoundItemService.Candidate> all = found.ownerOptions(v.getId(), null);
        assertThat(all).extracting(FoundItemService.Candidate::getOrderCode).containsExactly(left.getCode(), took.getCode());
        assertThat(all).extracting(FoundItemService.Candidate::isTakenByCustomer).containsExactly(false, true);
        assertThat(all.get(0).getOrderStatus()).isEqualTo(Order.Status.COMPLETED);
        assertThat(found.ownerOptions(v.getId(), left.getCode().toLowerCase()))
                .extracting(FoundItemService.Candidate::getOrderId).containsExactly(left.getId());
        assertThat(found.ownerOptions(v.getId(), last4(left.getCustomerId())))
                .extracting(FoundItemService.Candidate::getOrderId).contains(left.getId());
    }

    // ---------------------------------------------------------------- nơi khác trong cửa hàng (HT5-22)

    @Test
    void anItemFoundElsewhereIsRecordedWithoutAMachine() {
        assertThatThrownBy(() -> found.record(null, "  ", null, clothes(), null, null, null, false)).hasMessageContaining("chỗ tìm thấy");
        FoundItemService.StaffView v = found.record(null, "Ngăn 3 tủ T1", null, clothes(), null, "Kệ B", null, false);
        assertThat(v.getMachineId()).isNull();
        assertThat(v.getMachineCode()).isNull();
        assertThat(v.getFoundPlace()).isEqualTo("Ngăn 3 tủ T1");
        assertThat(found.ownerOptions(v.getId(), null)).isEmpty();

        Order o = finished(customer, 20);
        assertThat(found.ownerOptions(v.getId(), o.getCode())).extracting(FoundItemService.Candidate::getOrderId).containsExactly(o.getId());
        changeOwner(v.getId(), o.getId());
        em.flush();
        String body = jdbc.queryForObject("select payload->>'body' from notifications where order_id = ? and channel = 'IN_APP'"
                + " and type = 'FOUND_ITEM_NOTICE'", String.class, o.getId());
        assertThat(body).contains("để quên ở cửa hàng").doesNotContain("null").doesNotContain("Ngăn 3");
        assertThat(found.ofOrder(o.getId()).get(0).getMachineCode()).isNull();

        // Nhắc trước hạn thanh lý không cần máy.
        FoundItem f = items.findById(v.getId()).get();
        f.setFoundAt(in(-60 * 24 * 4));
        f.setLastNoticeAt(in(-60 * 24 * 3));
        items.saveAndFlush(f);
        found.remind(v.getId());
        assertThat(items.findById(v.getId()).get().getNoticeCount()).isEqualTo(2);
    }

    // ---------------------------------------------------------------- đối chiếu khi trả (HT5-14)

    @Test
    void theItemIsHandedOverOnlyAfterTheReceiverMatches() {
        Order o = guest(finished(customer, 20), "+84901234567");
        FoundItemService.StaffView v = onShelf(o);
        assertThatThrownBy(() -> found.giveBack(v.getId(), null, null, false)).hasMessage(FoundItemService.CHECK_REQUIRED);
        assertThatThrownBy(() -> found.giveBack(v.getId(), null, "9999", false)).hasMessage(FoundItemService.CHECK_MISMATCH);
        FoundItemService.StaffView done = found.giveBack(v.getId(), null, "4567", false);
        assertThat(done.getStatus()).isEqualTo(FoundItem.Status.RETURNED);
        assertThat(done.getReturnCheck()).isEqualTo(FoundItem.ReturnCheck.PHONE);
        em.flush();
        assertThat(jdbc.queryForObject("select return_check from found_items where id = ?", String.class, v.getId())).isEqualTo("PHONE");
    }

    // ---------------------------------------------------------------- kiểm cửa khi bấm "Đã bỏ đồ" (HT5-05)

    @Test
    void theItemIsNotStoredWhileTheDoorIsOpen() {
        Order o = finished(customer, 20);
        FoundItemService.StaffView v = found.record(w1.getId(), o.getId(), clothes(), null, null, null, true);
        door(false, true);
        assertThatThrownBy(() -> found.storedInLocker(v.getId())).hasMessageContaining("còn mở");
        // Tủ mất kết nối: không biết cửa thật, tin nhân viên.
        when(devices.isLockerOnline(lockerId)).thenReturn(false);
        assertThat(found.storedInLocker(v.getId()).getLocker().getStoredAt()).isNotNull();
    }

    @Test
    void aDoorThatWasNeverPulledOpenIsRefusedUntilItIs() {
        Order o = finished(customer, 20);
        FoundItemService.StaffView v = found.record(w1.getId(), o.getId(), clothes(), null, null, null, true);
        door(true, false);
        assertThatThrownBy(() -> found.storedInLocker(v.getId())).hasMessageContaining("không thấy cửa ngăn T8-1");
        LockerAssignment a = assignments.findById(items.findById(v.getId()).get().getLockerAssignmentId()).get();
        a.setLastClosedAt(Instant.now().plusSeconds(1));
        assignments.saveAndFlush(a);
        found.storedInLocker(v.getId());
        assertThat(items.findById(v.getId()).get().getLockerStoredAt()).isNotNull();
    }

    /** Công tắc cửa của các ngăn test đã từng báo đóng, trạng thái lúc này như tham số. */
    private void door(boolean closed, boolean unlocked) {
        em.flush();
        jdbc.update("update locker_compartments set door_seen_closed_at = now(), door_closed = ?, unlocked = ? where locker_id = ?",
                closed, unlocked, lockerId);
        em.clear();
    }

    // ---------------------------------------------------------------- tìm kiếm, số đếm, nhật ký (HT5-06, HT5-10, HT5-18, HT5-19)

    @Test
    void theListIsSearchedByOrderCodeOrPhone() {
        Order a = finished(customer, 20);
        Order b = guest(finished(customer, 90), "+84987600123");
        FoundItemService.StaffView one = onShelf(a);
        FoundItemService.StaffView two = onShelf(b);
        onShelf(null);
        List<FoundItem.Status> stored = List.of(FoundItem.Status.STORED);
        assertThat(found.list(stored, a.getCode().toLowerCase(), 0, 50).getItems()).extracting(FoundItemService.StaffView::getId)
                .containsExactly(one.getId());
        assertThat(found.list(stored, "0123", 0, 50).getItems()).extracting(FoundItemService.StaffView::getId).contains(two.getId())
                .doesNotContain(one.getId());
        assertThat(found.list(stored, "0987 600 123", 0, 50).getItems()).extracting(FoundItemService.StaffView::getId)
                .containsExactly(two.getId());
        assertThat(found.list(stored, "%", 0, 50).getItems()).isEmpty();
        assertThat(found.list(stored, " ", 0, 50).getTotalItems()).isGreaterThanOrEqualTo(3);
    }

    @Test
    void unfinishedStoringAndGuestsToCallAreCounted() {
        FoundItemService.Summary before = found.summary();
        Order member = finished(customer, 20);
        Order walkIn = guest(finished(customer, 90), "+84987600123");
        onShelf(member);
        FoundItemService.StaffView call = onShelf(walkIn);
        FoundItemService.Summary shelf = found.summary();
        assertThat(shelf.getToCall()).isEqualTo(before.getToCall() + 1);
        assertThat(shelf.getStoring()).isEqualTo(before.getStoring());

        found.markCalled(call.getId());
        assertThat(audited("FOUND_ITEM_CUSTOMER_CALLED", call.getId())).isTrue();
        assertThat(found.summary().getToCall()).isEqualTo(before.getToCall());

        Order second = guest(finished(customer, 200), "+84987600124");
        FoundItemService.StaffView storing = found.record(w1.getId(), second.getId(), clothes(), null, null, null, true);
        assertThat(found.summary().getStoring()).isEqualTo(before.getStoring() + 1);
        // Đang cất dở thì chưa mời gọi khách.
        assertThat(found.summary().getToCall()).isEqualTo(before.getToCall());
        found.storedInLocker(storing.getId());
        assertThat(found.summary().getStoring()).isEqualTo(before.getStoring());
        assertThat(found.summary().getToCall()).isEqualTo(before.getToCall() + 1);
    }

    @Test
    void phoneSearchIgnoresTheCountryPrefix() {
        assertThat(FoundItemService.Search.of("0987600123").phone).isEqualTo("987600123");
        assertThat(FoundItemService.Search.of("+84 987 600 123").phone).isEqualTo("987600123");
        assertThat(FoundItemService.Search.of("0123").phone).isEqualTo("0123");
        assertThat(FoundItemService.Search.of("  ")).isNull();
        User u = users.findById(customer).get();
        assertThat(u.getPhone()).endsWith(FoundItemService.Search.of(last4(customer)).phone);
    }
}
