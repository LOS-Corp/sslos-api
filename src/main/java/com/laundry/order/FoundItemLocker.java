package com.laundry.order;

import com.laundry.assisted.LaundryService;
import com.laundry.assisted.LockerAllocator;
import com.laundry.assisted.LockerAssignment;
import com.laundry.assisted.LockerAssignmentRepository;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceCommand;
import com.laundry.device.DeviceCommandService;
import com.laundry.device.DeviceEvents;
import com.laundry.locker.LockerCompartment;
import com.laundry.locker.LockerCompartmentRepository;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Ngăn tủ giữ đồ bỏ quên, để khách tự tới kiosk mở lấy. Một món đi qua:
 * <ol>
 *   <li>Đang cất: đã giữ ngăn và mở cho nhân viên, chưa bấm "Đã bỏ đồ" ({@code lockerStoredAt} trống). Khách chưa mở được.</li>
 *   <li>Trong tủ: khách quét vé (hoặc mã đơn + 4 số cuối) ở kiosk để mở ngăn.</li>
 *   <li>Khách bấm "Đã lấy hết đồ" thì ngăn mới nhả. Mở mà không xác nhận thì ngăn vẫn giữ, nhân viên được nhắc ra xem.</li>
 * </ol>
 * Ở bước nào nhân viên cũng chuyển ra kệ được. Nghiệp vụ và thông báo nằm ở {@link FoundItemService}; lớp này chỉ lo ngăn tủ.
 */
@Component
@RequiredArgsConstructor
public class FoundItemLocker {

    /** Sau lần mở ngăn, quá khoảng này mà chưa ai xác nhận thì nhân viên phải ra xem ngăn. */
    static final Duration CONFIRM_WINDOW = Duration.ofMinutes(15);
    /** Để trong tủ lâu hơn khoảng này thì nhắc nhân viên chuyển ra kệ, trả ngăn cho giặt hộ. */
    static final Duration MAX_STAY = Duration.ofHours(24);

    /** purpose gửi kèm lệnh OPEN; bo tủ chỉ ghi lại, không kiểm tra giá trị. */
    static final String OPEN_STORE = "STAFF_FOUND_STORE";
    static final String OPEN_TAKE = "STAFF_FOUND_TAKE";
    static final String OPEN_CUSTOMER = "FOUND_PICKUP";

    /** Việc nhân viên phải làm với ngăn. */
    public enum Attention {
        /** Đã mở ngăn để cất mà chưa bấm "Đã bỏ đồ": đồ ở ngăn hay ở ngoài thì chưa rõ. */
        NOT_STORED,
        /** Khách đã mở ngăn mà chưa xác nhận: xem ngăn còn đồ không. */
        PICKUP_NOT_CONFIRMED,
        /** Quá {@link #MAX_STAY}: chuyển ra kệ. */
        MOVE_TO_SHELF
    }

    private final LockerAllocator allocator;
    private final LockerAssignmentRepository assignments;
    private final LockerCompartmentRepository compartments;
    private final FoundItemRepository items;
    private final OrderLegRepository legs;
    private final DeviceCommandService devices;
    private final OrderEventLog events;
    private final ObjectMapper mapper;
    private final Clock clock;

    /** Ngăn đang giữ món đồ, cho trang quản lý. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class LockerView {
        private final String compartment;
        /** Lần mở ngăn gần nhất; null khi ngăn chưa mở được. */
        private final Instant openedAt;
        /** Nhân viên bấm "Đã bỏ đồ"; null khi đang cất. */
        private final Instant storedAt;
        /** Khách đã mở ngăn, chưa xác nhận đã lấy. */
        private final Instant customerOpenedAt;
        private final Boolean doorClosed;
        private final boolean online;
        private final Attention attention;

