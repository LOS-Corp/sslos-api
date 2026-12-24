package com.laundry.order;

import com.laundry.assisted.LockerAllocator;
import com.laundry.assisted.LockerAssignment;
import com.laundry.assisted.LockerAssignmentRepository;
import com.laundry.common.error.BusinessException;
import com.laundry.device.DeviceCommand;
import com.laundry.device.DeviceCommandService;
import com.laundry.device.DeviceEvents;
import com.laundry.device.link.DeviceNotConnectedException;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Đồ bỏ quên cất vào ngăn tủ: nhân viên cất, khách tự mở ở kiosk, và các nhánh không suôn sẻ. */
class FoundItemLockerFlowTest extends OrderFlowTestBase {

    @Autowired
    FoundItemService found;
    @Autowired
    FoundItemRepository items;
    @Autowired
    FoundItemLocker locker;
    @Autowired
    LockerAllocator allocator;
    @Autowired
    LockerAssignmentRepository assignments;
    @Autowired
    CheckInService checkIn;
    @Autowired
    ObjectMapper mapper;
    @Autowired
    OrderControllers.CustomerOrderController customerApi;
    @Autowired
    EntityManager em;

    final UUID kiosk = UUID.randomUUID();
    UUID lockerId;

    @BeforeEach
    void lockerAndStaff() {
        // Tủ có sẵn trong dữ liệu mẫu (nếu có) không được tính vào hạn mức.
        jdbc.update("update lockers set admin_status = 'MAINTENANCE'");
        // Đồ bỏ quên đang ở tủ của DB dev cũng vậy (test tự hoàn tác).
        jdbc.update("update locker_assignments set active = false where active and purpose = 'FOUND_ITEM'");
        lockerId = locker("T9", 2, "ESP-0000000000F1");
        when(devices.lockerTarget(any())).thenReturn(new DeviceCommandService.Target("ESP-0000000000F1", "T9"));
        Actor.User staff = new Actor.User(customer, "nv@test.local", Set.of(Role.STAFF));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(staff, null, List.of()));
        jdbc.update("insert into kiosks (id, code, name, api_key_hash) values (?, 'K9', 'Kiosk test', ?)", kiosk,
                UUID.randomUUID().toString());
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    private UUID locker(String code, int compartments, String deviceId) {
        UUID id = UUID.randomUUID();
        jdbc.update("insert into lockers (id, code, name) values (?, ?, 'Tủ test')", id, code);
        for (int no = 1; no <= compartments; no++) {
            jdbc.update("insert into locker_compartments (locker_id, compartment_no) values (?, ?)", id, no);
        }
        jdbc.update("insert into devices (id, device_type, public_key, key_fingerprint, link_state, locker_id)"
                + " values (?, 'LOCKER', 'k', 'TEST', 'BOUND', ?)", deviceId, id);
        when(devices.isLockerOnline(id)).thenReturn(true);
        return id;
    }

    /** Đơn giặt đã hết giờ lấy đồ ở máy G1W1, máy đang chờ nhân viên xem lồng. */
    private Order leftBehind() {
        Order o = order(Order.Service.WASH, in(-100));
        unloading(o, 1);
        return o;
    }

    private OrderLeg unloading(Order o, int no) {
        OrderLeg l = leg(o, no, w1, OrderLeg.Status.AWAITING_UNLOAD, -90, -40);
        l.setStartedAt(in(-80));
        l.setFinishedAt(in(-50));
        return legs.saveAndFlush(l);
    }

    private static List<FoundItemService.ItemCount> clothes() {
        return List.of(new FoundItemService.ItemCount(FoundItem.Category.CLOTHES, 2));
    }

    private FoundItemService.StaffView store(Order o) {
        return found.record(w1.getId(), o.getId(), clothes(), null, null, null, true);
    }

    private FoundItem item(FoundItemService.StaffView v) {
        return items.findById(v.getId()).get();
    }

    private LockerAssignment holding(FoundItemService.StaffView v) {
        return assignments.findById(item(v).getLockerAssignmentId()).get();
    }

