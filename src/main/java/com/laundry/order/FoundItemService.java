package com.laundry.order;

import com.laundry.assisted.LaundryService;
import com.laundry.assisted.LockerAssignment;
import com.laundry.audit.AuditService;
import com.laundry.common.PageResponse;
import com.laundry.common.Phones;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceCommand;
import com.laundry.device.link.DeviceNotConnectedException;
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
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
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
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * Đồ bỏ quên trong lồng giặt / sấy, làm như tiệm tự phục vụ có nhân viên trực: máy chạy xong là dùng được ngay, không khóa
 * vì lồng còn đồ. Khách sau thấy lồng còn đồ thì gọi nhân viên; chỉ nhân viên được đụng vào đồ:
 * <ol>
 *   <li>Nhân viên lấy đồ ra, bỏ túi dán mã đơn, cất kệ hoặc ngăn tủ rồi ghi nhận ({@link #record}): gắn với đơn dùng máy gần
 *       nhất (nhân viên chọn lại được), khách được báo; đơn đó còn trong giờ lấy đồ thì kết thúc luôn, máy nhường cho khách
 *       sau.</li>
 *   <li>Đồ ở kệ: khách quay lại, đưa mã đơn / QR; nhân viên trả đồ ({@link #giveBack}). Đồ ở ngăn tủ ({@link FoundItemLocker}):
 *       khách tự mở ngăn ở kiosk ({@link #openForCustomer}) rồi xác nhận đã lấy ({@link #confirmTaken}).</li>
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
    private final FoundItemLocker locker;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    // ==================================================================================
    // View
    // ==================================================================================

    /**
     * Đơn có thể là chủ đồ: lượt đã chạy xong trên máy, mới nhất trước. Lượt đã có đồ ghi nhận vẫn được gợi ý (thêm món thứ
     * hai, UAT ST1-14) kèm số món; lượt khách còn trong giờ lấy đồ có {@code pickupEndsAt} và chưa ghi nhận được (UAT A3a).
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
        /** Khách còn giờ lấy đồ tới lúc này: chưa ghi nhận đồ cho đơn được. Null = đã hết giờ hoặc khách đã check-out. */
        private final Instant pickupEndsAt;
        /** Số lần đã ghi nhận đồ của lượt này ở máy này. */
        private final int foundItems;

        public Candidate(UUID orderId, String orderCode, Order.Service service, OrderLeg.Status legStatus, Instant finishedAt, String customerName, String phoneLast4, Instant pickupEndsAt, int foundItems) {
            this.pickupEndsAt = pickupEndsAt;
            this.foundItems = foundItems;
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
        /** Số của khách vãng lai để nhân viên gọi báo (không có tài khoản nên không nhận được thông báo); chỉ khi đang giữ. */
        private final String guestPhone;
        private final Instant calledAt;
        private final String calledByName;
        /** Khách tự lấy ở ngăn tủ, không qua nhân viên. */
        private final boolean selfPickedUp;
        /** Ngăn tủ đang giữ món này; null khi ở kệ hoặc đã xử lý xong. */
        private final FoundItemLocker.LockerView locker;

        public StaffView(UUID id, FoundItem.Status status, String description, /** Có vật dụng cá nhân: cất riêng. */
                            boolean valuables, String storageLocation, UUID machineId, String machineCode, UUID orderId, String orderCode, String customerName, String phoneLast4, Instant foundAt, String foundByName, Instant disposeAfter, boolean disposeDue, int noticeCount, Instant lastNoticeAt, Instant returnedAt, String returnedByName, Instant disposedAt, FoundItem.DisposalMethod disposalMethod, String note,
                         String guestPhone, Instant calledAt, String calledByName, boolean selfPickedUp,
                         FoundItemLocker.LockerView locker) {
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
            this.guestPhone = guestPhone;
            this.calledAt = calledAt;
            this.calledByName = calledByName;
            this.selfPickedUp = selfPickedUp;
            this.locker = locker;
        }
    }

    /** Cho khách (app, kiosk, trang theo dõi đơn): không lộ chỗ cất ở kệ, không lộ nhân viên. */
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
        /** Ngăn tủ khách tự mở ở kiosk để lấy ("L-02-1"); null khi phải gặp nhân viên. */
        private final String compartment;

        public CustomerView(UUID id, FoundItem.Status status, String description, String machineCode, Instant foundAt, Instant disposeAfter, Instant returnedAt,
                            String compartment) {
            this.compartment = compartment;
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
        /** Số món trong tủ nhân viên phải ra xem ({@link FoundItemLocker.Attention}). */
        private final long lockerAttention;

        public Summary(long stored, long disposeDue, long lockerAttention) {
            this.stored = stored;
            this.disposeDue = disposeDue;
            this.lockerAttention = lockerAttention;
        }
    }

    /** Nối ghi chú mới (trả đồ, thanh lý) sau ghi chú cũ thay vì ghi đè; cột note tối đa 500 ký tự, giữ phần mới nhất. */
    static String appendNote(String before, String raw) {
        String add = raw == null ? null : raw.strip();
        if (add == null || add.isEmpty()) return before;
        String joined = before == null || before.isBlank() ? add : before + "\n" + add;
        return joined.length() <= 500 ? joined : joined.substring(joined.length() - 500);
    }

    /** Hết giờ lấy đồ của lượt (giờ xong + số phút lấy đồ của đơn) nếu khách còn trong giờ đó; null khi đã hết hoặc đã check-out. */
    static Instant pickupEndsAt(OrderLeg.Status status, Instant finishedAt, int unloadMinutes, Instant now) {
        if (status != OrderLeg.Status.AWAITING_UNLOAD || finishedAt == null) return null;
        Instant ends = finishedAt.plus(Duration.ofMinutes(unloadMinutes));
        return now.isBefore(ends) ? ends : null;
    }

    @Transactional(readOnly = true)
    public List<Candidate> candidates(UUID machineId) {
        Optional<Machine> machine = machines.findById(machineId);
        if (!machine.isPresent()) {
            throw BusinessException.notFound("máy");
        }
        String sql = "select o.id, l.status, l.finished_at,\n"
                + "  (select count(*) from found_items f where f.order_id = l.order_id\n"
                + "     and f.machine_id = l.machine_id and f.found_at >= l.finished_at)\n"
                + "from order_legs l join orders o on o.id = l.order_id\n"
                + "where l.machine_id = ? and l.finished_at is not null and l.finished_at > ? and o.service <> 'LAUNDRY'\n"
                + "order by l.finished_at desc limit 5\n";
        RowMapper<Object[]> rowMapper = new RowMapper<Object[]>() {
            @Override
            public Object[] mapRow(ResultSet rs, int rowNum) throws SQLException {
                return new Object[]{rs.getObject(1, UUID.class), rs.getString(2), rs.getTimestamp(3).toInstant(), rs.getInt(4)};
            }
        };
        Instant now = clock.instant();
        List<Object[]> rows = jdbc.query(sql, rowMapper, machineId,
                Timestamp.from(clock.instant().minus(CANDIDATE_WINDOW)));
        // Các đơn của những lượt vừa xong (không trùng, giữ thứ tự)
        Set<UUID> orderIds = new LinkedHashSet<>();
        for (Object[] r : rows) {
            orderIds.add((UUID) r[0]);
        }
        Map<UUID, Order> byId = new HashMap<>();
        for (Order o : orders.findAllById(new ArrayList<>(orderIds))) {
            byId.put(o.getId(), o);
        }
        Map<UUID, User> people = customers(byId.values());
        List<Candidate> out = new ArrayList<>();
        for (Object[] r : rows) {
            if (!byId.containsKey((UUID) r[0])) {
                continue;
            }
            Order o = byId.get((UUID) r[0]);
            OrderLeg.Status legStatus = OrderLeg.Status.valueOf((String) r[1]);
            Instant pickupEnds = pickupEndsAt(legStatus, (Instant) r[2], support.policy(o).getUnloadMinutes(), now);
            out.add(new Candidate(o.getId(), o.getCode(), o.getService(), legStatus,
                    (Instant) r[2], name(o, people), last4(o, people), pickupEnds, (Integer) r[3]));
        }
        return out;
    }

    @Transactional(readOnly = true)
    public PageResponse<StaffView> list(Collection<FoundItem.Status> statuses, int page, int size) {
        Page<FoundItem> result = items.findByStatusInOrderByFoundAtDesc(statuses,
                PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100)));
        List<StaffView> views = staffViews(result.getContent());
        final Map<UUID, StaffView> byId = new HashMap<>();
        for (StaffView v : views) {
            byId.put(v.getId(), v);
        }
        return PageResponse.of(result, new Function<FoundItem, StaffView>() {
            @Override
            public StaffView apply(FoundItem f) {
                return byId.get(f.getId());
            }
        });
    }

    @Transactional(readOnly = true)
    public Summary summary() {
        Instant now = clock.instant();
        List<FoundItem> stored = items.findByStatus(FoundItem.Status.STORED);
        long disposeDue = 0;
        long lockerAttention = 0;
        for (FoundItem f : stored) {
            LockerAssignment a = locker.holding(f);
            if (a != null && FoundItemLocker.attention(f, a, now) != null) {
                lockerAttention++;
            }
            if (!f.getDisposeAfter().isAfter(now)) {
                disposeDue++;
            }
        }
        return new Summary(stored.size(), disposeDue, lockerAttention);
    }

    @Transactional(readOnly = true)
    public List<CustomerView> ofOrder(UUID orderId) {
        List<FoundItem> list = new ArrayList<>();
        for (FoundItem f : items.findByOrderIdOrderByFoundAt(orderId)) {
            if (f.getStatus() != FoundItem.Status.DISPOSED) {
                list.add(f);
            }
        }
        if (list.isEmpty()) return List.of();
        Map<UUID, String> codes = machineCodes(list);
        List<CustomerView> out = new ArrayList<>();
        for (FoundItem f : list) {
            out.add(new CustomerView(f.getId(), f.getStatus(), f.getDescription(),
                    codes.get(f.getMachineId()), f.getFoundAt(), f.getDisposeAfter(), f.getReturnedAt(),
                    locker.readyCompartment(f)));
        }
        return out;
    }

    /**
     * Mô tả từ các loại đồ đã chọn (theo thứ tự cố định, gộp loại trùng) và ghi chú, vd. "Quần áo (1), Khăn (2) — áo
     * khoác xanh". Phải có ít nhất một loại hoặc ghi chú.
     */
    static String describe(List<ItemCount> items, String note) {
        Map<FoundItem.Category, Integer> counts = new java.util.EnumMap<>(FoundItem.Category.class);
        if (items != null) {
            for (ItemCount i : items) {
                // Gộp số lượng của loại trùng
                Integer before = counts.get(i.getCategory());
                int total = before == null ? i.getQuantity() : before + i.getQuantity();
                counts.put(i.getCategory(), total);
            }
        }
        StringBuilder joined = new StringBuilder();
        for (Map.Entry<FoundItem.Category, Integer> e : counts.entrySet()) {
            if (joined.length() > 0) {
                joined.append(", ");
            }
            joined.append(e.getKey().label + " (" + e.getValue() + ")");
        }
        String picked = joined.toString();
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
        return record(machineId, orderId, picked, note, rawLocation, null);
    }

    /**
     * {@code note}: mô tả đồ, khách thấy (ghép sau loại đồ). {@code internalNote}: ghi chú của nhân viên, chỉ trang quản lý thấy
     * (UAT A3b: ghi chú nội bộ từng hiện nguyên văn ở kiosk, web khách và thông báo).
     */
    @Transactional
    public StaffView record(UUID machineId, UUID orderId, List<ItemCount> picked, String note, String rawLocation, String internalNote) {
        return record(machineId, orderId, picked, note, rawLocation, internalNote, false);
    }

    /**
     * {@code useLocker}: giữ một ngăn tủ và mở cho nhân viên bỏ đồ vào. Khách chỉ được báo khi nhân viên bấm "Đã bỏ đồ"
     * ({@link #storedInLocker}). Không cất tủ được thì báo lý do và không ghi gì; ngăn không mở được thì món vẫn được ghi, nhân
     * viên mở lại ({@link #openLocker}) hoặc chuyển ra kệ ({@link #moveToShelf}).
     */
    @Transactional
    public StaffView record(UUID machineId, UUID orderId, List<ItemCount> picked, String note, String rawLocation, String internalNote,
                            boolean useLocker) {
        String description = describe(picked, note);
        support.lockSchedule();
        Optional<Machine> machine = machines.findById(machineId);
        if (!machine.isPresent()) {
            throw BusinessException.notFound("máy");
        }
        Machine m = machine.get();
        Order o = null;
        if (orderId != null) {
            Optional<Order> locked = orders.lock(orderId);
            if (!locked.isPresent()) {
                throw BusinessException.notFound("đơn");
            }
            o = locked.get();
            boolean usedMachine = false;
            for (OrderLeg l : legs.findByOrderIdOrderByLegNo(o.getId())) {
                if (machineId.equals(l.getMachineId())) {
                    usedMachine = true;
                    break;
                }
            }
            if (!usedMachine) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                        "Đơn " + o.getCode() + " không dùng máy " + m.getCode());
            }
            // Khách còn giờ lấy đồ đã hứa: không ghi nhận đồ (sẽ cắt giờ lấy đồ, khách mất check-out), UAT A3a.
            int unloadMinutes = support.policy(o).getUnloadMinutes();
            for (OrderLeg l : legs.findByOrderIdOrderByLegNo(o.getId())) {
                Instant ends = machineId.equals(l.getMachineId())
                        ? pickupEndsAt(l.getStatus(), l.getFinishedAt(), unloadMinutes, clock.instant()) : null;
                if (ends != null) {
                    throw new BusinessException(ErrorCode.ORDER_STATE, "Khách đơn " + o.getCode() + " còn giờ lấy đồ tới "
                            + DateTimeFormatter.ofPattern("HH:mm").withZone(store.settings().zone()).format(ends)
                            + ". Chờ hết giờ hoặc khách check-out rồi ghi nhận.");
                }
            }
        }
        Instant now = clock.instant();
        StoreSettings s = store.settings();
        boolean valuables = false;
        if (picked != null) {
            for (ItemCount i : picked) {
                if (i.getCategory() == FoundItem.Category.PERSONAL) {
                    valuables = true;
                    break;
                }
            }
        }
        if (useLocker) {
            String refusal = locker.refusal(o, machineId, valuables);
            if (refusal != null) throw new BusinessException(ErrorCode.ORDER_STATE, refusal + ". Chọn cất ở kệ.");
        }
        FoundItem f = new FoundItem();
        f.setMachineId(machineId);
        f.setOrderId(orderId);
        f.setDescription(description);
        f.setValuables(valuables);
        f.setStorageLocation(useLocker ? null : blankToNull(rawLocation));
        f.setNote(blankToNull(internalNote));
        f.setFoundAt(now);
        f.setFoundBy(Actor.userId());
        // Không tính phí giữ đồ: giữ miễn phí tới hạn thanh lý.
        f.setDisposeAfter(now.plus(Duration.ofDays(s.getLostItemDisposeDays())));
        f.setFreeUntil(f.getDisposeAfter());
        items.saveAndFlush(f);

        if (o != null) {
            // Khách chưa bấm "Đã lấy hết đồ" mà đồ đã được cất: kết thúc phần lấy đồ, máy nhường ngay cho khách sau.
            List<OrderLeg> unloading = new ArrayList<>();
            for (OrderLeg l : legs.findByOrderIdOrderByLegNo(o.getId())) {
                if (machineId.equals(l.getMachineId()) && l.getStatus() == OrderLeg.Status.AWAITING_UNLOAD) {
                    unloading.add(l);
                }
            }
            if (!unloading.isEmpty()) notifications.cancelUnloadReminders(o.getId());
            for (OrderLeg leg : unloading) runs.completeUnload(leg.getId());
            events.record(o.getId(), "FOUND_ITEM_STORED", o.getStatus(), o.getStatus(),
                    Map.of("machine", m.getCode(), "foundItemId", f.getId().toString()));
            if (!useLocker) notice(f, o, m.getCode(), s, Notice.FIRST);
            // Khách đã xác nhận ở kiosk "lồng sạch" mà vẫn còn đồ: mã thưởng chưa dùng bị thu hồi.
            vouchers.revokeForFoundItem(o, m.getCode());
            realtime.orderChanged(o.getId(), "FOUND_ITEM");
        }
        // Hết giờ lấy đồ, máy đang chờ nhân viên xem lồng: nhân viên vừa lấy đồ ra, lồng đã xem, máy nhả cho khách sau.
        drumChecks.resolvedByFoundItem(machineId);
        audit.user("FOUND_ITEM_STORED", "found_item", f.getId().toString(),
                "Cất đồ bỏ quên ở máy " + m.getCode() + (o == null ? " (chưa rõ chủ)" : " của đơn " + o.getCode()), null,
                Map.of("machine", m.getCode(), "description", f.getDescription(), "valuables", f.isValuables()));
        if (useLocker) {
            LockerAssignment a = locker.assign(f);
            items.saveAndFlush(f);
            try {
                locker.open(a, FoundItemLocker.OPEN_STORE, DeviceCommand.Source.STAFF, null, "Cất đồ bỏ quên của đơn " + o.getCode());
            } catch (DeviceNotConnectedException e) {
                // Tủ vừa rớt mạng: món đã ghi, lastOpenedAt trống để màn hình mời mở lại hoặc cất kệ.
                log.info("[FOUND-ITEM] {} locker went offline before opening: {}", f.getId(), e.getMessage());
            }
        }
        realtime.machineChanged(machineId, "FOUND_ITEM");
        return staffViews(List.of(f)).get(0);
    }

    // ==================================================================================
    // Ngăn tủ
    // ==================================================================================

    /** Cất món này vào tủ được không; không thì vì sao (form ghi nhận hiện lý do cạnh lựa chọn). */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class LockerOption {
        private final boolean available;
        private final String reason;

        public LockerOption(boolean available, String reason) {
            this.available = available;
            this.reason = reason;
        }
    }

    @Transactional(readOnly = true)
    public LockerOption lockerOption(UUID machineId, UUID orderId, boolean valuables) {
        Order o = null;
        if (orderId != null) {
            Optional<Order> found = orders.findById(orderId);
            if (!found.isPresent()) {
                throw BusinessException.notFound("đơn");
            }
            o = found.get();
        }
        String refusal = locker.refusal(o, machineId, valuables);
        return new LockerOption(refusal == null, refusal);
    }

    @Transactional(readOnly = true)
    public StaffView get(UUID id) {
        Optional<FoundItem> found = items.findById(id);
        if (!found.isPresent()) {
            throw BusinessException.notFound("đồ bỏ quên");
        }
        return staffViews(List.of(found.get())).get(0);
    }

    /** Nhân viên mở (lại) ngăn: đang cất thì để bỏ đồ vào, đã cất thì để lấy ra hoặc giúp khách. */
    @Transactional
    public StaffView openLocker(UUID id) {
        FoundItem f = stored(id);
        LockerAssignment a = inLocker(f);
        boolean storing = f.getLockerStoredAt() == null;
        String code = orders.findById(f.getOrderId()).get().getCode();
        locker.open(a, storing ? FoundItemLocker.OPEN_STORE : FoundItemLocker.OPEN_TAKE, DeviceCommand.Source.STAFF, null,
                (storing ? "Cất" : "Lấy") + " đồ bỏ quên của đơn " + code);
        realtime.orderChanged(f.getOrderId(), "FOUND_ITEM");
        return staffViews(List.of(f)).get(0);
    }

    /**
     * Nhân viên xác nhận đồ đang nằm trong ngăn: lần đầu ("Đã bỏ đồ") thì báo khách tới lấy; sau khi khách mở ngăn mà không xác
     * nhận ("Đồ vẫn còn trong ngăn") thì chỉ bỏ dấu cần kiểm tra.
     */
    @Transactional
    public StaffView storedInLocker(UUID id) {
        FoundItem f = stored(id);
        LockerAssignment a = inLocker(f);
        f.setCustomerOpenedAt(null);
        if (f.getLockerStoredAt() == null) {
            if (a.getLastOpenedAt() == null) {
                throw new BusinessException(ErrorCode.ORDER_STATE, "Ngăn chưa mở được. Bấm mở lại ngăn, hoặc cất đồ ở kệ.");
            }
            f.setLockerStoredAt(clock.instant());
            Order o = orders.findById(f.getOrderId()).get();
            String compartment = locker.label(a);
            events.record(o.getId(), "FOUND_ITEM_IN_LOCKER", o.getStatus(), o.getStatus(),
                    Map.of("compartment", compartment, "foundItemId", f.getId().toString()));
            // Quá lâu chưa bấm thì khách đã được báo gặp nhân viên (notifyStoringOverdue): lần này là tin đổi chỗ.
            notice(f, o, machineCode(f), store.settings(), f.getNoticeCount() == 0 ? Notice.FIRST : Notice.MOVED);
            audit.user("FOUND_ITEM_IN_LOCKER", "found_item", id.toString(), "Cất đồ bỏ quên vào ngăn " + compartment, null,
                    Map.of("compartment", compartment));
        }
        items.saveAndFlush(f);
        realtime.orderChanged(f.getOrderId(), "FOUND_ITEM");
        return staffViews(List.of(f)).get(0);
    }

    /** Nhân viên đã lấy đồ ra khỏi ngăn (hoặc không cất tủ được) và để ở kệ: nhả ngăn, báo khách tới gặp nhân viên. */
    @Transactional
    public StaffView moveToShelf(UUID id, String rawLocation) {
        FoundItem f = stored(id);
        LockerAssignment a = inLocker(f);
        String compartment = locker.label(a);
        boolean wasStored = f.getLockerStoredAt() != null;
        locker.release(a);
        f.setLockerStoredAt(null);
        f.setCustomerOpenedAt(null);
        f.setStorageLocation(blankToNull(rawLocation));
        Order o = orders.findById(f.getOrderId()).get();
        events.record(o.getId(), "FOUND_ITEM_ON_SHELF", o.getStatus(), o.getStatus(),
                Map.of("compartment", compartment, "foundItemId", f.getId().toString()));
        // Chưa từng báo: báo lần đầu. Đã báo lấy ở ngăn tủ: báo đổi chỗ. Đã báo gặp nhân viên mà chưa vào tủ: không báo lại.
        if (f.getNoticeCount() == 0) {
            notice(f, o, machineCode(f), store.settings(), Notice.FIRST);
        } else if (wasStored) {
            notice(f, o, machineCode(f), store.settings(), Notice.MOVED);
        }
        items.saveAndFlush(f);
        audit.user("FOUND_ITEM_ON_SHELF", "found_item", id.toString(), "Chuyển đồ bỏ quên từ ngăn " + compartment + " ra kệ", null,
                Map.of("compartment", compartment));
        realtime.orderChanged(o.getId(), "FOUND_ITEM");
        return staffViews(List.of(f)).get(0);
    }

    /** Nhân viên đã gọi báo khách vãng lai. Gọi lại thì ghi lần mới nhất. */
    @Transactional
    public StaffView markCalled(UUID id) {
        FoundItem f = stored(id);
        if (f.getOrderId() == null) throw new BusinessException(ErrorCode.ORDER_STATE, "Đồ chưa rõ chủ, không có số để gọi");
        f.setCalledAt(clock.instant());
        f.setCalledBy(Actor.userId());
        items.saveAndFlush(f);
        Order o = orders.findById(f.getOrderId()).get();
        events.record(o.getId(), "FOUND_ITEM_CUSTOMER_CALLED", o.getStatus(), o.getStatus(), Map.of("foundItemId", id.toString()));
        return staffViews(List.of(f)).get(0);
    }

    /** Kết quả khách bấm "Mở ngăn lấy đồ" ở kiosk, app hoặc web. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class CustomerOpen {
        private final boolean opened;
        private final String compartment;
        private final String message;

        public CustomerOpen(boolean opened, String compartment, String message) {
            this.opened = opened;
            this.compartment = compartment;
            this.message = message;
        }
    }

    /** Khách (đã đối chiếu vé, hoặc mã đơn + 4 số cuối) mở ngăn lấy đồ ở kiosk. Mở lại được tới khi bấm "Đã lấy hết đồ". */
    @Transactional
    public CustomerOpen openForCustomer(UUID kioskId, UUID orderId) {
        FoundItem f = readyForCustomer(orderId);
        return openToTake(f, inLocker(f), kioskId);
    }

    /** Khách đăng nhập mở ngăn trên app / web, không qua kiosk. Nơi gọi đã kiểm đơn là của khách. */
    @Transactional
    public CustomerOpen openByOwner(UUID orderId) {
        FoundItem f = readyForCustomer(orderId);
        LockerAssignment a = inLocker(f);
        LaundryService.requireReopenPause(f.getCustomerOpenedAt(), clock.instant());
        return openToTake(f, a, null);
    }

    /** {@code kioskId} null: khách mở trên app / web; người mở nằm ở lịch sử đơn (LOCKER_OPENED, actor là khách). */
    private CustomerOpen openToTake(FoundItem f, LockerAssignment a, UUID kioskId) {
        UUID orderId = f.getOrderId();
        String compartment = locker.label(a);
        try {
            locker.open(a, FoundItemLocker.OPEN_CUSTOMER,
                    kioskId == null ? DeviceCommand.Source.SYSTEM : DeviceCommand.Source.KIOSK, kioskId, null);
        } catch (DeviceNotConnectedException e) {
            return new CustomerOpen(false, compartment, "Tủ đang mất kết nối, mời gặp nhân viên");
        }
        f.setCustomerOpenedAt(a.getLastOpenedAt());
        items.saveAndFlush(f);
        realtime.orderChanged(orderId, "FOUND_ITEM");
        return new CustomerOpen(true, compartment, "Ngăn " + compartment + " đã mở, mời lấy đồ rồi đóng cửa");
    }

    /** Khách bấm "Đã lấy hết đồ": món đã trả, ngăn nhả cho người khác. */
    @Transactional
    public void confirmTaken(UUID orderId) {
        FoundItem f = readyForCustomer(orderId);
        LockerAssignment a = inLocker(f);
        locker.requireTaken(f, a);
        Instant now = clock.instant();
        String compartment = locker.label(a);
        a.setUsedAt(now);
        locker.release(a);
        f.setStatus(FoundItem.Status.RETURNED);
        f.setReturnedAt(now);
        items.saveAndFlush(f);
        Order o = orders.findById(orderId).get();
        events.record(orderId, "FOUND_ITEM_RETURNED", o.getStatus(), o.getStatus(),
                Map.of("foundItemId", f.getId().toString(), "compartment", compartment, "by", "CUSTOMER"));
        realtime.orderChanged(orderId, "FOUND_ITEM");
    }

    private FoundItem readyForCustomer(UUID orderId) {
        // Chỉ lấy id rồi khóa, để đọc đúng trạng thái sau khi chờ khóa.
        List<UUID> ready = items.readyInLocker(orderId);
        if (ready.isEmpty()) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Đồ của đơn này không ở trong tủ, mời gặp nhân viên");
        }
        return stored(ready.get(0));
    }

    private LockerAssignment inLocker(FoundItem f) {
        LockerAssignment a = locker.holding(f);
        if (a == null) throw new BusinessException(ErrorCode.ORDER_STATE, "Món này không ở trong tủ");
        return a;
    }

    /** Món đang ở ngăn tủ mà nhân viên trả tận tay / thanh lý: nhân viên đã lấy ra, nhả ngăn. */
    private void releaseLocker(FoundItem f) {
        LockerAssignment a = locker.holding(f);
        if (a != null) locker.release(a);
    }

    private String machineCode(FoundItem f) {
        String code = machineCodes(List.of(f)).get(f.getMachineId());
        return code == null ? "?" : code;
    }

    // ==================================================================================
    // Trả đồ, thanh lý
    // ==================================================================================

    /** Khách tới nhận (nhân viên đã đối chiếu mã đơn / QR): trả đồ. Không tính phí giữ đồ. */
    @Transactional
    public StaffView giveBack(UUID id, String rawNote) {
        FoundItem f = stored(id);
        requireReceiver(f, rawNote);
        Instant now = clock.instant();
        f.setStatus(FoundItem.Status.RETURNED);
        f.setReturnedAt(now);
        f.setReturnedBy(Actor.userId());
        f.setNote(appendNote(f.getNote(), rawNote));
        releaseLocker(f);
        items.saveAndFlush(f);
        if (f.getOrderId() != null) {
            Optional<Order> owner = orders.findById(f.getOrderId());
            if (owner.isPresent()) {
                Order o = owner.get();
                events.record(o.getId(), "FOUND_ITEM_RETURNED",
                        o.getStatus(), o.getStatus(), Map.of("foundItemId", f.getId().toString()));
            }
            realtime.orderChanged(f.getOrderId(), "FOUND_ITEM");
        }
        audit.user("FOUND_ITEM_RETURNED", "found_item", id.toString(),
                f.getNote() == null ? "Trả đồ bỏ quên cho khách" : f.getNote(), Map.of("status", "STORED"),
                Map.of("status", "RETURNED"));
        return staffViews(List.of(f)).get(0);
    }

    /**
     * UAT ST1-11: đồ chưa rõ chủ không có đơn để đối chiếu, nên phải ghi người nhận (tên, số điện thoại) vào ghi chú nội bộ để
     * truy lại khi trả nhầm / bị nhận vơ.
     */
    static void requireReceiver(FoundItem f, String rawNote) {
        if (f.getOrderId() == null && (rawNote == null || rawNote.isBlank())) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, RECEIVER_REQUIRED);
        }
    }

    static final String RECEIVER_REQUIRED = "Đồ chưa rõ chủ: ghi tên và số điện thoại người nhận.";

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
        f.setNote(appendNote(f.getNote(), rawNote));
        releaseLocker(f);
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
        List<UUID> due = new ArrayList<>();
        for (FoundItem f : items.findByStatus(FoundItem.Status.STORED)) {
            if (f.getOrderId() == null || f.getNoticeCount() < 1 || f.getNoticeCount() > extra) {
                continue;
            }
            if (now.isBefore(nextReminderAt(f, extra))) {
                continue;
            }
            due.add(f.getId());
        }
        return due;
    }

    @Transactional
    public void remind(UUID id) {
        Optional<FoundItem> locked = items.lock(id);
        FoundItem f = locked.isPresent() ? locked.get() : null;
        if (f == null || f.getStatus() != FoundItem.Status.STORED || f.getOrderId() == null) return;
        StoreSettings s = store.settings();
        int extra = s.getLostItemNoticeCount();
        if (f.getNoticeCount() < 1 || f.getNoticeCount() > extra || clock.instant().isBefore(nextReminderAt(f, extra))) {
            return;
        }
        Optional<Order> owner = orders.findById(f.getOrderId());
        Order o = owner.isPresent() ? owner.get() : null;
        if (o == null) return;
        Optional<Machine> machine = machines.findById(f.getMachineId());
        String code = "?";
        if (machine.isPresent() && machine.get().getCode() != null) {
            code = machine.get().getCode();
        }
        notice(f, o, code, s, Notice.REMINDER);
        items.saveAndFlush(f);
    }

    /** Món đã giữ ngăn quá lâu mà nhân viên chưa bấm "Đã bỏ đồ", khách chưa được báo gì. */
    @Transactional(readOnly = true)
    public List<UUID> storingOverdue(Instant now) {
        List<UUID> due = new ArrayList<>();
        for (FoundItem f : items.findByStatus(FoundItem.Status.STORED)) {
            if (f.getNoticeCount() > 0) continue;
            LockerAssignment a = locker.holding(f);
            if (a != null && FoundItemLocker.attention(f, a, now) == FoundItemLocker.Attention.NOT_STORED) {
                due.add(f.getId());
            }
        }
        return due;
    }

    /** Báo khách gặp nhân viên thay vì im lặng; ngăn vẫn giữ và trang quản lý nhắc nhân viên ra xem. */
    @Transactional
    public void notifyStoringOverdue(UUID id) {
        Optional<FoundItem> locked = items.lock(id);
        if (!locked.isPresent()) return;
        FoundItem f = locked.get();
        if (f.getStatus() != FoundItem.Status.STORED || f.getNoticeCount() > 0) return;
        LockerAssignment a = locker.holding(f);
        if (a == null || FoundItemLocker.attention(f, a, clock.instant()) != FoundItemLocker.Attention.NOT_STORED) return;
        notice(f, orders.findById(f.getOrderId()).get(), machineCode(f), store.settings(), Notice.FIRST);
        items.saveAndFlush(f);
    }

    /** Lần nhắc tiếp theo: lần thứ k (sau lần báo đầu) ở mốc k/(extra+1) của thời gian giữ. */
    static Instant nextReminderAt(FoundItem f, int extra) {
        long span = Duration.between(f.getFoundAt(), f.getDisposeAfter()).toSeconds();
        return f.getFoundAt().plusSeconds(span * f.getNoticeCount() / (extra + 1));
    }

    /** Vì sao báo khách: lần đầu, nhắc trước hạn thanh lý, hay đồ vừa đổi chỗ (kệ ↔ ngăn tủ). */
    enum Notice { FIRST, REMINDER, MOVED }

    /** {@code compartment}: ngăn tủ khách tự mở được; null thì khách gặp nhân viên. */
    static String noticeBody(Notice kind, String machine, String description, String compartment, String code, String until) {
        String lead;
        if (kind == Notice.FIRST) {
            lead = "Nhân viên đã lấy đồ bạn để quên ở máy " + machine + " ra cất giữ (" + description + "). ";
        } else if (kind == Notice.REMINDER) {
            lead = "Cửa hàng vẫn đang giữ đồ bạn để quên ở máy " + machine + ". ";
        } else if (compartment == null) {
            lead = "Đồ bạn để quên ở máy " + machine + " đã chuyển từ ngăn tủ sang chỗ nhân viên giữ. ";
        } else {
            lead = "Đồ bạn để quên ở máy " + machine + " đã được cất vào tủ. ";
        }
        String how;
        if (compartment == null) {
            how = "Đến cửa hàng gặp nhân viên, đưa mã đơn " + code + " để nhận lại trước " + until;
        } else {
            how = "Đồ đang ở ngăn " + compartment + ": đến cửa hàng, mở ngăn ngay trên đơn hoặc tại kiosk (quét vé, hoặc nhập mã đơn " + code
                    + " và 4 số cuối điện thoại), lấy đồ trước " + until;
        }
        return lead + how + "; quá hạn cửa hàng sẽ thanh lý.";
    }

    private void notice(FoundItem f, Order o, String machineCode, StoreSettings s, Notice kind) {
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("HH:mm dd/MM").withZone(s.zone());
        String body = noticeBody(kind, machineCode, f.getDescription(), locker.readyCompartment(f), o.getCode(),
                fmt.format(f.getDisposeAfter()));
        Instant now = clock.instant();
        String title;
        String key;
        if (kind == Notice.MOVED) {
            // Tin đổi chỗ không tính vào số lần nhắc trước hạn thanh lý.
            title = "Đồ bỏ quên của bạn đã đổi chỗ cất";
            key = "found:" + f.getId() + ":moved:" + now.toEpochMilli();
        } else {
            f.setNoticeCount(f.getNoticeCount() + 1);
            title = kind == Notice.FIRST ? "Đồ bỏ quên của bạn đang được giữ" : "Nhắc nhận đồ bỏ quên";
            key = "found:" + f.getId() + ":" + f.getNoticeCount();
        }
        notifications.enqueue(Notification.Type.FOUND_ITEM_NOTICE, o.getId(), o.getCustomerId(), title, body, null, key);
        f.setLastNoticeAt(now);
    }

    // ==================================================================================

    private FoundItem stored(UUID id) {
        Optional<FoundItem> locked = items.lock(id);
        if (!locked.isPresent()) {
            throw BusinessException.notFound("đồ bỏ quên");
        }
        FoundItem f = locked.get();
        if (f.getStatus() != FoundItem.Status.STORED) {
            throw new BusinessException(ErrorCode.ORDER_STATE, f.getStatus() == FoundItem.Status.RETURNED
                    ? "Đồ này đã được trả cho khách" : "Đồ này đã được thanh lý");
        }
        return f;
    }

    private List<StaffView> staffViews(List<FoundItem> list) {
        if (list.isEmpty()) return List.of();
        Map<UUID, String> codes = machineCodes(list);
        // Đơn của các món đồ (không trùng, giữ thứ tự)
        Set<UUID> orderIds = new LinkedHashSet<>();
        for (FoundItem f : list) {
            if (f.getOrderId() != null) {
                orderIds.add(f.getOrderId());
            }
        }
        Map<UUID, Order> byId = new HashMap<>();
        for (Order o : orders.findAllById(new ArrayList<>(orderIds))) {
            byId.put(o.getId(), o);
        }
        Map<UUID, User> people = customers(byId.values());
        // Nhân viên cất đồ / trả đồ (không trùng, giữ thứ tự)
        Set<UUID> staffIds = new LinkedHashSet<>();
        for (FoundItem f : list) {
            if (f.getFoundBy() != null) {
                staffIds.add(f.getFoundBy());
            }
            if (f.getReturnedBy() != null) {
                staffIds.add(f.getReturnedBy());
            }
            if (f.getCalledBy() != null) {
                staffIds.add(f.getCalledBy());
            }
        }
        Map<UUID, String> staff = new HashMap<>();
        for (User u : users.findAllById(new ArrayList<>(staffIds))) {
            staff.put(u.getId(), Objects.requireNonNullElse(u.getFullName(), ""));
        }
        Instant now = clock.instant();
        List<StaffView> out = new ArrayList<>();
        for (FoundItem f : list) {
            Order o = f.getOrderId() == null ? null : byId.get(f.getOrderId());
            out.add(new StaffView(f.getId(), f.getStatus(), f.getDescription(), f.isValuables(), f.getStorageLocation(),
                    f.getMachineId(), codes.get(f.getMachineId()), f.getOrderId(), o == null ? null : o.getCode(),
                    o == null ? null : name(o, people), o == null ? null : last4(o, people), f.getFoundAt(),
                    staff.get(f.getFoundBy()), f.getDisposeAfter(),
                    f.getStatus() == FoundItem.Status.STORED && !f.getDisposeAfter().isAfter(now), f.getNoticeCount(),
                    f.getLastNoticeAt(), f.getReturnedAt(), staff.get(f.getReturnedBy()),
                    f.getDisposedAt(), f.getDisposalMethod(), f.getNote(),
                    f.getStatus() == FoundItem.Status.STORED && o != null && o.getCustomerId() == null ? o.getGuestPhone() : null,
                    f.getCalledAt(), staff.get(f.getCalledBy()),
                    f.getStatus() == FoundItem.Status.RETURNED && f.getReturnedBy() == null, locker.view(f)));
        }
        return out;
    }

    private Map<UUID, String> machineCodes(List<FoundItem> list) {
        // Máy của các món đồ (không trùng, giữ thứ tự)
        Set<UUID> machineIds = new LinkedHashSet<>();
        for (FoundItem f : list) {
            if (f.getMachineId() != null) {
                machineIds.add(f.getMachineId());
            }
        }
        Map<UUID, String> codes = new HashMap<>();
        for (Machine m : machines.findAllById(new ArrayList<>(machineIds))) {
            codes.put(m.getId(), m.getCode());
        }
        return codes;
    }

    private Map<UUID, User> customers(Collection<Order> list) {
        // Khách của các đơn (không trùng, giữ thứ tự)
        Set<UUID> idSet = new LinkedHashSet<>();
        for (Order o : list) {
            if (o.getCustomerId() != null) {
                idSet.add(o.getCustomerId());
            }
        }
        List<UUID> ids = new ArrayList<>(idSet);
        if (ids.isEmpty()) return Map.of();
        Map<UUID, User> out = new HashMap<>();
        for (User u : users.findAllById(ids)) {
            out.put(u.getId(), u);
        }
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
        /** Ghi chú nội bộ của nhân viên, khách không thấy (UAT A3b). */
        @Size(max = 300)
        private final String internalNote;
        /** Cất vào ngăn tủ thay vì kệ; bỏ trống = kệ (client cũ). */
        private final Boolean useLocker;

        public RecordBody(UUID machineId, UUID orderId, List<@Valid ItemCount> items, String note, String storageLocation, String internalNote,
                          Boolean useLocker) {
            this.useLocker = useLocker;
            this.internalNote = internalNote;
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
    public static final class ShelfBody {
        @Size(max = 120)
        private final String storageLocation;

        public ShelfBody(String storageLocation) {
            this.storageLocation = storageLocation;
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
        @Operation(summary = "Đã lấy đồ bỏ quên ra khỏi máy: cất kệ và báo khách của đơn, hoặc useLocker để giữ và mở một ngăn tủ"
                + " (khách được báo sau khi gọi /locker/stored); máy nhận khách sau ngay")
        public StaffView record(@Valid @RequestBody RecordBody body) {
            return service.record(body.getMachineId(), body.getOrderId(), body.getItems(), body.getNote(), body.getStorageLocation(),
                    body.getInternalNote(), Boolean.TRUE.equals(body.getUseLocker()));
        }

        @GetMapping("/api/staff/found-items/locker-option")
        @Operation(summary = "Đồ lấy ra từ máy này, của đơn này có cất vào ngăn tủ được không; không thì kèm lý do")
        public LockerOption lockerOption(@RequestParam UUID machineId, @RequestParam(required = false) UUID orderId,
                                         @RequestParam(defaultValue = "false") boolean valuables) {
            return service.lockerOption(machineId, orderId, valuables);
        }

        @GetMapping("/api/staff/found-items/{id}")
        @Operation(summary = "Một món đồ bỏ quên (theo dõi ngăn tủ khi đang cất)")
        public StaffView get(@PathVariable UUID id) {
            return service.get(id);
        }

        @PostMapping("/api/staff/found-items/{id}/locker/open")
        @Operation(summary = "Mở (lại) ngăn tủ đang giữ món này")
        public StaffView openLocker(@PathVariable UUID id) {
            return service.openLocker(id);
        }

        @PostMapping("/api/staff/found-items/{id}/locker/stored")
        @Operation(summary = "Xác nhận đồ đang nằm trong ngăn và cửa đã đóng: khách được báo tới kiosk mở ngăn")
        public StaffView storedInLocker(@PathVariable UUID id) {
            return service.storedInLocker(id);
        }

        @PostMapping("/api/staff/found-items/{id}/shelf")
        @Operation(summary = "Đã lấy đồ ra khỏi ngăn tủ và để ở kệ: nhả ngăn, báo khách tới gặp nhân viên")
        public StaffView moveToShelf(@PathVariable UUID id, @Valid @RequestBody(required = false) ShelfBody body) {
            return service.moveToShelf(id, body == null ? null : body.getStorageLocation());
        }

        @PostMapping("/api/staff/found-items/{id}/called")
        @Operation(summary = "Đã gọi điện báo khách vãng lai")
        public StaffView called(@PathVariable UUID id) {
            return service.markCalled(id);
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

        /** Đã giữ ngăn mà chưa bấm "Đã bỏ đồ" quá 15 phút: báo khách gặp nhân viên. */
        @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
        public void storingOverdue() {
            for (UUID id : service.storingOverdue(clock.instant())) {
                try {
                    service.notifyStoringOverdue(id);
                } catch (RuntimeException e) {
                    log.warn("[JOB found-item-locker] {} failed: {}", id, e.getMessage());
                }
            }
        }
    }
}