        public LockerView(String compartment, Instant openedAt, Instant storedAt, Instant customerOpenedAt, Boolean doorClosed,
                          boolean online, Attention attention) {
            this.compartment = compartment;
            this.openedAt = openedAt;
            this.storedAt = storedAt;
            this.customerOpenedAt = customerOpenedAt;
            this.doorClosed = doorClosed;
            this.online = online;
            this.attention = attention;
        }
    }

    /** Phiếu giữ ngăn còn hiệu lực của món đồ; null khi món ở kệ hoặc đã xử lý xong. */
    LockerAssignment holding(FoundItem f) {
        if (f.getLockerAssignmentId() == null) return null;
        Optional<LockerAssignment> found = assignments.findById(f.getLockerAssignmentId());
        return found.isPresent() && found.get().isActive() ? found.get() : null;
    }

    String label(LockerAssignment a) {
        return allocator.place(a.getCompartmentId()).label();
    }

    /** Ngăn khách mở được ở kiosk ("L-02-1"); null khi món ở kệ, đang cất hoặc đã xử lý xong. */
    String readyCompartment(FoundItem f) {
        return readyCompartments(List.of(f)).get(f.getId());
    }

    /** Như {@link #readyCompartment} cho nhiều món, theo mã món: đọc ngăn một lần. */
    Map<UUID, String> readyCompartments(Collection<FoundItem> list) {
        List<FoundItem> stored = list.stream().filter(f -> f.getStatus() == FoundItem.Status.STORED && f.getLockerStoredAt() != null
                && f.getLockerAssignmentId() != null).toList();
        Map<UUID, UUID> compartments = new HashMap<>();
        for (LockerAssignment a : assignments.findAllById(stored.stream().map(FoundItem::getLockerAssignmentId).toList())) {
            if (a.isActive()) compartments.put(a.getId(), a.getCompartmentId());
        }
        Map<UUID, String> labels = allocator.labels(compartments.values());
        Map<UUID, String> result = new HashMap<>();
        for (FoundItem f : stored) {
            String label = labels.get(compartments.get(f.getLockerAssignmentId()));
            if (label != null) result.put(f.getId(), label);
        }
        return result;
    }

    /** Món của đơn đang nằm trong tủ chờ khách mở; null khi không có (mỗi đơn nhiều nhất một ngăn). */
    FoundItem ready(UUID orderId) {
        for (FoundItem f : items.findByOrderIdOrderByFoundAt(orderId)) {
            if (readyCompartment(f) != null) return f;
        }
        return null;
    }

    LockerView view(FoundItem f) {
        LockerAssignment a = f.getStatus() == FoundItem.Status.STORED ? holding(f) : null;
        if (a == null) return null;
        LockerAllocator.Place place = allocator.place(a.getCompartmentId());
        Optional<LockerCompartment> c = compartments.findById(a.getCompartmentId());
        return new LockerView(place.label(), a.getLastOpenedAt(), f.getLockerStoredAt(), f.getCustomerOpenedAt(),
                c.isPresent() ? c.get().getDoorClosed() : null, devices.isLockerOnline(place.getLockerId()),
                attention(f, a, clock.instant()));
    }

    static Attention attention(FoundItem f, LockerAssignment a, Instant now) {
        if (f.getLockerStoredAt() == null) {
            Instant since = a.getLastOpenedAt() == null ? a.getStartsAt() : a.getLastOpenedAt();
            return since.plus(CONFIRM_WINDOW).isAfter(now) ? null : Attention.NOT_STORED;
        }
        if (f.getCustomerOpenedAt() != null && !f.getCustomerOpenedAt().plus(CONFIRM_WINDOW).isAfter(now)) {
            return Attention.PICKUP_NOT_CONFIRMED;
        }
        return f.getLockerStoredAt().plus(MAX_STAY).isAfter(now) ? null : Attention.MOVE_TO_SHELF;
    }

    /**
     * Vì sao món này phải cất kệ; null = cất tủ được. {@code machineId}: máy vừa lấy đồ ra (lượt chờ lấy đồ ở máy này kết thúc
     * khi ghi nhận, nên không tính là lượt còn dở).
     */
    String refusal(Order o, UUID machineId, boolean valuables) {
        if (o == null) return "Chưa rõ chủ đồ nên khách không tự mở ngăn được";
        if (valuables) return "Có vật dụng cá nhân: cất riêng ở quầy";
        String owner = ownerRefusal(o, machineId);
        return owner != null ? owner : allocator.foundItemRefusal();
    }

    /** Phần của {@link #refusal} chỉ xét đơn của chủ đồ, không xét tủ còn ngăn hay không (món đang nằm sẵn trong ngăn). */
    String ownerRefusal(Order o, UUID machineId) {
        if (o.getService() == Order.Service.LAUNDRY) return "Đơn giặt hộ đã có ngăn tủ riêng";
        if (o.isOpen()) {
            for (OrderLeg l : legs.findByOrderIdOrderByLegNo(o.getId())) {
                boolean unloadingHere = l.getStatus() == OrderLeg.Status.AWAITING_UNLOAD && machineId != null
                        && machineId.equals(l.getMachineId());
                if (!unloadingHere && l.getStatus() != OrderLeg.Status.DONE && l.getStatus() != OrderLeg.Status.CANCELLED) {
                    return "Đơn " + o.getCode() + " còn lượt chưa xong: khách chỉ mở được ngăn sau khi đơn kết thúc";
                }
            }
        }
        Optional<LockerAssignment> other = assignments.findFirstByOrderIdAndPurposeAndActiveTrue(o.getId(),
                LockerAssignment.Purpose.FOUND_ITEM);
        return other.isPresent() ? "Đơn " + o.getCode() + " đã có đồ ở ngăn " + label(other.get()) : null;
    }

    /** Đổi chủ món đang ở ngăn: ngăn đi theo đơn mới, khách đơn cũ hết mở được. Gọi sau khi {@link #ownerRefusal} trả null. */
    void changeOwner(LockerAssignment a, UUID orderId) {
        a.setOrderId(orderId);
        assignments.saveAndFlush(a);
    }

    /**
     * HT5-05: vì sao chưa nhận được "Đã bỏ đồ"; null = nhận. Cùng phép kiểm cửa với đường khách ({@link LaundryService#doorRefusal}):
     * chỉ khi tủ đang kết nối và công tắc cửa từng báo đóng. {@code stillThere}: nhân viên xác nhận đồ vẫn còn trong ngăn, không
     * bắt mở lại, chỉ cần cửa không để mở.
     */
    String storeRefusal(LockerAssignment a, boolean stillThere) {
        Optional<LockerCompartment> c = compartments.findById(a.getCompartmentId());
        if (!c.isPresent() || c.get().getDoorSeenClosedAt() == null) return null;
        LockerAllocator.Place place = allocator.place(a.getCompartmentId());
        if (!devices.isLockerOnline(place.getLockerId())) return null;
        if (stillThere && !Boolean.FALSE.equals(c.get().getDoorClosed())) return null;
        return LaundryService.doorRefusal(c.get(), a, LockerAssignment.Purpose.FOUND_ITEM, place.label());
    }

    /** Giữ một ngăn cho món đồ, sau khi {@link #refusal} trả null. */
    LockerAssignment assign(FoundItem f) {
        Instant now = clock.instant();
        LockerAssignment a = allocator.assign(f.getOrderId(), LockerAssignment.Purpose.FOUND_ITEM, now, now, null);
        f.setLockerAssignmentId(a.getId());
        return a;
    }

    void release(LockerAssignment a) {
        allocator.release(a);
    }

    /**
     * Gửi lệnh mở ngăn. Ném {@link com.laundry.device.link.DeviceNotConnectedException} khi tủ mất kết nối.
     * {@code lastOpenedAt} là lúc gửi lệnh; bo báo không mở được thì xóa ({@link #onLockerAuth}).
     */
    void open(LockerAssignment a, String purpose, DeviceCommand.Source source, UUID kioskId, String reason) {
        LockerAllocator.Place place = allocator.place(a.getCompartmentId());
        UUID commandId = UUID.randomUUID();
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("compartment", place.getCompartmentNo());
        fields.put("accessId", commandId.toString());
        fields.put("purpose", purpose);
        devices.send(devices.lockerTarget(place.getLockerId()), new DeviceCommandService.Spec(commandId, "OPEN", fields, source,
                reason, null, a.getId(), kioskId));
        a.setOpenCount(a.getOpenCount() + 1);
        a.setLastOpenedAt(clock.instant());
        events.record(a.getOrderId(), "LOCKER_OPENED", null, null,
                LaundryService.openedData(place.label(), purpose, source));
    }

    /**
     * Khách bấm "Đã lấy hết đồ" có tin được không. Tủ đã từng báo mở rồi đóng cửa ở lần giữ ngăn này (cảm biến cửa dùng được)
     * thì phải có thêm một lần như vậy sau khi khách mở ngăn: bấm nhầm khi chưa kéo cửa sẽ nhả ngăn còn đồ cho khách khác.
     * Cảm biến hỏng hoặc không có thì tin lời khách, như giặt hộ.
     */
    void requireTaken(FoundItem f, LockerAssignment a) {
        Instant opened = f.getCustomerOpenedAt();
        if (opened == null || opened.plus(CONFIRM_WINDOW).isBefore(clock.instant())) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Ngăn chưa được mở gần đây. Bấm mở lại ngăn để lấy đồ.");
        }
        boolean sensorWorks = a.getLastClosedAt() != null;
        if (sensorWorks && a.getLastClosedAt().isBefore(opened)) {
            throw new BusinessException(ErrorCode.ORDER_STATE,
                    "Tủ chưa thấy cửa ngăn mở rồi đóng lại. Lấy đồ, đóng chặt cửa rồi bấm lại; chưa mở được thì bấm mở lại ngăn.");
        }
    }

    /**
     * Bo tủ báo về ngăn giữ đồ bỏ quên. {@code lastClosedAt} chỉ ghi khi cửa thật sự đã mở rồi đóng. Ngăn chỉ nhả khi có người
     * xác nhận, không nhả theo cảm biến.
     */
    @EventListener
    @Transactional
    public void onLockerAuth(DeviceEvents.Auth e) {
        if (e.getLockerId() == null) return;
        DeviceCommand cmd = devices.find(uuid(e.getBody().path("accessId").asString(null)));
        if (cmd == null || cmd.getLockerAssignmentId() == null) return;
        // Khóa món trước phiếu giữ ngăn, cùng thứ tự với FoundItemService.
        Optional<FoundItem> item = items.lockByAssignment(cmd.getLockerAssignmentId());
        Optional<LockerAssignment> locked = assignments.lock(cmd.getLockerAssignmentId());
        if (!locked.isPresent() || locked.get().getPurpose() != LockerAssignment.Purpose.FOUND_ITEM) return;
        LockerAssignment a = locked.get();
        if (LaundryService.fromOtherBoard(cmd, e, a.getOrderId(), events)) return;
        String purpose = purposeOf(cmd);
        boolean closed = "COMPARTMENT_CLOSED".equals(e.getType());
        if (closed && e.getBody().path("opened").asBoolean(false)) {
            a.setLastClosedAt(clock.instant());
            return;
        }
        if (closed) {
            events.device(a.getOrderId(), "LOCKER_CLOSED_UNUSED", e.getDeviceId(), Map.of("purpose", purpose));
        } else if ("OPEN_FAILED".equals(e.getType())) {
            a.setLastOpenedAt(null);
            events.device(a.getOrderId(), "LOCKER_OPEN_FAILED", e.getDeviceId(),
                    Map.of("purpose", purpose, "reason", e.getBody().path("reason").asString("")));
        } else {
            return;
        }
        // Khách chưa hề mở cửa: không cần nhân viên ra xem ngăn. Công tắc cửa chưa từng báo mở ở lần giữ này thì "không mở" có
        // thể là công tắc hỏng (đơn 7LRM4B): giữ nguyên dấu khách đã mở, khách vẫn xác nhận được.
        boolean neverOpened = !closed || a.getLastClosedAt() != null;
        if (neverOpened && OPEN_CUSTOMER.equals(purpose) && item.isPresent()) item.get().setCustomerOpenedAt(null);
    }

    private String purposeOf(DeviceCommand c) {
        try {
            JsonNode payload = mapper.readTree(c.getPayload());
            return payload.path("purpose").asString("");
        } catch (RuntimeException ex) {
            return "";
        }
    }

    private static UUID uuid(String raw) {
        try {
            return raw == null ? null : UUID.fromString(raw);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
