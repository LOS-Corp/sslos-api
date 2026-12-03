package com.laundry.order;

import com.laundry.audit.AuditService;
import com.laundry.common.PageResponse;
import com.laundry.common.Phones;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import com.laundry.realtime.RealtimePublisher;
import com.laundry.security.Actor;
import com.laundry.store.StoreService;
import com.laundry.store.StoreSettings;
import com.laundry.user.User;
import com.laundry.user.UserRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Đồ bỏ quên trong lồng giặt / sấy, làm như tiệm tự phục vụ có nhân viên trực: máy chạy xong là dùng được ngay, không khóa
 * vì lồng còn đồ. Khách sau thấy lồng còn đồ thì gọi nhân viên; chỉ nhân viên được đụng vào đồ:
 * <ol>
 *   <li>Nhân viên lấy đồ ra, bỏ túi dán mã đơn, cất kệ rồi ghi nhận ({@link #record}): gắn với đơn dùng máy gần nhất (nhân
 *       viên chọn lại được), khách được báo; đơn đó còn trong giờ lấy đồ thì kết thúc luôn, máy nhường cho khách sau.</li>
 *   <li>Khách quay lại, đưa mã đơn / QR; nhân viên trả đồ ({@link #giveBack}).</li>
 *   <li>Trước hạn thanh lý khách được nhắc thêm {@code lost_item_notice_count} lần (job); quá hạn nhân viên thanh lý
 *       ({@link #dispose}).</li>
 * </ol>
 * Cửa hàng không tính phí giữ đồ: nhân viên chỉ thu giữ để máy nhường khách sau. Số ngày trước khi thanh lý (mặc định 5)
 * và số lần nhắc lấy từ tham số cửa hàng (§18). Nhân viên chọn nhanh loại đồ ({@link FoundItem.Category}); mô tả được
 * ghép từ các loại, số lượng và ghi chú ({@link #describe}).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class FoundItemService {

    /** Đơn được gợi ý làm chủ đồ: đã dùng máy này trong khoảng này. */
    static final Duration CANDIDATE_WINDOW = Duration.ofHours(48);

    private final FoundItemRepository items;
    private final MachineRepository machines;
    private final OrderRepository orders;
    private final OrderLegRepository legs;
    private final UserRepository users;
    private final MachineRunService runs;
    private final BookingSupport support;
    private final StoreService store;
    private final NotificationService notifications;
    private final OrderEventLog events;
    private final AuditService audit;
    private final RealtimePublisher realtime;
    private final VoucherService vouchers;
    private final DrumCheckService drumChecks;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    // ==================================================================================
    // View
    // ==================================================================================

    /**
     * Đơn có thể là chủ đồ: lượt đã chạy xong trên máy, mới nhất trước. Lượt đã có đồ bỏ quên ghi nhận ở máy này (sau khi
     * lượt xong) thì không gợi ý lại: đồ của lượt đó đã được lấy ra, dù đang giữ, đã trả hay đã thanh lý.
     */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Candidate {
        private final UUID orderId;
        private final String orderCode;
        private final Order.Service service;
        private final OrderLeg.Status legStatus;
        private final Instant finishedAt;
        private final String customerName;
        private final String phoneLast4;

        public Candidate(UUID orderId, String orderCode, Order.Service service, OrderLeg.Status legStatus, Instant finishedAt, String customerName, String phoneLast4) {
            this.orderId = orderId;
            this.orderCode = orderCode;
            this.service = service;
            this.legStatus = legStatus;
            this.finishedAt = finishedAt;
            this.customerName = customerName;
            this.phoneLast4 = phoneLast4;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class StaffView {
        private final UUID id;
        private final FoundItem.Status status;
        private final String description;
        private final /** Có vật dụng cá nhân: cất riêng. */
                            boolean valuables;
        private final String storageLocation;
        private final UUID machineId;
        private final String machineCode;
        private final UUID orderId;
        private final String orderCode;
        private final String customerName;
        private final String phoneLast4;
        private final Instant foundAt;
        private final String foundByName;
        private final Instant disposeAfter;
        private final boolean disposeDue;
        private final int noticeCount;
        private final Instant lastNoticeAt;
        private final Instant returnedAt;
        private final String returnedByName;
        private final Instant disposedAt;
        private final FoundItem.DisposalMethod disposalMethod;
        private final String note;

        public StaffView(UUID id, FoundItem.Status status, String description, /** Có vật dụng cá nhân: cất riêng. */
                            boolean valuables, String storageLocation, UUID machineId, String machineCode, UUID orderId, String orderCode, String customerName, String phoneLast4, Instant foundAt, String foundByName, Instant disposeAfter, boolean disposeDue, int noticeCount, Instant lastNoticeAt, Instant returnedAt, String returnedByName, Instant disposedAt, FoundItem.DisposalMethod disposalMethod, String note) {
            this.id = id;
            this.status = status;
            this.description = description;
            this.valuables = valuables;
            this.storageLocation = storageLocation;
            this.machineId = machineId;
            this.machineCode = machineCode;
            this.orderId = orderId;
            this.orderCode = orderCode;
            this.customerName = customerName;
            this.phoneLast4 = phoneLast4;
            this.foundAt = foundAt;
            this.foundByName = foundByName;
            this.disposeAfter = disposeAfter;
            this.disposeDue = disposeDue;
            this.noticeCount = noticeCount;
            this.lastNoticeAt = lastNoticeAt;
            this.returnedAt = returnedAt;
            this.returnedByName = returnedByName;
            this.disposedAt = disposedAt;
            this.disposalMethod = disposalMethod;
            this.note = note;
        }
    }

    /** Cho khách (app, kiosk, trang theo dõi đơn): không lộ chỗ cất, không lộ nhân viên. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class CustomerView {
        private final UUID id;
        private final FoundItem.Status status;
        private final String description;
        private final String machineCode;
        private final Instant foundAt;
        private final Instant disposeAfter;
        private final Instant returnedAt;

        public CustomerView(UUID id, FoundItem.Status status, String description, String machineCode, Instant foundAt, Instant disposeAfter, Instant returnedAt) {
            this.id = id;
            this.status = status;
            this.description = description;
            this.machineCode = machineCode;
            this.foundAt = foundAt;
            this.disposeAfter = disposeAfter;
            this.returnedAt = returnedAt;
        }
    }

    /** Một loại đồ nhân viên chọn nhanh và số lượng. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ItemCount {
        @NotNull
        private final FoundItem.Category category;
        @Min(1)
        @Max(99)
        private final int quantity;

        public ItemCount(FoundItem.Category category, int quantity) {
            this.category = category;
            this.quantity = quantity;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Summary {
        private final long stored;
        private final long disposeDue;

        public Summary(long stored, long disposeDue) {
            this.stored = stored;
            this.disposeDue = disposeDue;
        }
    }

    @Transactional(readOnly = true)
    public List<Candidate> candidates(UUID machineId) {
        machines.findById(machineId).orElseThrow(() -> BusinessException.notFound("máy"));
        List<Object[]> rows = jdbc.query("""
                select o.id, l.status, l.finished_at from order_legs l join orders o on o.id = l.order_id
                where l.machine_id = ? and l.finished_at is not null and l.finished_at > ? and o.service <> 'LAUNDRY'
                  and not exists (select 1 from found_items f where f.order_id = l.order_id
                                  and f.machine_id = l.machine_id and f.found_at >= l.finished_at)
                order by l.finished_at desc limit 5
                """, (rs, i) -> new Object[]{rs.getObject(1, UUID.class), rs.getString(2),
                rs.getTimestamp(3).toInstant()}, machineId, Timestamp.from(clock.instant().minus(CANDIDATE_WINDOW)));
        Map<UUID, Order> byId = orders.findAllById(rows.stream().map(r -> (UUID) r[0]).distinct().toList()).stream()
                .collect(Collectors.toMap(Order::getId, Function.identity()));
        Map<UUID, User> people = customers(byId.values());
        return rows.stream().filter(r -> byId.containsKey((UUID) r[0])).map(r -> {
            Order o = byId.get((UUID) r[0]);
            return new Candidate(o.getId(), o.getCode(), o.getService(), OrderLeg.Status.valueOf((String) r[1]),
                    (Instant) r[2], name(o, people), last4(o, people));
        }).toList();
    }

    @Transactional(readOnly = true)
    public PageResponse<StaffView> list(Collection<FoundItem.Status> statuses, int page, int size) {
        var result = items.findByStatusInOrderByFoundAtDesc(statuses,
                PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100)));
        List<StaffView> views = staffViews(result.getContent());
        Map<UUID, StaffView> byId = views.stream().collect(Collectors.toMap(StaffView::getId, Function.identity()));
        return PageResponse.of(result, f -> byId.get(f.getId()));
    }

    @Transactional(readOnly = true)
    public Summary summary() {
        Instant now = clock.instant();
        List<FoundItem> stored = items.findByStatus(FoundItem.Status.STORED);
        return new Summary(stored.size(), stored.stream().filter(f -> !f.getDisposeAfter().isAfter(now)).count());
    }

    @Transactional(readOnly = true)
    public List<CustomerView> ofOrder(UUID orderId) {
        List<FoundItem> list = items.findByOrderIdOrderByFoundAt(orderId).stream()
                .filter(f -> f.getStatus() != FoundItem.Status.DISPOSED).toList();
        if (list.isEmpty()) return List.of();
        Map<UUID, String> codes = machineCodes(list);
        return list.stream().map(f -> new CustomerView(f.getId(), f.getStatus(), f.getDescription(),
                codes.get(f.getMachineId()), f.getFoundAt(), f.getDisposeAfter(), f.getReturnedAt())).toList();
    }

    /**
     * Mô tả từ các loại đồ đã chọn (theo thứ tự cố định, gộp loại trùng) và ghi chú, vd. "Quần áo (1), Khăn (2) — áo
     * khoác xanh". Phải có ít nhất một loại hoặc ghi chú.
     */
    static String describe(List<ItemCount> items, String note) {
        Map<FoundItem.Category, Integer> counts = new java.util.EnumMap<>(FoundItem.Category.class);
        if (items != null) for (ItemCount i : items) counts.merge(i.getCategory(), i.getQuantity(), Integer::sum);
        String picked = counts.entrySet().stream().map(e -> e.getKey().label + " (" + e.getValue() + ")")
                .collect(Collectors.joining(", "));
        String extra = note == null ? "" : note.strip();
        if (picked.isEmpty() && extra.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Chọn loại đồ hoặc ghi chú đồ để quên");
        }
        return picked.isEmpty() ? extra : extra.isEmpty() ? picked : picked + " — " + extra;
    }

    // ==================================================================================
    // Thao tác của nhân viên
    // ==================================================================================

    /**
     * Nhân viên đã lấy đồ bỏ quên ra khỏi máy và cất kệ. {@code orderId}: đơn của chủ đồ (thường là lượt vừa xong trên máy,
     * xem {@link #candidates}); null khi không xác định được.
     */
    @Transactional
    public StaffView record(UUID machineId, UUID orderId, List<ItemCount> picked, String note, String rawLocation) {
        String description = describe(picked, note);
        support.lockSchedule();
        Machine m = machines.findById(machineId).orElseThrow(() -> BusinessException.notFound("máy"));
        Order o = null;
        if (orderId != null) {
            o = orders.lock(orderId).orElseThrow(() -> BusinessException.notFound("đơn"));
            if (legs.findByOrderIdOrderByLegNo(o.getId()).stream().noneMatch(l -> machineId.equals(l.getMachineId()))) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                        "Đơn " + o.getCode() + " không dùng máy " + m.getCode());
            }
        }
        Instant now = clock.instant();
        StoreSettings s = store.settings();
        FoundItem f = new FoundItem();
        f.setMachineId(machineId);
        f.setOrderId(orderId);
        f.setDescription(description);
        f.setValuables(picked != null && picked.stream().anyMatch(i -> i.getCategory() == FoundItem.Category.PERSONAL));
        f.setStorageLocation(blankToNull(rawLocation));
        f.setFoundAt(now);
        f.setFoundBy(Actor.userId());
        // Không tính phí giữ đồ: giữ miễn phí tới hạn thanh lý.
        f.setDisposeAfter(now.plus(Duration.ofDays(s.getLostItemDisposeDays())));
        f.setFreeUntil(f.getDisposeAfter());
        items.saveAndFlush(f);

        if (o != null) {
            // Khách chưa bấm "Đã lấy hết đồ" mà đồ đã được cất: kết thúc phần lấy đồ, máy nhường ngay cho khách sau.
            List<OrderLeg> unloading = legs.findByOrderIdOrderByLegNo(o.getId()).stream()
                    .filter(l -> machineId.equals(l.getMachineId()) && l.getStatus() == OrderLeg.Status.AWAITING_UNLOAD)
                    .toList();
            if (!unloading.isEmpty()) notifications.cancelUnloadReminders(o.getId());
            for (OrderLeg leg : unloading) runs.completeUnload(leg.getId());
            events.record(o.getId(), "FOUND_ITEM_STORED", o.getStatus(), o.getStatus(),
                    Map.of("machine", m.getCode(), "foundItemId", f.getId().toString()));
            notice(f, o, m.getCode(), s, true);
            // Khách đã xác nhận ở kiosk "lồng sạch" mà vẫn còn đồ: mã thưởng chưa dùng bị thu hồi.
            vouchers.revokeForFoundItem(o, m.getCode());
            realtime.orderChanged(o.getId(), "FOUND_ITEM");
        }
        // Hết giờ lấy đồ, máy đang chờ nhân viên xem lồng: nhân viên vừa lấy đồ ra, lồng đã xem, máy nhả cho khách sau.
        drumChecks.resolvedByFoundItem(machineId);
        audit.user("FOUND_ITEM_STORED", "found_item", f.getId().toString(),
                "Cất đồ bỏ quên ở máy " + m.getCode() + (o == null ? " (chưa rõ chủ)" : " của đơn " + o.getCode()), null,
                Map.of("machine", m.getCode(), "description", f.getDescription(), "valuables", f.isValuables()));
        realtime.machineChanged(machineId, "FOUND_ITEM");
        return staffViews(List.of(f)).get(0);
    }

    /** Khách tới nhận (nhân viên đã đối chiếu mã đơn / QR): trả đồ. Không tính phí giữ đồ. */
    @Transactional
    public StaffView giveBack(UUID id, String rawNote) {
        FoundItem f = stored(id);
        Instant now = clock.instant();
        f.setStatus(FoundItem.Status.RETURNED);
        f.setReturnedAt(now);
        f.setReturnedBy(Actor.userId());
        f.setNote(blankToNull(rawNote));
        items.saveAndFlush(f);
        if (f.getOrderId() != null) {
            orders.findById(f.getOrderId()).ifPresent(o -> events.record(o.getId(), "FOUND_ITEM_RETURNED",
                    o.getStatus(), o.getStatus(), Map.of("foundItemId", f.getId().toString())));
            realtime.orderChanged(f.getOrderId(), "FOUND_ITEM");
        }
        audit.user("FOUND_ITEM_RETURNED", "found_item", id.toString(),
                f.getNote() == null ? "Trả đồ bỏ quên cho khách" : f.getNote(), Map.of("status", "STORED"),
                Map.of("status", "RETURNED"));
        return staffViews(List.of(f)).get(0);
    }

    /** Quá hạn giữ mà không ai nhận: nhân viên thanh lý. */
    @Transactional
    public StaffView dispose(UUID id, FoundItem.DisposalMethod method, String rawNote) {
        FoundItem f = stored(id);
        Instant now = clock.instant();
        if (f.getDisposeAfter().isAfter(now)) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Chưa tới hạn thanh lý ("
                    + DateTimeFormatter.ofPattern("HH:mm dd/MM").withZone(store.settings().zone())
                    .format(f.getDisposeAfter()) + ")");
        }
        f.setStatus(FoundItem.Status.DISPOSED);
        f.setDisposedAt(now);
        f.setDisposalMethod(method);
        f.setNote(blankToNull(rawNote));
        items.saveAndFlush(f);
        if (f.getOrderId() != null) realtime.orderChanged(f.getOrderId(), "FOUND_ITEM");
        audit.user("FOUND_ITEM_DISPOSED", "found_item", id.toString(),
                f.getNote() == null ? "Thanh lý đồ bỏ quên quá hạn" : f.getNote(), Map.of("status", "STORED"),
                Map.of("status", "DISPOSED", "method", method.name()));
        return staffViews(List.of(f)).get(0);
    }

    // ==================================================================================
    // Nhắc khách trước hạn thanh lý
    // ==================================================================================

    /**
     * Đồ đang giữ cần nhắc: sau lần báo đầu còn {@code lost_item_notice_count} lần nhắc, chia đều trong thời gian giữ
     * (14 ngày, 2 lần: khoảng ngày 5 và ngày 10).
     */
    public List<UUID> remindersDue(Instant now) {
        int extra = store.settings().getLostItemNoticeCount();
        if (extra <= 0) return List.of();
        return items.findByStatus(FoundItem.Status.STORED).stream()
                .filter(f -> f.getOrderId() != null && f.getNoticeCount() >= 1 && f.getNoticeCount() <= extra)
                .filter(f -> !now.isBefore(nextReminderAt(f, extra)))
                .map(FoundItem::getId).toList();
    }

    @Transactional
    public void remind(UUID id) {
        FoundItem f = items.lock(id).orElse(null);
        if (f == null || f.getStatus() != FoundItem.Status.STORED || f.getOrderId() == null) return;
        StoreSettings s = store.settings();
        int extra = s.getLostItemNoticeCount();
        if (f.getNoticeCount() < 1 || f.getNoticeCount() > extra || clock.instant().isBefore(nextReminderAt(f, extra))) {
            return;
        }
        Order o = orders.findById(f.getOrderId()).orElse(null);
        if (o == null) return;
        String code = machines.findById(f.getMachineId()).map(Machine::getCode).orElse("?");
        notice(f, o, code, s, false);
        items.saveAndFlush(f);
    }

    /** Lần nhắc tiếp theo: lần thứ k (sau lần báo đầu) ở mốc k/(extra+1) của thời gian giữ. */
    static Instant nextReminderAt(FoundItem f, int extra) {
        long span = Duration.between(f.getFoundAt(), f.getDisposeAfter()).toSeconds();
        return f.getFoundAt().plusSeconds(span * f.getNoticeCount() / (extra + 1));
    }

    private void notice(FoundItem f, Order o, String machineCode, StoreSettings s, boolean first) {
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("HH:mm dd/MM").withZone(s.zone());
        StringBuilder body = new StringBuilder();
        if (first) {
            body.append("Nhân viên đã lấy đồ bạn để quên ở máy ").append(machineCode).append(" ra cất giữ (")
                    .append(f.getDescription()).append("). ");
        } else {
            body.append("Cửa hàng vẫn đang giữ đồ bạn để quên ở máy ").append(machineCode).append(". ");
        }
        body.append("Đến cửa hàng gặp nhân viên, đưa mã đơn ").append(o.getCode()).append(" để nhận lại trước ")
                .append(fmt.format(f.getDisposeAfter())).append("; quá hạn cửa hàng sẽ thanh lý.");
        int n = f.getNoticeCount() + 1;
        notifications.enqueue(Notification.Type.FOUND_ITEM_NOTICE, o.getId(), o.getCustomerId(), o.getGuestPhone(),
                first ? "Đồ bỏ quên của bạn đang được giữ" : "Nhắc nhận đồ bỏ quên", body.toString(), null,
                "found:" + f.getId() + ":" + n);
        f.setNoticeCount(n);
        f.setLastNoticeAt(clock.instant());
    }

    // ==================================================================================

    private FoundItem stored(UUID id) {
        FoundItem f = items.lock(id).orElseThrow(() -> BusinessException.notFound("đồ bỏ quên"));
        if (f.getStatus() != FoundItem.Status.STORED) {
            throw new BusinessException(ErrorCode.ORDER_STATE, f.getStatus() == FoundItem.Status.RETURNED
                    ? "Đồ này đã được trả cho khách" : "Đồ này đã được thanh lý");
        }
        return f;
    }

    private List<StaffView> staffViews(List<FoundItem> list) {
        if (list.isEmpty()) return List.of();
        Map<UUID, String> codes = machineCodes(list);
        Map<UUID, Order> byId = orders.findAllById(list.stream().map(FoundItem::getOrderId).filter(Objects::nonNull)
                .distinct().toList()).stream().collect(Collectors.toMap(Order::getId, Function.identity()));
        Map<UUID, User> people = customers(byId.values());
        Map<UUID, String> staff = users.findAllById(list.stream()
                        .flatMap(f -> java.util.stream.Stream.of(f.getFoundBy(), f.getReturnedBy()))
                        .filter(Objects::nonNull).distinct().toList()).stream()
                .collect(Collectors.toMap(User::getId, u -> Objects.requireNonNullElse(u.getFullName(), "")));
        Instant now = clock.instant();
        return list.stream().map(f -> {
            Order o = f.getOrderId() == null ? null : byId.get(f.getOrderId());
            return new StaffView(f.getId(), f.getStatus(), f.getDescription(), f.isValuables(), f.getStorageLocation(),
                    f.getMachineId(), codes.get(f.getMachineId()), f.getOrderId(), o == null ? null : o.getCode(),
                    o == null ? null : name(o, people), o == null ? null : last4(o, people), f.getFoundAt(),
                    staff.get(f.getFoundBy()), f.getDisposeAfter(),
                    f.getStatus() == FoundItem.Status.STORED && !f.getDisposeAfter().isAfter(now), f.getNoticeCount(),
                    f.getLastNoticeAt(), f.getReturnedAt(), staff.get(f.getReturnedBy()),
                    f.getDisposedAt(), f.getDisposalMethod(), f.getNote());
        }).toList();
    }

    private Map<UUID, String> machineCodes(List<FoundItem> list) {
        return machines.findAllById(list.stream().map(FoundItem::getMachineId).filter(Objects::nonNull).distinct()
                .toList()).stream().collect(Collectors.toMap(Machine::getId, Machine::getCode));
    }

    private Map<UUID, User> customers(Collection<Order> list) {
        List<UUID> ids = list.stream().map(Order::getCustomerId).filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) return Map.of();
        Map<UUID, User> out = new HashMap<>();
        users.findAllById(ids).forEach(u -> out.put(u.getId(), u));
        return out;
    }

    private static String name(Order o, Map<UUID, User> people) {
        User u = o.getCustomerId() == null ? null : people.get(o.getCustomerId());
        return u != null ? u.getFullName() : "Khách vãng lai";
    }

    private static String last4(Order o, Map<UUID, User> people) {
        User u = o.getCustomerId() == null ? null : people.get(o.getCustomerId());
        String phone = u != null ? u.getPhone() : o.getGuestPhone();
        return phone == null ? null : Phones.lastFour(phone);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    // ==================================================================================
    // API nhân viên
    // ==================================================================================

    /** Ít nhất một loại đồ ({@code items}) hoặc ghi chú ({@code note}). */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class RecordBody {
        @NotNull
        private final UUID machineId;
        private final UUID orderId;
        @Size(max = 10)
        private final List<@Valid ItemCount> items;
        @Size(max = 300)
        private final String note;
        @Size(max = 120)
        private final String storageLocation;

        public RecordBody(UUID machineId, UUID orderId, List<@Valid ItemCount> items, String note, String storageLocation) {
            this.machineId = machineId;
            this.orderId = orderId;
            this.items = items;
            this.note = note;
            this.storageLocation = storageLocation;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ReturnBody {
        @Size(max = 500)
        private final String note;

        public ReturnBody(String note) {
            this.note = note;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class DisposeBody {
        @NotNull
        private final FoundItem.DisposalMethod method;
        @Size(max = 500)
        private final String note;

        public DisposeBody(FoundItem.DisposalMethod method, String note) {
            this.method = method;
            this.note = note;
        }
    }

    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Nhân viên · Đồ bỏ quên")
    public static class Controller {
        private final FoundItemService service;

        @GetMapping("/api/staff/found-items")
        @Operation(summary = "Đồ bỏ quên theo trạng thái (mặc định: đang giữ), mới nhất trước")
        public PageResponse<StaffView> list(@RequestParam(required = false) List<FoundItem.Status> status,
                                            @RequestParam(defaultValue = "0") int page,
                                            @RequestParam(defaultValue = "50") int size) {
            return service.list(status == null || status.isEmpty() ? List.of(FoundItem.Status.STORED) : status, page, size);
        }

        @GetMapping("/api/staff/found-items/summary")
        @Operation(summary = "Số món đang giữ và số món đã tới hạn thanh lý")
        public Summary summary() {
            return service.summary();
        }

        @GetMapping("/api/staff/found-items/candidates")
        @Operation(summary = "Đơn có thể là chủ đồ: các lượt đã chạy xong trên máy trong 48 giờ, mới nhất trước")
        public List<Candidate> candidates(@RequestParam UUID machineId) {
            return service.candidates(machineId);
        }

        @PostMapping("/api/staff/found-items")
        @ResponseStatus(HttpStatus.CREATED)
        @Operation(summary = "Đã lấy đồ bỏ quên ra khỏi máy và cất kệ: báo khách của đơn; đơn còn trong giờ lấy đồ thì kết"
                + " thúc luôn để máy nhận khách sau")
        public StaffView record(@Valid @RequestBody RecordBody body) {
            return service.record(body.getMachineId(), body.getOrderId(), body.getItems(), body.getNote(), body.getStorageLocation());
        }

        @PostMapping("/api/staff/found-items/{id}/return")
        @Operation(summary = "Đã trả đồ cho khách (đã đối chiếu mã đơn / QR)")
        public StaffView giveBack(@PathVariable UUID id, @Valid @RequestBody(required = false) ReturnBody body) {
            return service.giveBack(id, body == null ? null : body.getNote());
        }

        @PostMapping("/api/staff/found-items/{id}/dispose")
        @Operation(summary = "Thanh lý đồ quá hạn giữ")
        public StaffView dispose(@PathVariable UUID id, @Valid @RequestBody DisposeBody body) {
            return service.dispose(id, body.getMethod(), body.getNote());
        }
    }

    /** Nhắc khách nhận đồ trước hạn thanh lý. */
    @Component
    @ConditionalOnProperty(prefix = "app.jobs", name = "enabled", havingValue = "true", matchIfMissing = true)
    @RequiredArgsConstructor
    @Slf4j
    public static class Jobs {
        private final FoundItemService service;
        private final Clock clock;

        @Scheduled(fixedDelay = 600_000, initialDelay = 60_000)
        public void remind() {
            for (UUID id : service.remindersDue(clock.instant())) {
                try {
                    service.remind(id);
                } catch (RuntimeException e) {
                    log.warn("[JOB found-item] {} failed: {}", id, e.getMessage());
                }
            }
        }
    }
}