    private DeviceCommandService.Spec lastCommand() {
        ArgumentCaptor<DeviceCommandService.Spec> spec = ArgumentCaptor.forClass(DeviceCommandService.Spec.class);
        verify(devices, atLeastOnce()).send(any(), spec.capture());
        return spec.getValue();
    }

    /** Bo tủ trả lời lệnh mở gần nhất. */
    private void boardReplies(String type, String extra) {
        DeviceCommandService.Spec spec = lastCommand();
        DeviceCommand cmd = new DeviceCommand();
        cmd.setDeviceId("ESP-0000000000F1"); // cùng bo với tin trả lời bên dưới (KT-24)
        cmd.setLockerAssignmentId(spec.getLockerAssignmentId());
        cmd.setPayload(mapper.writeValueAsString(spec.getFields()));
        when(devices.find(spec.getId())).thenReturn(cmd);
        locker.onLockerAuth(new DeviceEvents.Auth("ESP-0000000000F1", null, lockerId, type,
                mapper.readTree("{\"accessId\":\"" + spec.getId() + "\"" + extra + "}")));
        em.flush();
    }

    private void doorOpenedAndClosed() {
        boardReplies("COMPARTMENT_CLOSED", ",\"opened\":true");
    }

    private List<String> notices(Order o) {
        return jdbc.queryForList("select payload->>'body' from notifications where order_id = ? and channel = 'IN_APP'"
                + " and type = 'FOUND_ITEM_NOTICE' order by created_at", String.class, o.getId());
    }

    /** Lùi giờ các mốc của món như thể đã qua {@code minutes} phút. */
    private void minutesPass(FoundItemService.StaffView v, int minutes) {
        FoundItem f = item(v);
        LockerAssignment a = holding(v);
        a.setStartsAt(back(a.getStartsAt(), minutes));
        a.setLastOpenedAt(back(a.getLastOpenedAt(), minutes));
        a.setLastClosedAt(back(a.getLastClosedAt(), minutes));
        f.setLockerStoredAt(back(f.getLockerStoredAt(), minutes));
        f.setCustomerOpenedAt(back(f.getCustomerOpenedAt(), minutes));
        em.flush();
    }

    private static Instant back(Instant at, int minutes) {
        return at == null ? null : at.minusSeconds(minutes * 60L);
    }

    private FoundItemService.StaffView stored(Order o) {
        FoundItemService.StaffView v = store(o);
        doorOpenedAndClosed();
        return found.storedInLocker(v.getId());
    }

    // ---------------------------------------------------------------- luồng chính

    @Test
    void theItemWaitsInTheLockerUntilTheCustomerTakesIt() {
        Order o = leftBehind();

        FoundItemService.StaffView v = store(o);
        assertThat(v.getLocker().getCompartment()).isEqualTo("T9-1");
        assertThat(v.getLocker().getOpenedAt()).isNotNull();
        assertThat(v.getLocker().getStoredAt()).isNull();
        assertThat(lastCommand().getFields()).containsEntry("compartment", 1).containsEntry("purpose", "STAFF_FOUND_STORE");
        // Máy nhường khách sau ngay, nhưng chưa báo khách và khách chưa mở được ngăn.
        assertThat(orders.findById(o.getId()).get().getStatus()).isEqualTo(Order.Status.COMPLETED);
        assertThat(notices(o)).isEmpty();
        assertThat(found.ofOrder(o.getId()).get(0).getCompartment()).isNull();
        assertThatThrownBy(() -> found.openForCustomer(kiosk, o.getId())).isInstanceOf(BusinessException.class)
                .hasMessageContaining("không ở trong tủ");

        doorOpenedAndClosed();
        found.storedInLocker(v.getId());
        assertThat(notices(o)).singleElement().asString().contains("ngăn T9-1").contains("kiosk").contains(o.getCode());
        assertThat(found.ofOrder(o.getId()).get(0).getCompartment()).isEqualTo("T9-1");

        FoundItemService.CustomerOpen opened = found.openForCustomer(kiosk, o.getId());
        assertThat(opened.isOpened()).isTrue();
        assertThat(opened.getCompartment()).isEqualTo("T9-1");
        assertThat(lastCommand().getFields()).containsEntry("purpose", "FOUND_PICKUP");
        // Bấm xác nhận khi cửa chưa hề mở: ngăn không được nhả.
        assertThatThrownBy(() -> found.confirmTaken(o.getId())).hasMessageContaining("đóng chặt cửa");

        doorOpenedAndClosed();
        found.confirmTaken(o.getId());
        em.flush();
        FoundItemService.StaffView done = found.get(v.getId());
        assertThat(done.getStatus()).isEqualTo(FoundItem.Status.RETURNED);
        assertThat(done.isSelfPickedUp()).isTrue();
        assertThat(done.getLocker()).isNull();
        assertThat(holding(v).isActive()).isFalse();
        assertThat(allocator.freeCount()).isEqualTo(2);
    }

