package com.laundry.store;

import com.laundry.audit.AuditService;
import com.laundry.common.Reasons;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.machine.EquipmentUsage;
import com.laundry.security.Actor;
import com.laundry.store.StoreDtos.ClosureView;
import com.laundry.store.StoreDtos.HourSlot;
import com.laundry.store.StoreDtos.HourView;
import com.laundry.store.StoreDtos.Readiness;
import com.laundry.store.StoreDtos.ReadinessCheck;
import com.laundry.store.StoreDtos.UpdateSettings;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class StoreService {

    private final StoreSettingsRepository settingsRepository;
    private final StoreHourRepository hours;
    private final StoreClosureRepository closures;
    private final JdbcTemplate jdbc;
    private final AuditService audit;
    private final Clock clock;

    /** Số tiền nhỏ nhất mỗi lần thu qua cổng thanh toán (cùng mức với VoucherService.MIN_PAYABLE_VND). */
    public static final long MIN_PAYMENT_VND = 2_000;

    public StoreSettings settings() {
        Optional<StoreSettings> found = settingsRepository.findById(1);
        if (!found.isPresent()) {
            throw new IllegalStateException("store_settings row missing");
        }
        return found.get();
    }

    @Transactional(readOnly = true)
    public StoreCalendar calendar() {
        StoreSettings s = settings();
        List<StoreHour> all = hours.findAll();
        List<StoreCalendar.Closure> cs = new ArrayList<>();
        for (StoreClosure c : closures.upcoming(clock.instant().minusSeconds(86_400))) {
            cs.add(new StoreCalendar.Closure(c.getStartsAt(), StoreCalendar.closureEnd(c.getEndsAt(), s.zone())));
        }
        return new StoreCalendar(s.zone(), all, cs);
    }

    // ---- Tham số ----

    /**
     * Đổi tham số không ảnh hưởng đơn đã xác nhận (§16): mỗi đơn đã chụp tham số lúc đặt (orders.policy_snapshot).
     */
    /** Ai đổi tham số: Chủ cửa hàng đổi vận hành, dịch vụ, giá; Quản trị viên đổi chính sách hệ thống. */
    public enum SettingsScope { OWNER, ADMIN }

    @Transactional
    public StoreSettings update(UpdateSettings body) {
        return update(body, SettingsScope.OWNER);
    }

    /**
     * Đổi tham số không ảnh hưởng đơn đã xác nhận (§16). Trường chính sách ({@link StoreDtos#POLICY_FIELDS}) chỉ
     * Quản trị viên đổi; Quản trị viên chỉ đổi trường chính sách.
     */
    @Transactional
    public StoreSettings update(UpdateSettings body, SettingsScope scope) {
        String reason = Reasons.require(body.getReason());
        StoreSettings s = settings();
        BusinessException.requireFresh(body.getExpectedVersion(), s.getVersion());
        Map<String, Object> before = new LinkedHashMap<>();
        Map<String, Object> after = new LinkedHashMap<>();
        try {
            // Duyệt các trường của UpdateSettings theo thứ tự khai báo (trước đây là các thành phần của record).
            for (Field c : UpdateSettings.class.getDeclaredFields()) {
                if (Modifier.isStatic(c.getModifiers()) || c.isSynthetic()) {
                    continue;
                }
                if (c.getName().equals("reason") || c.getName().equals("expectedVersion")) {
                    continue;
                }
                c.setAccessible(true);
                Object value = c.get(body);
                if (value == null) {
                    continue;
                }
                Field field = StoreSettings.class.getDeclaredField(c.getName());
                field.setAccessible(true);
                Object old = field.get(s);
                if (value instanceof String) {
                    String text = (String) value;
                    value = text.trim();
                    // Số cũ gửi lại nguyên thì giữ, không bắt sửa khi đang đổi trường khác.
                    if (c.getName().equals("phone") && !value.equals(old)) value = StorePhone.normalize((String) value);
                }
                boolean same;
                if (value instanceof BigDecimal && old instanceof BigDecimal) {
                    BigDecimal newDecimal = (BigDecimal) value;
                    BigDecimal oldDecimal = (BigDecimal) old;
                    same = newDecimal.compareTo(oldDecimal) == 0;
                } else {
                    same = value.equals(old);
                }
                // Gửi lại đúng giá trị đang lưu thì bỏ qua; chỉ chặn khi thật sự đổi trường ngoài quyền.
                boolean policy = StoreDtos.POLICY_FIELDS.contains(c.getName());
                if (!same && policy && scope == SettingsScope.OWNER) {
                    throw new BusinessException(ErrorCode.FORBIDDEN,
                            "Quy định đặt lịch, hủy đơn, vi phạm là chính sách hệ thống: Quản trị viên chỉnh");
                }
                if (!same && !policy && scope == SettingsScope.ADMIN) {
                    throw new BusinessException(ErrorCode.BAD_REQUEST,
                            "Trang Chính sách hệ thống chỉ đổi quy định đặt lịch, hủy đơn, vi phạm");
                }
                // Tắt một dịch vụ: còn khách đang dùng thì từ chối; chỉ còn đơn đặt sắp tới thì cho tắt (đơn đó vẫn phục vụ).
                String service = SERVICE_FLAGS.get(c.getName());
                if (!same && service != null && Boolean.FALSE.equals(value) && Boolean.TRUE.equals(old)) {
                    StoreDtos.ServiceImpact impact = serviceImpact(service);
                    List<StoreDtos.ImpactItem> inUse = impact.getInUse();
                    if (!inUse.isEmpty()) {
                        // Tối đa 10 mã đơn trong câu thông báo; chi tiết lỗi kèm toàn bộ mã đơn.
                        List<String> firstCodes = new ArrayList<>();
                        List<String> allCodes = new ArrayList<>();
                        for (StoreDtos.ImpactItem item : inUse) {
                            if (firstCodes.size() < 10) {
                                firstCodes.add(item.getCode());
                            }
                            allCodes.add(item.getCode());
                        }
                        throw new BusinessException(ErrorCode.SERVICE_IN_USE, "Đang có " + inUse.size()
                                + " khách dùng dịch vụ này (" + String.join(", ", firstCodes)
                                + "); chờ xong hoặc xử lý các đơn đó rồi tắt",
                                Map.of("orders", allCodes));
                    }
                }
                if (!same) {
                    before.put(c.getName(), old);
                    after.put(c.getName(), value);
                    field.set(s, value);
                }
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("UpdateSettings does not match StoreSettings", e);
        }
        if (after.isEmpty()) {
            return s;
        }
        if (s.getStartWindowMinutes() > s.getGraceMinutes() + 30) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Thời hạn bấm START quá dài");
        }
        s.setUpdatedBy(Actor.userId());
        boolean priceRelated = false;
        for (String k : after.keySet()) {
            if (k.startsWith("deposit") || k.startsWith("laundry")
                    || k.endsWith("Vnd") || k.endsWith("PerDay") || k.endsWith("PerKg")) {
                priceRelated = true;
                break;
            }
        }
        String action = scope == SettingsScope.ADMIN ? "SYSTEM_POLICY_CHANGED"
                : priceRelated ? "STORE_PRICING_CHANGED" : "STORE_SETTINGS_CHANGED";
        audit.user(action, "store_settings", "1", reason, before, after);
        settingsRepository.saveAndFlush(s); // phiên bản mới có ngay trong câu trả lời
        return s;
    }

    /** Cờ bật/tắt trong store_settings → mã dịch vụ (orders.service). */
    static final Map<String, String> SERVICE_FLAGS = Map.of(
            "washEnabled", "WASH", "dryEnabled", "DRY", "washDryEnabled", "WASH_DRY",
            "laundryServiceEnabled", "LAUNDRY");

    /**
     * Ảnh hưởng nếu tắt một dịch vụ. inUse: khách đang dùng ngay lúc này (máy đã kích hoạt / đang chạy / chờ lấy đồ;
     * đồ giặt hộ đang ở cửa hàng hoặc trong tủ) — có thì không cho tắt. upcoming: đơn đã đặt chưa tới giờ, đơn giặt hộ
     * chờ khách gửi đồ — vẫn được phục vụ sau khi tắt, chỉ để cảnh báo.
     */
    @Transactional(readOnly = true)
    public StoreDtos.ServiceImpact serviceImpact(String service) {
        if (!SERVICE_FLAGS.containsValue(service)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Dịch vụ không hợp lệ");
        }
        // Đơn bắt đầu trong 1 giờ qua vẫn có thể đang trong ân hạn check-in: tính là sắp tới.
        java.sql.Timestamp now = java.sql.Timestamp.from(clock.instant().minusSeconds(3600));
        List<StoreDtos.ImpactItem> inUse;
        List<StoreDtos.ImpactItem> upcoming;
        if (service.equals("LAUNDRY")) {
            inUse = jdbc.query("select o.id, o.code, j.stage, coalesce(j.dropped_off_at, o.scheduled_start_at)"
                    + " from laundry_jobs j\n"
                    + "join orders o on o.id = j.order_id\n"
                    + "where j.stage in ('DROPPED_OFF', 'RECEIVED', 'QUOTED', 'PROCESSING', 'READY')\n"
                    + "order by 4\n", new RowMapper<StoreDtos.ImpactItem>() {
                @Override
                public StoreDtos.ImpactItem mapRow(ResultSet rs, int rowNum) throws SQLException {
                    String code = rs.getString(2);
                    String note = laundryStageNote(rs.getString(3));
                    return new StoreDtos.ImpactItem(rs.getObject(1, UUID.class), code, note, rs.getTimestamp(4).toInstant());
                }
            });
            upcoming = jdbc.query("select o.id, o.code, o.status, o.scheduled_start_at from laundry_jobs j"
                    + " join orders o on o.id = j.order_id\n"
                    + "where j.stage = 'AWAITING_DROP_OFF' and o.status in ('HOLD', 'CONFIRMED')\n"
                    + "order by o.scheduled_start_at limit 500\n", new RowMapper<StoreDtos.ImpactItem>() {
                @Override
                public StoreDtos.ImpactItem mapRow(ResultSet rs, int rowNum) throws SQLException {
                    String code = rs.getString(2);
                    String note = rs.getString(3).equals("HOLD") ? "Đang thanh toán" : "Chờ gửi đồ";
                    return new StoreDtos.ImpactItem(rs.getObject(1, UUID.class), code, note, rs.getTimestamp(4).toInstant());
                }
            });
        } else {
            inUse = jdbc.query("select o.id, o.code, min(l.status), o.scheduled_start_at from orders o"
                    + " join order_legs l on l.order_id = o.id\n"
                    + "where o.service = ? and o.status in ('CONFIRMED', 'IN_PROGRESS')\n"
                    + "  and l.status in ('ACTIVATED', 'RUNNING', 'AWAITING_UNLOAD')\n"
                    + "group by o.id, o.code, o.scheduled_start_at order by o.scheduled_start_at\n",
                    new RowMapper<StoreDtos.ImpactItem>() {
                        @Override
                        public StoreDtos.ImpactItem mapRow(ResultSet rs, int rowNum) throws SQLException {
                            String code = rs.getString(2);
                            String note = legStatusNote(rs.getString(3));
                            return new StoreDtos.ImpactItem(rs.getObject(1, UUID.class), code, note, rs.getTimestamp(4).toInstant());
                        }
                    }, service);
            java.util.Set<String> busy = new java.util.HashSet<>();
            for (StoreDtos.ImpactItem item : inUse) {
                busy.add(item.getCode());
            }
            List<StoreDtos.ImpactItem> booked = jdbc.query("select id, code, status, scheduled_start_at from orders\n"
                    + "where service = ? and status in ('HOLD', 'CONFIRMED', 'IN_PROGRESS') and scheduled_start_at >= ?\n"
                    + "order by scheduled_start_at limit 500\n", new RowMapper<StoreDtos.ImpactItem>() {
                @Override
                public StoreDtos.ImpactItem mapRow(ResultSet rs, int rowNum) throws SQLException {
                    String code = rs.getString(2);
                    String note = rs.getString(3).equals("HOLD") ? "Đang thanh toán" : "Đã đặt";
                    return new StoreDtos.ImpactItem(rs.getObject(1, UUID.class), code, note, rs.getTimestamp(4).toInstant());
                }
            }, service, now);
            // Bỏ các đơn đã nằm trong danh sách đang dùng.
            upcoming = new ArrayList<>();
            for (StoreDtos.ImpactItem item : booked) {
                if (!busy.contains(item.getCode())) {
                    upcoming.add(item);
                }
            }
        }
        return new StoreDtos.ServiceImpact(service, inUse, upcoming);
    }

    /** Mô tả trạng thái đồ giặt hộ cho danh sách ảnh hưởng. */
    private static String laundryStageNote(String stage) {
        switch (stage) {
            case "DROPPED_OFF":
                return "Đồ đã gửi vào tủ";
            case "READY":
                return "Xong, chờ khách lấy";
            default:
                return "Đang giặt";
        }
    }

    /** Mô tả trạng thái lượt máy cho danh sách ảnh hưởng. */
    private static String legStatusNote(String status) {
        switch (status) {
            case "ACTIVATED":
                return "Chờ bấm START";
            case "RUNNING":
                return "Máy đang chạy";
            default:
                return "Chờ lấy đồ";
        }
    }

    // ---- Giờ mở cửa ----

    public List<HourView> hours(StoreHour.Kind kind) {
        List<HourView> views = new ArrayList<>();
        for (StoreHour h : hours.findByKindOrderByDayOfWeekAscOpensAtAsc(kind)) {
            views.add(HourView.of(h));
        }
        return views;
    }

    /** Thay toàn bộ khung giờ của một loại. Giờ mở cửa mới làm đơn đã đặt không chạy được thì từ chối (§16). */
    @Transactional
    public List<HourView> replaceHours(StoreHour.Kind kind, List<HourSlot> slots, String rawReason, List<HourSlot> expected) {
        String reason = Reasons.require(rawReason);
        validateSlots(slots);
        lockSchedule();
        List<HourView> before = hours(kind);
        if (expected != null && !sameSlots(before, expected)) throw BusinessException.staleEdit();
        hours.deleteByKind(kind);
        hours.flush();
        List<StoreHour> created = new ArrayList<>();
        for (HourSlot slot : slots) {
            StoreHour h = new StoreHour();
            h.setKind(kind);
            h.setDayOfWeek(slot.getDayOfWeek());
            h.setOpensAt(slot.getOpensAt());
            h.setClosesAt(slot.getClosesAt());
            created.add(h);
        }
        hours.saveAllAndFlush(created);
        if (kind == StoreHour.Kind.OPEN) {
            List<String> broken = ordersOutside(calendar());
            if (!broken.isEmpty()) {
                throw new BusinessException(ErrorCode.CONFIG_BREAKS_ORDERS,
                        "Giờ mở cửa mới làm " + broken.size() + " đơn đã đặt không chạy được ("
                                + EquipmentUsage.join(broken) + "); xử lý các đơn đó trước",
                        Map.of("orders", broken));
            }
        }
        List<HourView> createdViews = new ArrayList<>();
        for (StoreHour h : created) {
            createdViews.add(HourView.of(h));
        }
        audit.user("STORE_HOURS_CHANGED", "store_hours", kind.name(), reason, before, createdViews);
        return hours(kind);
    }

    /** Cùng các khung giờ, không xét thứ tự. */
    private static boolean sameSlots(List<HourView> current, List<HourSlot> expected) {
        Set<HourSlot> now = new HashSet<>();
        for (HourView v : current) {
            now.add(new HourSlot(v.getDayOfWeek(), v.getOpensAt(), v.getClosesAt()));
        }
        return now.equals(new HashSet<>(expected));
    }

    public List<ClosureView> upcomingClosures() {
        ZoneId zone = settings().zone();
        List<ClosureView> views = new ArrayList<>();
        for (StoreClosure c : closures.upcoming(clock.instant())) {
            views.add(ClosureView.of(c, zone));
        }
        return views;
    }

    @Transactional
    public ClosureView addClosure(Instant startsAt, Instant requestedEnd, String reason) {
        ZoneId zone = settings().zone();
        Instant endsAt = StoreCalendar.closureEnd(requestedEnd, zone);
        if (!endsAt.isAfter(startsAt)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Giờ kết thúc phải sau giờ bắt đầu");
        }
        Instant now = clock.instant();
        if (!endsAt.isAfter(now)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Ngày nghỉ này đã qua");
        }
        lockSchedule();
        // Chỉ xét phần còn lại của khoảng nghỉ: ngày nghỉ đã hết không còn trong danh sách nên chủ cửa hàng không xóa được.
        List<StoreClosure> taken = closures.overlapping(startsAt.isAfter(now) ? startsAt : now, endsAt);
        if (!taken.isEmpty()) {
            throw new BusinessException(ErrorCode.CONFLICT, "Khoảng này đã có ngày nghỉ (" + closureDays(taken.get(0), zone) + ")");
        }
        StoreClosure c = new StoreClosure();
        c.setStartsAt(startsAt);
        c.setEndsAt(endsAt);
        c.setReason(Reasons.require(reason));
        c.setCreatedBy(Actor.userId());
        closures.saveAndFlush(c);
        Set<String> affected = new TreeSet<>(ordersOutside(calendar()));
        affected.addAll(dropOffsWithin(startsAt, endsAt));
        if (!affected.isEmpty()) {
            List<String> broken = new ArrayList<>(affected);
            throw new BusinessException(ErrorCode.CONFIG_BREAKS_ORDERS, "Ngày nghỉ trùng " + broken.size()
                    + " đơn đã đặt (" + EquipmentUsage.join(broken) + "); xử lý các đơn đó trước", Map.of("orders", broken));
        }
        audit.user("STORE_CLOSURE_ADDED", "store_closure", c.getId().toString(), c.getReason(), null,
                Map.of("startsAt", startsAt.toString(), "endsAt", endsAt.toString()));
        return ClosureView.of(c, zone);
    }

    /** "01/03/2028" hoặc "01/03/2028 đến 03/03/2028"; nghỉ tới 00:00 là hết ngày hôm trước. */
    private static String closureDays(StoreClosure c, ZoneId zone) {
        DateTimeFormatter day = DateTimeFormatter.ofPattern("dd/MM/yyyy").withZone(zone);
        String first = day.format(c.getStartsAt());
        String last = day.format(c.getEndsAt().minusSeconds(1));
        return first.equals(last) ? first : first + " đến " + last;
    }

    @Transactional
    public void removeClosure(UUID id, String reason) {
        Optional<StoreClosure> found = closures.findById(id);
        if (!found.isPresent()) {
            throw BusinessException.notFound("ngày nghỉ");
        }
        StoreClosure c = found.get();
        closures.delete(c);
        audit.user("STORE_CLOSURE_REMOVED", "store_closure", id.toString(), Reasons.require(reason),
                Map.of("startsAt", c.getStartsAt().toString(), "endsAt", c.getEndsAt().toString()), null);
    }

    // ---- Sẵn sàng (§16) ----

    @Transactional(readOnly = true)
    public Readiness readiness() {
        StoreSettings s = settings();
        List<ReadinessCheck> checks = new ArrayList<>();
        boolean hasHours = calendar().hasOpeningHours();
        checks.add(new ReadinessCheck("OPENING_HOURS", hasHours, hasHours ? "Đã có giờ mở cửa" : "Chưa đặt giờ mở cửa"));
        boolean service = s.isWashEnabled() || s.isDryEnabled() || s.isWashDryEnabled() || s.isLaundryServiceEnabled();
        checks.add(new ReadinessCheck("SERVICE_ENABLED", service, service ? "Có dịch vụ đang bật" : "Chưa bật dịch vụ nào"));
        Integer priced = jdbc.queryForObject("select count(*) from machines where admin_status = 'ACTIVE' and deployment_status = 'ACTIVE'"
                        + " and price_vnd is not null",
                Integer.class);
        checks.add(new ReadinessCheck("PRICED_MACHINE", priced != null && priced > 0,
                priced != null && priced > 0 ? priced + " máy đã có giá" : "Chưa có máy nào có giá"));
        Integer online = jdbc.queryForObject("select count(*) from machines m join devices d on d.machine_id = m.id\n"
                + "where m.admin_status = 'ACTIVE' and m.deployment_status = 'ACTIVE' and d.link_state = 'BOUND' and d.online\n",
                Integer.class);
        checks.add(new ReadinessCheck("ONLINE_MACHINE", online != null && online > 0,
                online != null && online > 0 ? online + " máy đang online" : "Chưa có máy nào online"));
        boolean allOk = true;
        for (ReadinessCheck check : checks) {
            if (!check.isOk()) {
                allOk = false;
                break;
            }
        }
        return new Readiness(allOk, checks);
    }

    public void requireReady() {
        Readiness r = readiness();
        if (!r.isReady()) {
            List<String> failed = new ArrayList<>();
            for (ReadinessCheck c : r.getChecks()) {
                if (!c.isOk()) {
                    failed.add(c.getMessage());
                }
            }
            throw new BusinessException(ErrorCode.STORE_NOT_READY, ErrorCode.STORE_NOT_READY.message(),
                    Map.of("checks", failed));
        }
    }

    public StoreDtos.PublicStore publicView() {
        StoreSettings s = settings();
        StoreCalendar cal = calendar();
        StoreDtos.Readiness readiness = readiness();
        return new StoreDtos.PublicStore(s.getName(), s.getAddress(), s.getPhone(), s.getTimezone(),
                s.isWashEnabled(), s.isDryEnabled(), s.isWashDryEnabled(), s.isLaundryServiceEnabled(),
                readiness.isReady(), cal.isOpen(clock.instant()), hours(StoreHour.Kind.OPEN), upcomingClosures(),
                s.getMaxAdvanceBookingHours(), s.getDepositPercent(), s.getGraceMinutes(),
                s.getStartWindowMinutes(), s.getRescheduleBeforeMinutes(),
                s.getKioskMaxWaitMinutes(), s.isCheckoutRewardEnabled() ? s.getCheckoutRewardVnd() : 0,
                s.getVoucherMinOrderVnd(), s.getDepositRoundingVnd(), MIN_PAYMENT_VND,
                s.getUnloadMinutes(), s.getTransferMinutes(), s.getLostItemDisposeDays(),
                s.getViolationThreshold(), s.getViolationWindowDays(), s.getViolationPenaltyDays(), onlyOffline(readiness));
    }

    /** Mọi điều kiện đều đạt trừ việc có máy đang kết nối (L5-18). */
    static boolean onlyOffline(StoreDtos.Readiness readiness) {
        boolean offline = false;
        for (StoreDtos.ReadinessCheck check : readiness.getChecks()) {
            if (check.isOk()) continue;
            if (!"ONLINE_MACHINE".equals(check.getKey())) return false;
            offline = true;
        }
        return offline;
    }

    /** Khóa lịch dùng chung với luồng đặt đơn (BookingSupport.lockSchedule): đơn đang đặt dở phải xong trước khi kiểm. */
    private void lockSchedule() {
        jdbc.queryForObject("select pg_advisory_xact_lock(424242)", Object.class);
    }

    /** Đơn giặt hộ chưa gửi đồ có khung giờ gửi chạm khoảng nghỉ (đơn giặt hộ không giữ máy nên ordersOutside không thấy). */
    private List<String> dropOffsWithin(Instant startsAt, Instant endsAt) {
        return jdbc.queryForList("select o.code from laundry_jobs j join orders o on o.id = j.order_id\n"
                        + "where j.stage = 'AWAITING_DROP_OFF' and o.status in ('HOLD', 'CONFIRMED')\n"
                        + "  and o.scheduled_start_at < ? and j.drop_off_deadline_at > ?\n", String.class,
                java.sql.Timestamp.from(endsAt), java.sql.Timestamp.from(startsAt));
    }

    /**
     * Đơn đang mở mà khoảng giữ máy (tới hết phần lấy đồ) không còn nằm trong giờ mở cửa.
     * Khoảng giữ máy kết thúc bằng phần dọn máy; phần dọn được phép sau giờ đóng cửa.
     */
    private List<String> ordersOutside(StoreCalendar cal) {
        Instant now = clock.instant();
        List<Object[]> rows = jdbc.query("select o.code, r.starts_at, r.ends_at,"
                + " coalesce((o.policy_snapshot->>'cleanupMinutes')::int, 0)\n"
                + "from machine_reservations r\n"
                + "join order_legs l on l.reservation_id = r.id\n"
                + "join orders o on o.id = l.order_id\n"
                + "where r.active and r.ends_at > ? and o.status in ('HOLD', 'CONFIRMED', 'IN_PROGRESS')\n"
                + "  and l.status in ('SCHEDULED', 'ACTIVATED')\n", new RowMapper<Object[]>() {
            @Override
            public Object[] mapRow(ResultSet rs, int rowNum) throws SQLException {
                return new Object[]{rs.getString(1), rs.getTimestamp(2).toInstant(),
                        rs.getTimestamp(3).toInstant(), rs.getInt(4)};
            }
        }, java.sql.Timestamp.from(now));
        // Mã đơn không còn nằm trọn trong giờ mở cửa, bỏ trùng (giữ lần xuất hiện đầu) rồi sắp tăng dần.
        Set<String> codes = new LinkedHashSet<>();
        for (Object[] r : rows) {
            Instant start = (Instant) r[1];
            Instant pickupEnd = ((Instant) r[2]).minusSeconds(60L * (int) r[3]);
            if (!cal.fitsOpen(start, pickupEnd)) {
                codes.add((String) r[0]);
            }
        }
        List<String> broken = new ArrayList<>(codes);
        Collections.sort(broken);
        return broken;
    }

    private static void validateSlots(List<HourSlot> slots) {
        for (HourSlot slot : slots) {
            if (!slot.getClosesAt().isAfter(slot.getOpensAt())) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Giờ đóng cửa phải sau giờ mở cửa. Muốn mở tới nửa đêm, chọn 23:59");
            }
        }
        for (int i = 0; i < slots.size(); i++) {
            for (int j = i + 1; j < slots.size(); j++) {
                HourSlot a = slots.get(i), b = slots.get(j);
                if (a.getDayOfWeek() == b.getDayOfWeek() && a.getOpensAt().isBefore(b.getClosesAt()) && b.getOpensAt().isBefore(a.getClosesAt())) {
                    throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Các khung giờ trong cùng một ngày bị chồng nhau");
                }
            }
        }
    }
}
