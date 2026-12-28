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
        /** Trạng thái đơn, và khách đã tự báo lấy hết đồ chưa: để nhân viên khỏi chọn nhầm đơn khách đã lấy đồ (HT5-03). */
        private final Order.Status orderStatus;
        private final boolean takenByCustomer;

        public Candidate(UUID orderId, String orderCode, Order.Service service, OrderLeg.Status legStatus, Instant finishedAt, String customerName, String phoneLast4, Instant pickupEndsAt, int foundItems,
                         Order.Status orderStatus, boolean takenByCustomer) {
            this.orderStatus = orderStatus;
            this.takenByCustomer = takenByCustomer;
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
        /** Chỗ tìm thấy khi không lấy ra từ máy ({@code machineId} null). */
        private final String foundPlace;
        /** Nhân viên đã đối chiếu người nhận bằng gì; null khi chưa trả, đồ chưa rõ chủ hoặc món trả trước khi có luật này. */
        private final FoundItem.ReturnCheck returnCheck;

        public StaffView(UUID id, FoundItem.Status status, String description, /** Có vật dụng cá nhân: cất riêng. */
                            boolean valuables, String storageLocation, UUID machineId, String machineCode, UUID orderId, String orderCode, String customerName, String phoneLast4, Instant foundAt, String foundByName, Instant disposeAfter, boolean disposeDue, int noticeCount, Instant lastNoticeAt, Instant returnedAt, String returnedByName, Instant disposedAt, FoundItem.DisposalMethod disposalMethod, String note,
                         String guestPhone, Instant calledAt, String calledByName, boolean selfPickedUp,
                         FoundItemLocker.LockerView locker, String foundPlace, FoundItem.ReturnCheck returnCheck) {
            this.foundPlace = foundPlace;
            this.returnCheck = returnCheck;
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
        /** Ngăn tủ khách tự mở ở kiosk để lấy ("L-02-1"); null khi phải gặp nhân viên. {@code machineCode} null: tìm thấy ngoài máy. */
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
        /** Số món trong tủ nhân viên phải ra xem ({@link FoundItemLocker.Attention}), không tính món đang cất dở. */
        private final long lockerAttention;
        /** Số món đã giữ ngăn mà nhân viên chưa bấm "Đã bỏ đồ": khách chưa được báo (HT5-06). */
        private final long storing;
        /** Số món của khách không có tài khoản mà nhân viên chưa gọi báo (HT5-10); đang cất dở thì chưa tính. */
        private final long toCall;

        public Summary(long stored, long disposeDue, long lockerAttention, long storing, long toCall) {
            this.storing = storing;
            this.toCall = toCall;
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

    /** Hạn lấy đồ của lượt ({@link BookingSupport#unloadDeadline}) nếu khách còn trong giờ đó; null khi đã hết hoặc đã check-out. */
    static Instant pickupEndsAt(Instant unloadDeadline, Instant now) {
        return unloadDeadline != null && now.isBefore(unloadDeadline) ? unloadDeadline : null;
    }

    @Transactional(readOnly = true)
    public List<Candidate> candidates(UUID machineId) {
        Optional<Machine> machine = machines.findById(machineId);
        if (!machine.isPresent()) {
            throw BusinessException.notFound("máy");
        }
        Instant now = clock.instant();
        return usersOf(machineId, now.minus(CANDIDATE_WINDOW), now, null);
    }

    /**
     * Đơn chọn được khi đổi chủ món {@code id} (HT5-03, HT5-22). Không gõ gì: các lượt chạy xong trên máy trong 48 giờ trước lúc
     * tìm thấy. Có {@code rawQuery} (mã đơn hoặc 4 số cuối điện thoại): mọi lượt của máy trước lúc tìm thấy; món tìm thấy ngoài
     * máy thì mọi đơn trong {@link #OWNER_SEARCH_WINDOW}.
     */
    @Transactional(readOnly = true)
    public List<Candidate> ownerOptions(UUID id, String rawQuery) {
        Optional<FoundItem> found = items.findById(id);
        if (!found.isPresent()) {
            throw BusinessException.notFound("đồ bỏ quên");
        }
        FoundItem f = found.get();
        Search q = Search.of(rawQuery);
        if (f.getMachineId() != null) {
            return usersOf(f.getMachineId(), q == null ? f.getFoundAt().minus(CANDIDATE_WINDOW) : Instant.EPOCH, f.getFoundAt(), q);
        }
        if (q == null) return List.of();
        String sql = "select o.id from orders o left join users u on u.id = o.customer_id\n"
                + "where o.created_at > ? and o.status not in ('HOLD', 'EXPIRED')\n"
                + "  and (o.code like ? or coalesce(u.phone, o.guest_phone) like ?) order by o.created_at desc limit 10\n";
        List<UUID> ids = jdbc.queryForList(sql, UUID.class, Timestamp.from(clock.instant().minus(OWNER_SEARCH_WINDOW)),
                q.code + "%", "%" + q.phone);
        Map<UUID, Order> byId = new HashMap<>();
        for (Order o : orders.findAllById(ids)) {
            byId.put(o.getId(), o);
        }
        Map<UUID, User> people = customers(byId.values());
        List<Candidate> out = new ArrayList<>();
        for (UUID orderId : ids) {
            Order o = byId.get(orderId);
            out.add(new Candidate(o.getId(), o.getCode(), o.getService(), null, o.getCompletedAt(), name(o, people), last4(o, people),
                    null, items.findByOrderIdOrderByFoundAt(o.getId()).size(), o.getStatus(), takenByCustomer(o.getId())));
        }
        return out;
    }

    /** Món tìm thấy ngoài máy: tìm chủ trong các đơn tạo trong khoảng này. */
    static final Duration OWNER_SEARCH_WINDOW = Duration.ofDays(30);

    /** Ô tìm theo mã đơn hoặc số cuối điện thoại (HT5-18): chỉ giữ chữ và số; null khi để trống. */
    static final class Search {
        /** Chuỗi không khớp số điện thoại nào. */
        private static final String NO_PHONE = "-";
        final String code;
        final String phone;

        private Search(String code, String phone) {
            this.code = code;
            this.phone = phone;
        }

        static Search of(String raw) {
            String text = raw == null ? "" : raw.replaceAll("[^A-Za-z0-9]", "").toUpperCase(java.util.Locale.ROOT);
            if (text.isEmpty()) return raw == null || raw.isBlank() ? null : new Search("-", NO_PHONE);
            // Số điện thoại gõ đủ: bỏ 0 hoặc 84 ở đầu vì cột lưu dạng +84…; dưới 4 số thì chưa đủ để tìm theo điện thoại.
            boolean digits = text.matches("[0-9]{4,15}");
            return new Search(text, digits ? text.replaceFirst("^(84|0)(?=[0-9]{9}$)", "") : NO_PHONE);
        }
    }

    /** Khách đã tự báo lấy hết đồ (kiosk, app, web); máy sấy của đơn giặt + sấy chạy cũng ghi sự kiện này nhưng không phải khách bấm. */
    private boolean takenByCustomer(UUID orderId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("select exists (select 1 from order_events where order_id = ?"
                + " and event_type = 'UNLOADED_BY_CUSTOMER' and coalesce(data->>'via', '') <> 'DRYER_START')", Boolean.class, orderId));
    }

    /** Các lượt chạy xong trên máy trong ({@code from}, {@code until}], mới nhất trước; {@code q} lọc theo mã đơn / điện thoại. */
    private List<Candidate> usersOf(UUID machineId, Instant from, Instant until, Search q) {
        String sql = "select o.id, l.status, l.finished_at,\n"
                + "  (select count(*) from found_items f where f.order_id = l.order_id\n"
                + "     and f.machine_id = l.machine_id and f.found_at >= l.finished_at), l.leg_no\n"
                + "from order_legs l join orders o on o.id = l.order_id left join users u on u.id = o.customer_id\n"
                + "where l.machine_id = ? and l.finished_at > ? and l.finished_at <= ? and o.service <> 'LAUNDRY'\n"
                + "  and (o.code like ? or coalesce(u.phone, o.guest_phone) like ?)\n"
                + "order by l.finished_at desc limit " + (q == null ? 5 : 10) + "\n";
        RowMapper<Object[]> rowMapper = new RowMapper<Object[]>() {
            @Override
            public Object[] mapRow(ResultSet rs, int rowNum) throws SQLException {
                return new Object[]{rs.getObject(1, UUID.class), rs.getString(2), rs.getTimestamp(3).toInstant(), rs.getInt(4), rs.getInt(5)};
            }
        };
        Instant now = clock.instant();
        List<Object[]> rows = jdbc.query(sql, rowMapper, machineId, Timestamp.from(from), Timestamp.from(until),
                q == null ? "%" : q.code + "%", q == null ? Search.NO_PHONE : "%" + q.phone);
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
            Instant deadline = null;
            List<OrderLeg> all = support.legs(o.getId());
            for (OrderLeg l : all) {
                if (l.getLegNo() == (Integer) r[4]) deadline = support.unloadDeadline(o, l, all);
            }
            Instant pickupEnds = pickupEndsAt(deadline, now);
            out.add(new Candidate(o.getId(), o.getCode(), o.getService(), legStatus,
                    (Instant) r[2], name(o, people), last4(o, people), pickupEnds, (Integer) r[3],
                    o.getStatus(), takenByCustomer(o.getId())));
        }
        return out;
    }

    @Transactional(readOnly = true)
    public PageResponse<StaffView> list(Collection<FoundItem.Status> statuses, String rawQuery, int page, int size) {
        PageRequest request = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100));
        Search q = Search.of(rawQuery);
        Page<FoundItem> result = q == null ? items.findByStatusInOrderByFoundAtDesc(statuses, request)
                : items.search(statuses, q.code, q.phone, request);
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
        long storing = 0;
        long toCall = 0;
        // Món đã rõ chủ, đã cất xong mà chưa gọi khách
        Set<UUID> notCalled = new LinkedHashSet<>();
        for (FoundItem f : stored) {
            LockerAssignment a = locker.holding(f);
            boolean unfinished = a != null && f.getLockerStoredAt() == null;
            if (unfinished) {
                storing++;
            } else if (a != null && FoundItemLocker.attention(f, a, now) != null) {
                lockerAttention++;
            }
            if (!unfinished && f.getOrderId() != null && f.getCalledAt() == null) {
                notCalled.add(f.getOrderId());
            }
            if (!f.getDisposeAfter().isAfter(now)) {
                disposeDue++;
            }
        }
        // Chỉ khách không có tài khoản mới phải gọi: khách có tài khoản đã nhận thông báo.
        Set<UUID> guests = new LinkedHashSet<>();
        for (Order o : orders.findAllById(new ArrayList<>(notCalled))) {
            if (o.getCustomerId() == null && o.getGuestPhone() != null) guests.add(o.getId());
        }
        for (FoundItem f : stored) {
            if (f.getCalledAt() == null && f.getOrderId() != null && guests.contains(f.getOrderId())
                    && (f.getLockerStoredAt() != null || locker.holding(f) == null)) {
                toCall++;
            }
        }
        return new Summary(stored.size(), disposeDue, lockerAttention, storing, toCall);
    }

    @Transactional(readOnly = true)
    public List<CustomerView> ofOrder(UUID orderId) {
        return ofOrders(List.of(orderId)).getOrDefault(orderId, List.of());
    }

    /** Như {@link #ofOrder} cho nhiều đơn, theo mã đơn; đơn không có món nào thì không có trong kết quả. */
    @Transactional(readOnly = true)
    public Map<UUID, List<CustomerView>> ofOrders(Collection<UUID> orderIds) {
        List<FoundItem> list = new ArrayList<>();
        for (FoundItem f : items.findByOrderIdInOrderByFoundAt(orderIds)) {
            if (f.getStatus() != FoundItem.Status.DISPOSED) {
                list.add(f);
            }
        }
        if (list.isEmpty()) return Map.of();
        Map<UUID, String> codes = machineCodes(list);
        Map<UUID, String> compartments = locker.readyCompartments(list);
        Map<UUID, List<CustomerView>> out = new HashMap<>();
        for (FoundItem f : list) {
            out.computeIfAbsent(f.getOrderId(), k -> new ArrayList<>()).add(new CustomerView(f.getId(), f.getStatus(), f.getDescription(),
                    codes.get(f.getMachineId()), f.getFoundAt(), f.getDisposeAfter(), f.getReturnedAt(),
                    compartments.get(f.getId())));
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
        return record(machineId, null, orderId, picked, note, rawLocation, internalNote, useLocker);
    }

    /**
     * {@code machineId} null: đồ tìm thấy ở chỗ khác trong cửa hàng (ngăn tủ, ghế chờ…), {@code rawPlace} ghi chỗ tìm thấy
     * (HT5-22). Không có máy để gợi ý đơn nên thường ghi "chưa rõ chủ" rồi gắn đơn sau bằng {@link #changeOwner}.
     */
    @Transactional
    public StaffView record(UUID machineId, String rawPlace, UUID orderId, List<ItemCount> picked, String note, String rawLocation,
                            String internalNote, boolean useLocker) {
        String description = describe(picked, note);
        String place = machineId == null ? blankToNull(rawPlace) : null;
        if (machineId == null && place == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Chọn máy, hoặc ghi chỗ tìm thấy đồ trong cửa hàng");
        }
        support.lockSchedule();
        Machine m = machineId == null ? null : machine(machineId);
        Order o = null;
        if (orderId != null) {
            Optional<Order> locked = orders.lock(orderId);
            if (!locked.isPresent()) {
                throw BusinessException.notFound("đơn");
            }
            o = locked.get();
            requireOwner(o, m);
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
        f.setFoundPlace(place);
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

        if (o != null) attach(f, o, m, !useLocker);
        // Hết giờ lấy đồ, máy đang chờ nhân viên xem lồng: nhân viên vừa lấy đồ ra, lồng đã xem, máy nhả cho khách sau.
        if (m != null) drumChecks.resolvedByFoundItem(machineId);
        audit.user("FOUND_ITEM_STORED", "found_item", f.getId().toString(),
                "Cất đồ bỏ quên " + where(m == null ? null : m.getCode(), place) + (o == null ? " (chưa rõ chủ)" : " của đơn " + o.getCode()), null,
                Map.of(m == null ? "place" : "machine", m == null ? place : m.getCode(), "description", f.getDescription(),
                        "valuables", f.isValuables()));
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
        if (m != null) realtime.machineChanged(machineId, "FOUND_ITEM");
        return staffViews(List.of(f)).get(0);
    }

    private Machine machine(UUID machineId) {
        Optional<Machine> machine = machines.findById(machineId);
        if (!machine.isPresent()) {
            throw BusinessException.notFound("máy");
        }
        return machine.get();
    }

    /** "ở máy W1" hoặc "ở ghế chờ": cho nhật ký của nhân viên. */
    private static String where(String machineCode, String place) {
        return machineCode != null ? "ở máy " + machineCode : "ở chỗ khác: " + (place == null ? "?" : place);
    }

    /** Đơn {@code o} nhận làm chủ món lấy ra từ máy {@code m} được không ({@code m} null: tìm thấy ngoài máy). */
    private void requireOwner(Order o, Machine m) {
        if (o.getStatus() == Order.Status.HOLD || o.getStatus() == Order.Status.EXPIRED) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Đơn " + o.getCode() + " chưa thanh toán nên khách chưa dùng dịch vụ");
        }
        if (m == null) return;
        List<OrderLeg> all = legs.findByOrderIdOrderByLegNo(o.getId());
        boolean usedMachine = false;
        for (OrderLeg l : all) {
            if (m.getId().equals(l.getMachineId())) {
                usedMachine = true;
                break;
            }
        }
        if (!usedMachine) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "Đơn " + o.getCode() + " không dùng máy " + m.getCode());
        }
        // Khách còn giờ lấy đồ đã hứa: không ghi nhận đồ (sẽ cắt giờ lấy đồ, khách mất check-out), UAT A3a.
        for (OrderLeg l : all) {
            Instant ends = m.getId().equals(l.getMachineId())
                    ? pickupEndsAt(support.unloadDeadline(o, l, all), clock.instant()) : null;
            if (ends != null) {
                throw new BusinessException(ErrorCode.ORDER_STATE, "Khách đơn " + o.getCode() + " còn giờ lấy đồ tới "
                        + DateTimeFormatter.ofPattern("HH:mm").withZone(store.settings().zone()).format(ends)
                        + ". Chờ hết giờ hoặc khách check-out rồi ghi nhận.");
            }
        }
    }

    /** Món {@code f} vừa thành của đơn {@code o}: kết thúc phần lấy đồ, ghi diễn biến, báo khách nếu {@code tell}. */
    private void attach(FoundItem f, Order o, Machine m, boolean tell) {
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        if (m != null) {
            // Khách chưa bấm "Đã lấy hết đồ" mà đồ đã được cất: kết thúc phần lấy đồ, máy nhường ngay cho khách sau.
            List<OrderLeg> unloading = new ArrayList<>();
            for (OrderLeg l : legs.findByOrderIdOrderByLegNo(o.getId())) {
                if (m.getId().equals(l.getMachineId()) && l.getStatus() == OrderLeg.Status.AWAITING_UNLOAD) {
                    unloading.add(l);
                }
            }
            if (!unloading.isEmpty()) notifications.cancelUnloadReminders(o.getId());
            for (OrderLeg leg : unloading) runs.completeUnload(leg.getId());
            runs.washStoredBeforeTransfer(o, m.getId());
            data.put("machine", m.getCode());
        }
        data.put("foundItemId", f.getId().toString());
        events.record(o.getId(), "FOUND_ITEM_STORED", o.getStatus(), o.getStatus(), data);
        if (tell) notice(f, o, m == null ? null : m.getCode(), store.settings(), Notice.FIRST);
        // Khách đã xác nhận ở kiosk "lồng sạch" mà vẫn còn đồ: mã thưởng chưa dùng bị thu hồi.
        if (m != null) vouchers.revokeForFoundItem(o, m.getCode());
        realtime.orderChanged(o.getId(), "FOUND_ITEM");
    }

    /** Đổi chủ khi hạn giữ gần hết: khách đúng còn ít nhất khoảng này để tới lấy. */
    static final Duration OWNER_MIN_KEEP = Duration.ofDays(1);

    /**
     * "Đổi chủ đồ" (HT5-03, HT5-16, HT5-22): món đang giữ là của khách đơn khác, hoặc chưa rõ chủ ({@code orderId} null). Đơn cũ
     * không còn thấy món, tin đã gửi được gỡ và có tin đính chính; đơn mới được báo như vừa ghi nhận. Món đang ở ngăn tủ thì
     * ngăn đi theo đơn mới; đơn mới không cất tủ được (hoặc chưa rõ chủ) thì phải chuyển ra kệ trước. {@code seenOrderId}: chủ mà
     * người bấm đang thấy (null = chưa rõ chủ); người khác vừa đổi trước thì từ chối, không ghi đè (L3-02).
     */
    @Transactional
    public StaffView changeOwner(UUID id, UUID orderId, UUID seenOrderId) {
        support.lockSchedule();
        Order next = null;
        if (orderId != null) {
            Optional<Order> locked = orders.lock(orderId);
            if (!locked.isPresent()) {
                throw BusinessException.notFound("đơn");
            }
            next = locked.get();
        }
        FoundItem f = stored(id);
        if (!Objects.equals(f.getOrderId(), seenOrderId)) {
            throw new BusinessException(ErrorCode.CONFLICT, "Món này vừa được người khác đổi chủ. Tải lại để xem.");
        }
        if (Objects.equals(f.getOrderId(), orderId)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    next == null ? "Món này đang để là chưa rõ chủ" : "Món này đang ghi cho đơn " + next.getCode());
        }
        Machine m = f.getMachineId() == null ? null : machine(f.getMachineId());
        if (next != null) {
            requireOwner(next, m);
            if (m != null) requireRanBefore(next, m, f.getFoundAt());
        }
        LockerAssignment a = locker.holding(f);
        if (a != null) {
            String compartment = locker.label(a);
            if (f.getCustomerOpenedAt() != null) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Khách vừa mở ngăn " + compartment
                        + ". Xem ngăn còn đồ không (nút Kiểm tra ngăn) rồi đổi chủ.");
            }
            String refusal = next == null ? "Chưa rõ chủ đồ nên khách không tự mở ngăn được" : locker.ownerRefusal(next, f.getMachineId());
            if (refusal != null) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, refusal + ". Lấy đồ ở ngăn " + compartment
                        + ", bấm Chuyển ra kệ rồi đổi chủ.");
            }
            locker.changeOwner(a, orderId);
        }
        Optional<Order> previous = f.getOrderId() == null ? Optional.empty() : orders.findById(f.getOrderId());
        boolean previousTold = f.getNoticeCount() > 0;
        f.setOrderId(orderId);
        f.setNoticeCount(0);
        f.setLastNoticeAt(null);
        f.setCalledAt(null);
        f.setCalledBy(null);
        Instant keep = clock.instant().plus(OWNER_MIN_KEEP);
        if (next != null && f.getDisposeAfter().isBefore(keep)) {
            f.setDisposeAfter(keep);
            f.setFreeUntil(keep);
        }
        items.saveAndFlush(f);
        if (previous.isPresent()) correct(f, previous.get(), previousTold);
        // Đang cất dở vào ngăn thì khách mới được báo khi nhân viên bấm "Đã bỏ đồ", như lúc ghi nhận.
        if (next != null) attach(f, next, m, a == null || f.getLockerStoredAt() != null);
        items.saveAndFlush(f);
        String from = previous.isPresent() ? "đơn " + previous.get().getCode() : "chưa rõ chủ";
        String to = next == null ? "chưa rõ chủ" : "đơn " + next.getCode();
        audit.user("FOUND_ITEM_OWNER_CHANGED", "found_item", id.toString(), "Đổi chủ đồ: từ " + from + " sang " + to,
                Map.of("owner", from), Map.of("owner", to));
        return staffViews(List.of(f)).get(0);
    }

    /** Lượt của đơn trên máy phải xong trước lúc tìm thấy đồ: khách dùng máy sau đó thì không thể là chủ. */
    private void requireRanBefore(Order o, Machine m, Instant foundAt) {
        for (OrderLeg l : legs.findByOrderIdOrderByLegNo(o.getId())) {
            if (m.getId().equals(l.getMachineId()) && l.getFinishedAt() != null && !l.getFinishedAt().isAfter(foundAt)) return;
        }
        throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Đơn " + o.getCode() + " chưa chạy xong ở máy " + m.getCode()
                + " vào lúc tìm thấy món này");
    }

    /** Đính chính với đơn cũ: diễn biến, gỡ tin "cửa hàng đang giữ đồ", báo khách nếu đã báo nhầm, trả lại mã thưởng. */
    private void correct(FoundItem f, Order old, boolean told) {
        events.record(old.getId(), "FOUND_ITEM_OWNER_CORRECTED", old.getStatus(), old.getStatus(),
                Map.of("foundItemId", f.getId().toString(), "description", f.getDescription()));
        jdbc.update("update notifications set status = 'CANCELLED' where order_id = ? and type = 'FOUND_ITEM_NOTICE'"
                + " and dedupe_key like ? and (status = 'PENDING' or (status = 'SENT' and channel = 'IN_APP'))",
                old.getId(), "found:" + f.getId() + ":%");
        if (told) {
            boolean others = items.existsByOrderIdAndStatus(old.getId(), FoundItem.Status.STORED);
            notifications.enqueue(Notification.Type.FOUND_ITEM_NOTICE, old.getId(), old.getCustomerId(),
                    "Đính chính: món đồ không phải của bạn",
                    "Cửa hàng đã báo nhầm món đồ để quên (" + f.getDescription() + ") cho đơn " + old.getCode() + ". "
                            + (others ? "Cửa hàng vẫn đang giữ món khác của đơn này, xem ở trang đơn."
                            : "Cửa hàng không giữ đồ nào của đơn này, bạn không cần tới nhận."),
                    null, "found-corrected:" + f.getId() + ":" + clock.instant().toEpochMilli());
        }
        vouchers.restoreAfterOwnerChange(old);
        realtime.orderChanged(old.getId(), "FOUND_ITEM");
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
        if (f.getLockerStoredAt() == null && a.getLastOpenedAt() == null) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Ngăn chưa mở được. Bấm mở lại ngăn, hoặc cất đồ ở kệ.");
        }
        String refusal = locker.storeRefusal(a, f.getLockerStoredAt() != null);
        if (refusal != null) throw new BusinessException(ErrorCode.ORDER_STATE, refusal);
        f.setCustomerOpenedAt(null);
        if (f.getLockerStoredAt() == null) {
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
        audit.user("FOUND_ITEM_CUSTOMER_CALLED", "found_item", id.toString(), "Đã gọi báo khách đơn " + o.getCode() + " có đồ bỏ quên", null,
                Map.of("order", o.getCode()));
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

    /** Mã máy lấy đồ ra; null khi tìm thấy ngoài máy. */
    private String machineCode(FoundItem f) {
        if (f.getMachineId() == null) return null;
        String code = machineCodes(List.of(f)).get(f.getMachineId());
        return code == null ? "?" : code;
    }

    // ==================================================================================
    // Trả đồ, thanh lý
    // ==================================================================================

    /**
     * Khách tới nhận: trả đồ, không tính phí giữ. {@code rawCheck}: 4 số cuối điện thoại khách đọc hoặc mã đơn khách đưa, phải
     * khớp với đơn (HT5-14). {@code takenFromLocker}: khách đã tự mở ngăn tủ lấy mà quên xác nhận, nhân viên xem ngăn thấy
     * trống nên không có ai để đối chiếu.
     */
    @Transactional
    public StaffView giveBack(UUID id, String rawNote, String rawCheck, boolean takenFromLocker) {
        FoundItem f = stored(id);
        requireReceiver(f, rawNote);
        if (f.getOrderId() != null) {
            if (takenFromLocker) {
                if (locker.holding(f) == null || f.getCustomerOpenedAt() == null) {
                    throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Khách chưa mở ngăn tủ lấy món này");
                }
                f.setReturnCheck(FoundItem.ReturnCheck.LOCKER_EMPTY);
            } else {
                Order owner = orders.findById(f.getOrderId()).get();
                f.setReturnCheck(matchReceiver(rawCheck, owner.getCode(), last4(owner, customers(List.of(owner)))));
            }
        }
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
                events.record(o.getId(), "FOUND_ITEM_RETURNED", o.getStatus(), o.getStatus(),
                        Map.of("foundItemId", f.getId().toString(), "check", f.getReturnCheck().name()));
            }
            realtime.orderChanged(f.getOrderId(), "FOUND_ITEM");
        }
        audit.user("FOUND_ITEM_RETURNED", "found_item", id.toString(),
                f.getNote() == null ? "Trả đồ bỏ quên cho khách" : f.getNote(), Map.of("status", "STORED"),
                f.getReturnCheck() == null ? Map.of("status", "RETURNED")
                        : Map.of("status", "RETURNED", "check", f.getReturnCheck().name()));
        return staffViews(List.of(f)).get(0);
    }

    /** Thứ khách đưa có khớp đơn không: 4 số cuối điện thoại, hoặc mã đơn. */
    static FoundItem.ReturnCheck matchReceiver(String rawCheck, String code, String phoneLast4) {
        String given = rawCheck == null ? "" : rawCheck.replaceAll("\\s", "");
        if (given.isEmpty()) throw new BusinessException(ErrorCode.VALIDATION_FAILED, CHECK_REQUIRED);
        if (given.equalsIgnoreCase(code)) return FoundItem.ReturnCheck.ORDER_CODE;
        if (phoneLast4 != null && !phoneLast4.isEmpty() && given.equals(phoneLast4)) return FoundItem.ReturnCheck.PHONE;
        throw new BusinessException(ErrorCode.VALIDATION_FAILED, CHECK_MISMATCH);
    }

    static final String CHECK_REQUIRED = "Nhập 4 số cuối điện thoại khách đọc, hoặc mã đơn khách đưa.";
    static final String CHECK_MISMATCH = "Không khớp với đơn của món này. Hỏi lại khách, hoặc xem có phải món của khách khác.";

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
        notice(f, o, machineCode(f), s, Notice.REMINDER);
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

    /**
     * Lần nhắc tiếp theo: lần thứ k (sau lần báo đầu) ở mốc k/(extra+1) của thời gian giữ. Món vừa đổi chủ được báo lần đầu
     * muộn, nên cách tin trước ít nhất {@link #REMINDER_GAP} (hoặc một nhịp nhắc nếu nhịp ngắn hơn).
     */
    static Instant nextReminderAt(FoundItem f, int extra) {
        long span = Duration.between(f.getFoundAt(), f.getDisposeAfter()).toSeconds();
        Instant due = f.getFoundAt().plusSeconds(span * f.getNoticeCount() / (extra + 1));
        if (f.getLastNoticeAt() == null) return due;
        Instant afterLast = f.getLastNoticeAt().plusSeconds(Math.min(REMINDER_GAP.toSeconds(), span / (extra + 1)));
        return afterLast.isAfter(due) ? afterLast : due;
    }

    static final Duration REMINDER_GAP = Duration.ofHours(12);

    /** Vì sao báo khách: lần đầu, nhắc trước hạn thanh lý, hay đồ vừa đổi chỗ (kệ ↔ ngăn tủ). */
    enum Notice { FIRST, REMINDER, MOVED }

    /** {@code compartment}: ngăn tủ khách tự mở được; null thì khách gặp nhân viên. {@code machine} null: tìm thấy ngoài máy. */
    static String noticeBody(Notice kind, String machine, String description, String compartment, String code, String until) {
        String where = machine == null ? "ở cửa hàng" : "ở máy " + machine;
        String lead;
        if (kind == Notice.FIRST) {
            lead = machine == null ? "Nhân viên đang cất giữ đồ bạn để quên ở cửa hàng (" + description + "). "
                    : "Nhân viên đã lấy đồ bạn để quên " + where + " ra cất giữ (" + description + "). ";
        } else if (kind == Notice.REMINDER) {
            lead = "Cửa hàng vẫn đang giữ đồ bạn để quên " + where + ". ";
        } else if (compartment == null) {
            lead = "Đồ bạn để quên " + where + " đã chuyển từ ngăn tủ sang chỗ nhân viên giữ. ";
        } else {
            lead = "Đồ bạn để quên " + where + " đã được cất vào tủ. ";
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
            // Kèm đơn và lúc báo: đổi chủ rồi đổi lại thì tin của chủ đúng không bị coi là trùng tin cũ.
            key = "found:" + f.getId() + ":" + o.getId() + ":" + f.getNoticeCount() + ":" + now.toEpochMilli();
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
                    f.getStatus() == FoundItem.Status.RETURNED && f.getReturnedBy() == null, locker.view(f),
                    f.getFoundPlace(), f.getReturnCheck()));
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
        /** Máy lấy đồ ra; bỏ trống khi tìm thấy ở chỗ khác, lúc đó {@link #foundPlace} bắt buộc. */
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
        /** Chỗ tìm thấy ngoài máy ("Ngăn 3 tủ T1", "Ghế chờ"), HT5-22. */
        @Size(max = 120)
        private final String foundPlace;

        public RecordBody(UUID machineId, UUID orderId, List<@Valid ItemCount> items, String note, String storageLocation, String internalNote,
                          Boolean useLocker, String foundPlace) {
            this.foundPlace = foundPlace;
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
        /** 4 số cuối điện thoại khách đọc hoặc mã đơn khách đưa; bắt buộc khi món đã rõ chủ. */
        @Size(max = 20)
        private final String check;
        /** Khách đã tự mở ngăn lấy, nhân viên thấy ngăn trống: không đối chiếu được. */
        private final Boolean takenFromLocker;

        public ReturnBody(String note, String check, Boolean takenFromLocker) {
            this.note = note;
            this.check = check;
            this.takenFromLocker = takenFromLocker;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class OwnerBody {
        /** Đơn của khách; null = chưa rõ chủ. */
        private final UUID orderId;
        /** Đơn mà người bấm đang thấy là chủ món đồ; null = đang thấy "chưa rõ chủ". Khác với hiện tại thì trả 409. */
        private final UUID currentOrderId;

        public OwnerBody(UUID orderId, UUID currentOrderId) {
            this.currentOrderId = currentOrderId;
            this.orderId = orderId;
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
        @Operation(summary = "Đồ bỏ quên theo trạng thái (mặc định: đang giữ), mới nhất trước; q = mã đơn hoặc 4 số cuối điện thoại")
        public PageResponse<StaffView> list(@RequestParam(required = false) List<FoundItem.Status> status,
                                            @RequestParam(required = false) String q,
                                            @RequestParam(defaultValue = "0") int page,
                                            @RequestParam(defaultValue = "50") int size) {
            return service.list(status == null || status.isEmpty() ? List.of(FoundItem.Status.STORED) : status, q, page, size);
        }

        @GetMapping("/api/staff/found-items/summary")
        @Operation(summary = "Số món đang giữ, tới hạn thanh lý, cần xem ở ngăn tủ, đang cất dở vào ngăn và chưa gọi báo khách")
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
            return service.record(body.getMachineId(), body.getFoundPlace(), body.getOrderId(), body.getItems(), body.getNote(),
                    body.getStorageLocation(), body.getInternalNote(), Boolean.TRUE.equals(body.getUseLocker()));
        }

        @GetMapping("/api/staff/found-items/{id}/owner-options")
        @Operation(summary = "Đơn chọn được khi đổi chủ món đồ; q = mã đơn hoặc 4 số cuối điện thoại (bỏ trống: các lượt vừa chạy trên máy)")
        public List<Candidate> ownerOptions(@PathVariable UUID id, @RequestParam(required = false) String q) {
            return service.ownerOptions(id, q);
        }

        @PostMapping("/api/staff/found-items/{id}/owner")
        @Operation(summary = "Đổi chủ đồ: gắn món đang giữ sang đơn khác, hoặc chưa rõ chủ (orderId trống); đính chính với đơn cũ, báo đơn mới")
        public StaffView changeOwner(@PathVariable UUID id, @Valid @RequestBody OwnerBody body) {
            return service.changeOwner(id, body.getOrderId(), body.getCurrentOrderId());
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
        @Operation(summary = "Đã trả đồ cho khách: check = 4 số cuối điện thoại hoặc mã đơn (đồ chưa rõ chủ thì note bắt buộc)")
        public StaffView giveBack(@PathVariable UUID id, @Valid @RequestBody(required = false) ReturnBody body) {
            return service.giveBack(id, body == null ? null : body.getNote(), body == null ? null : body.getCheck(),
                    body != null && Boolean.TRUE.equals(body.getTakenFromLocker()));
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