    /** Người đăng nhập trong test có id của khách {@code customer}. */
    @Test
    void theOwnerTakesTheItemFromTheAppWithoutTheKiosk() {
        Order o = leftBehind();
        FoundItemService.StaffView v = stored(o);
        FoundItemService.CustomerOpen opened = customerApi.openFoundItem(o.getId());
        assertThat(opened.isOpened()).isTrue();
        assertThat(opened.getCompartment()).isEqualTo("T9-1");
        assertThat(lastCommand().getSource()).isEqualTo(DeviceCommand.Source.SYSTEM);
        assertThatThrownBy(() -> customerApi.openFoundItem(o.getId())).hasMessageContaining("Ngăn vừa được mở");
        assertThatThrownBy(() -> customerApi.confirmFoundItem(o.getId())).hasMessageContaining("đóng chặt cửa");
        doorOpenedAndClosed();
        customerApi.confirmFoundItem(o.getId());
        em.flush();
        assertThat(item(v).getStatus()).isEqualTo(FoundItem.Status.RETURNED);
        assertThat(allocator.freeCount()).isEqualTo(2);
    }

    @Test
    void anotherCustomerCannotOpenTheCompartment() {
        Order o = leftBehind();
        stored(o);
        Actor.User other = new Actor.User(UUID.randomUUID(), "khac@test.local", Set.of(Role.CUSTOMER));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(other, null, List.of()));
        assertThatThrownBy(() -> customerApi.openFoundItem(o.getId())).hasMessageContaining("đơn");
        assertThatThrownBy(() -> customerApi.confirmFoundItem(o.getId())).hasMessageContaining("đơn");
        assertThat(lastCommand().getFields()).containsEntry("purpose", "STAFF_FOUND_STORE");
    }

    @Test
    void theKioskScanTellsWhichCompartmentHoldsTheItem() {
        Order o = leftBehind();
        stored(o);
        String last4 = users.findById(customer).get().getPhone();
        last4 = last4.substring(last4.length() - 4);
        CheckInService.Result r = checkIn.scan(kiosk, null, o.getCode(), last4);
        assertThat(r.getOutcome()).isEqualTo(CheckInService.Outcome.FOUND_ITEMS);
        assertThat(r.getMessage()).contains("ngăn T9-1");
    }

    @Test
    void theCustomerReopensUntilDone() {
        Order o = leftBehind();
        stored(o);
        found.openForCustomer(kiosk, o.getId());
        doorOpenedAndClosed();
        found.openForCustomer(kiosk, o.getId());
        doorOpenedAndClosed();
        found.confirmTaken(o.getId());
        assertThat(items.existsByOrderIdAndStatus(o.getId(), FoundItem.Status.STORED)).isFalse();
        // Đã trả rồi thì không mở được nữa.
        em.flush();
        assertThatThrownBy(() -> found.openForCustomer(kiosk, o.getId())).hasMessageContaining("không ở trong tủ");
    }

    @Test
    void aLockerWithoutDoorSensorTrustsTheCustomer() {
        Order o = leftBehind();
        FoundItemService.StaffView v = store(o);
        found.storedInLocker(v.getId());
        found.openForCustomer(kiosk, o.getId());
        found.confirmTaken(o.getId());
        assertThat(item(v).getStatus()).isEqualTo(FoundItem.Status.RETURNED);
    }

    @Test
    void aBrokenDoorSensorStillLetsTheCustomerConfirm() {
        Order o = leftBehind();
        FoundItemService.StaffView v = store(o);
        boardReplies("COMPARTMENT_CLOSED", ",\"opened\":false");
        found.storedInLocker(v.getId());
        found.openForCustomer(kiosk, o.getId());
        boardReplies("COMPARTMENT_CLOSED", ",\"opened\":false");
        found.confirmTaken(o.getId());
        assertThat(item(v).getStatus()).isEqualTo(FoundItem.Status.RETURNED);
    }

    // ---------------------------------------------------------------- tủ không mở được

    @Test
    void anOfflineLockerAtTheWrongMomentKeepsTheRecordAndStaffPickTheShelf() {
        Order o = leftBehind();
        doThrow(new DeviceNotConnectedException("mất kết nối")).when(devices).send(any(), any());
        FoundItemService.StaffView v = store(o);
        assertThat(v.getLocker().getOpenedAt()).isNull();
        assertThatThrownBy(() -> found.storedInLocker(v.getId())).hasMessageContaining("chưa mở được");

        FoundItemService.StaffView shelf = found.moveToShelf(v.getId(), "Kệ A");
        assertThat(shelf.getLocker()).isNull();
        assertThat(shelf.getStorageLocation()).isEqualTo("Kệ A");
        assertThat(allocator.freeCount()).isEqualTo(2);
        assertThat(notices(o)).singleElement().asString().contains("gặp nhân viên").doesNotContain("ngăn");
    }

    @Test
    void aJammedCompartmentIsReopenedByStaff() {
        Order o = leftBehind();
        FoundItemService.StaffView v = store(o);
        boardReplies("OPEN_FAILED", ",\"reason\":\"LOCKER_ERROR\"");
        assertThat(found.get(v.getId()).getLocker().getOpenedAt()).isNull();

        assertThat(found.openLocker(v.getId()).getLocker().getOpenedAt()).isNotNull();
        assertThat(lastCommand().getFields()).containsEntry("purpose", "STAFF_FOUND_STORE");
        doorOpenedAndClosed();
        found.storedInLocker(v.getId());
        assertThat(notices(o)).hasSize(1);
        // Đã cất rồi thì mở lại là để lấy ra.
        found.openLocker(v.getId());
        assertThat(lastCommand().getFields()).containsEntry("purpose", "STAFF_FOUND_TAKE");
    }

    @Test
    void theCustomerIsSentToStaffWhenTheLockerIsOffline() {
        Order o = leftBehind();
        FoundItemService.StaffView v = stored(o);
        doThrow(new DeviceNotConnectedException("mất kết nối")).when(devices).send(any(), any());
        FoundItemService.CustomerOpen r = found.openForCustomer(kiosk, o.getId());
        assertThat(r.isOpened()).isFalse();
        assertThat(r.getMessage()).contains("gặp nhân viên");
        assertThat(item(v).getCustomerOpenedAt()).isNull();
    }

    @Test
    void aDoorNeverPulledNeedsNoStaffCheck() {
        Order o = leftBehind();
        FoundItemService.StaffView v = stored(o);
        found.openForCustomer(kiosk, o.getId());
        boardReplies("COMPARTMENT_CLOSED", ",\"opened\":false");
        assertThat(item(v).getCustomerOpenedAt()).isNull();
        assertThatThrownBy(() -> found.confirmTaken(o.getId())).hasMessageContaining("Bấm mở lại ngăn");
    }

    // ---------------------------------------------------------------- bỏ dở

    @Test
    void theCustomerIsToldToSeeStaffWhenStoringIsNeverConfirmed() {
        Order o = leftBehind();
        FoundItemService.StaffView v = store(o);
        assertThat(found.storingOverdue(Instant.now())).isEmpty();

        minutesPass(v, 16);
        assertThat(found.get(v.getId()).getLocker().getAttention()).isEqualTo(FoundItemLocker.Attention.NOT_STORED);
        // Món cất dở đếm riêng, không lẫn vào "cần kiểm tra ngăn" (HT5-06).
        assertThat(found.summary().getStoring()).isEqualTo(1);
        assertThat(found.summary().getLockerAttention()).isZero();
        assertThat(found.storingOverdue(Instant.now())).containsExactly(v.getId());
        found.notifyStoringOverdue(v.getId());
        found.notifyStoringOverdue(v.getId());
        assertThat(found.storingOverdue(Instant.now())).isEmpty();
        assertThat(notices(o)).singleElement().asString().contains("gặp nhân viên");
        assertThat(holding(v).isActive()).isTrue();

        // Nhân viên xác nhận muộn: khách được báo lại là đồ ở ngăn tủ.
        found.storedInLocker(v.getId());
        assertThat(notices(o)).hasSize(2).anyMatch(b -> b.contains("ngăn T9-1"));
    }

    @Test
    void anUnconfirmedPickupKeepsTheCompartmentUntilStaffLook() {
        Order o = leftBehind();
        FoundItemService.StaffView v = stored(o);
        found.openForCustomer(kiosk, o.getId());
        doorOpenedAndClosed();
        minutesPass(v, 16);
        assertThat(found.get(v.getId()).getLocker().getAttention()).isEqualTo(FoundItemLocker.Attention.PICKUP_NOT_CONFIRMED);
        assertThatThrownBy(() -> found.confirmTaken(o.getId())).hasMessageContaining("mở lại ngăn");
        assertThat(holding(v).isActive()).isTrue();

        // Đồ vẫn còn: bỏ dấu, không báo khách lần nữa.
        assertThat(found.storedInLocker(v.getId()).getLocker().getAttention()).isNull();
        assertThat(notices(o)).hasSize(1);
        // Ngăn trống: nhân viên ghi đã trả, ngăn nhả.
        assertThatThrownBy(() -> found.giveBack(v.getId(), null, null, true)).hasMessageContaining("chưa mở ngăn");
        found.openForCustomer(kiosk, o.getId());
        FoundItemService.StaffView gone = found.giveBack(v.getId(), "Khách đã lấy ở ngăn tủ", null, true);
        assertThat(gone.getReturnCheck()).isEqualTo(FoundItem.ReturnCheck.LOCKER_EMPTY);
        assertThat(allocator.freeCount()).isEqualTo(2);
    }

    @Test
    void anItemLeftTooLongMovesToTheShelfAndTheCustomerIsTold() {
        Order o = leftBehind();
        FoundItemService.StaffView v = stored(o);
        minutesPass(v, 24 * 60 + 1);
        assertThat(found.get(v.getId()).getLocker().getAttention()).isEqualTo(FoundItemLocker.Attention.MOVE_TO_SHELF);
        int before = item(v).getNoticeCount();
        found.moveToShelf(v.getId(), "Kệ B");
        assertThat(item(v).getNoticeCount()).isEqualTo(before);
        assertThat(notices(o)).hasSize(2).anyMatch(b -> b.contains("chuyển từ ngăn tủ"));
        assertThat(found.ofOrder(o.getId()).get(0).getCompartment()).isNull();
        assertThatThrownBy(() -> found.openLocker(v.getId())).hasMessageContaining("không ở trong tủ");
    }

    // ---------------------------------------------------------------- không được cất tủ

    private String refusal(Order o, boolean valuables) {
        return found.lockerOption(w1.getId(), o == null ? null : o.getId(), valuables).getReason();
    }

    @Test
    void whatMustGoToTheShelf() {
        Order o = leftBehind();
        assertThat(found.lockerOption(w1.getId(), o.getId(), false).isAvailable()).isTrue();
        assertThat(refusal(null, false)).contains("Chưa rõ chủ");
        assertThat(refusal(o, true)).contains("vật dụng cá nhân");

        assertThatThrownBy(() -> found.record(w1.getId(), null, clothes(), null, null, null, true))
                .hasMessageContaining("Chưa rõ chủ").hasMessageContaining("Chọn cất ở kệ");
        assertThatThrownBy(() -> found.record(w1.getId(), o.getId(),
                List.of(new FoundItemService.ItemCount(FoundItem.Category.PERSONAL, 1)), null, null, null, true))
                .hasMessageContaining("vật dụng cá nhân");
        assertThat(items.findByOrderIdOrderByFoundAt(o.getId())).isEmpty();
    }

    @Test
    void anOrderWithADryerStillToRunGoesToTheShelf() {
        Order o = order(Order.Service.WASH_DRY, in(-100));
        unloading(o, 1);
        leg(o, 2, d1, OrderLeg.Status.ACTIVATED, 0, 60);
        assertThat(refusal(o, false)).contains("còn lượt chưa xong");
    }

    @Test
    void foundItemsUseAtMostHalfOfTheConnectedCompartments() {
        Order first = leftBehind();
        stored(first);
        assertThat(refusal(first, false)).contains("đã có đồ ở ngăn T9-1");

        Order second = order(Order.Service.WASH, in(-100));
        assertThat(refusal(second, false)).contains("hết phần ngăn cho phép (1/1 ngăn)");

        locker("T8", 2, "ESP-0000000000F2");
        assertThat(refusal(second, false)).isNull();
        when(devices.isLockerOnline(any())).thenReturn(false);
        assertThat(refusal(second, false)).contains("mất kết nối");
    }

    @Test
    void aSingleCompartmentStaysForAssistedLaundry() {
        jdbc.update("update locker_compartments set admin_status = 'OUT_OF_SERVICE' where locker_id = ? and compartment_no = 2",
                lockerId);
        assertThat(refusal(leftBehind(), false)).contains("để dành cho giặt hộ");
    }

    @Test
    void assistedLaundryTakingEveryCompartmentLeavesOnlyTheShelf() {
        for (int i = 0; i < 2; i++) {
            Order laundry = order(Order.Service.WASH, in(-100));
            allocator.assign(laundry.getId(), LockerAssignment.Purpose.PICK_UP, now, now, null);
        }
        assertThat(refusal(leftBehind(), false)).contains("hết ngăn trống");
    }

    // ---------------------------------------------------------------- không ảnh hưởng luồng khác

    @Test
    void closingTheOrderNeverFreesTheFoundItemCompartment() {
        Order o = leftBehind();
        FoundItemService.StaffView v = stored(o);
        allocator.releaseAll(o.getId());
        assertThat(holding(v).isActive()).isTrue();
    }

    @Test
    void theShelfStillWorksAsBefore() {
        Order o = leftBehind();
        FoundItemService.StaffView v = found.record(w1.getId(), o.getId(), clothes(), null, "Kệ A", null);
        assertThat(v.getLocker()).isNull();
        assertThat(v.getStorageLocation()).isEqualTo("Kệ A");
        assertThat(notices(o)).singleElement().asString().contains("gặp nhân viên");
        verify(devices, Mockito.never()).send(any(), any());
        assertThatThrownBy(() -> found.openForCustomer(kiosk, o.getId())).hasMessageContaining("gặp nhân viên");
        found.giveBack(v.getId(), null, o.getCode().toLowerCase(), false);
        assertThat(found.get(v.getId()).isSelfPickedUp()).isFalse();
    }

    @Test
    void walkInGuestsAreCalledInstead() {
        Order o = leftBehind();
        o.setChannel(Order.Channel.KIOSK);
        o.setCustomerId(null);
        o.setGuestPhone("+84901234567");
        orders.saveAndFlush(o);
        FoundItemService.StaffView v = stored(o);
        assertThat(notices(o)).isEmpty();
        assertThat(v.getGuestPhone()).isEqualTo("+84901234567");
        assertThat(v.getCalledAt()).isNull();
        FoundItemService.StaffView called = found.markCalled(v.getId());
        assertThat(called.getCalledAt()).isNotNull();
        assertThat(called.getCalledByName()).isEqualTo("Khách G1");
        assertThat(checkIn.find(UUID.randomUUID(), null, o.getCode(), "4567").getId()).isEqualTo(o.getId());
    }

    @Test
    void onlyOneActiveCompartmentPerOrderInTheDatabase() {
        Order o = leftBehind();
        stored(o);
        assertThatThrownBy(() -> {
            allocator.assign(o.getId(), LockerAssignment.Purpose.FOUND_ITEM, now.plusSeconds(1), now, null);
            em.flush();
        }).hasMessageContaining("ux_locker_assignments_found_item");
    }
}
