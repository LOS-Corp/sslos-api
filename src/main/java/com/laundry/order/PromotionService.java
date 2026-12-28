package com.laundry.order;

import com.laundry.audit.AuditService;
import com.laundry.common.Money;
import com.laundry.common.Reasons;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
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
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Mã khuyến mãi chủ cửa hàng tạo (quyết định 04/12/2026). Khách nhập ở cùng ô mã giảm giá với mã thưởng check-out;
 * {@link VoucherService#apply} tìm mã thưởng trước, không có thì tìm ở đây.
 * <ul>
 *   <li>Giảm theo số tiền cố định, hoặc theo % tổng đơn (làm tròn xuống trăm đồng), có thể giới hạn mức giảm tối đa.</li>
 *   <li>Hiệu lực từ đầu ngày bắt đầu tới hết ngày kết thúc (giờ cửa hàng); tạm dừng thì không nhận.</li>
 *   <li>Giới hạn tổng số lượt và số lượt mỗi khách (tài khoản hoặc số điện thoại của đơn); đơn tối thiểu.</li>
 *   <li>Lượt dùng tính từ lúc áp mã cho đơn; bỏ mã hoặc đơn hủy được trả mã thì trả lại lượt.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class PromotionService {

    static final int CODE_MIN = 4;
    static final int CODE_MAX = 12;

    private final PromotionRepository promotions;
    private final PromotionRedemptionRepository redemptions;
    private final UserRepository users;
    private final StoreService store;
    private final AuditService audit;
    private final JdbcTemplate jdbc;
    private final QrCodes codes;
    private final Clock clock;

    /** Trạng thái hiển thị cho chủ cửa hàng. */
    public enum State { SCHEDULED, RUNNING, PAUSED, EXHAUSTED, ENDED }

    // ==================================================================================
    // Dùng mã (gọi từ VoucherService, trong giao dịch áp mã của đơn)
    // ==================================================================================

    /** Mã khuyến mãi theo mã đã chuẩn hoá, đã khóa; null nếu không có. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Promotion lockByCode(String code) {
        Optional<Promotion> found = promotions.lockByCode(code);
        return found.isPresent() ? found.get() : null;
    }

    /**
     * Kiểm tra mã dùng được cho đơn và trả số tiền giảm (chưa trừ phần còn phải trả tối thiểu, VoucherService lo).
     * Ném lỗi kèm lý do cho khách nếu không dùng được.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public long discountFor(Order o, Promotion p) {
        StoreSettings s = store.settings();
        Instant now = clock.instant();
        String shown = p.getCode();
        // Hết hạn trước tạm dừng, như trạng thái chủ cửa hàng thấy: mã đã kết thúc thì không dùng lại được (HT7-12).
        if (!now.isBefore(p.getEndsAt())) throw invalid("Mã " + shown + " đã hết hạn");
        if (!p.isActive()) throw invalid("Mã " + shown + " đang tạm dừng");
        if (now.isBefore(p.getStartsAt())) {
            throw invalid("Mã " + shown + " có hiệu lực từ " + day(p.getStartsAt(), s.zone()));
        }
        if (p.getMaxUses() != null && redemptions.countByPromotionId(p.getId()) >= p.getMaxUses()) {
            throw invalid("Mã " + shown + " đã hết lượt dùng");
        }
        String phone = phoneOf(o);
        if (o.getCustomerId() == null && phone == null) {
            throw invalid("Mã khuyến mãi cần số điện thoại hoặc tài khoản của đơn");
        }
        if (usedBy(p.getId(), o.getCustomerId(), phone) >= p.getPerCustomerLimit()) {
            throw invalid(p.getPerCustomerLimit() == 1 ? "Bạn đã dùng mã " + shown + " rồi"
                    : "Bạn đã dùng mã " + shown + " đủ " + p.getPerCustomerLimit() + " lần");
        }
        if (o.getTotalAmount() < p.getMinOrderVnd()) {
            throw invalid("Mã " + shown + " áp dụng cho đơn từ " + Money.format(p.getMinOrderVnd()));
        }
        return rawDiscount(p, o.getTotalAmount());
    }

    /**
     * Số tiền giảm theo mã cho tổng đơn {@code total}: % làm tròn xuống trăm đồng, không quá mức tối đa; mã theo số
     * tiền không giảm quá tổng đơn (UAT OWN-07). VoucherService còn chừa phần phải trả tối thiểu.
     */
    static long rawDiscount(Promotion p, long total) {
        if (p.getDiscountType() == Promotion.DiscountType.AMOUNT) return Math.min(p.getAmountVnd(), Math.max(total, 0));
        long d = total * p.getPercent() / 100 / 100 * 100;
        if (p.getMaxDiscountVnd() != null) d = Math.min(d, p.getMaxDiscountVnd());
        return d;
    }

    /** Ghi một lượt dùng mã cho đơn. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void redeem(Order o, Promotion p, long discount) {
        PromotionRedemption r = new PromotionRedemption();
        r.setPromotionId(p.getId());
        r.setOrderId(o.getId());
        r.setCustomerId(o.getCustomerId());
        r.setPhone(phoneOf(o));
        r.setDiscountAmount(discount);
        r.setRedeemedAt(clock.instant());
        redemptions.saveAndFlush(r);
    }

    /** Trả lại lượt của đơn (bỏ mã, hoặc đơn hủy được trả mã). False nếu đơn không còn giữ lượt nào. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean release(Order o) {
        Optional<PromotionRedemption> r = redemptions.findByOrderId(o.getId());
        if (!r.isPresent()) return false;
        redemptions.delete(r.get());
        redemptions.flush();
        return true;
    }

    /** Đọc sẵn nhiều khuyến mãi một lần: trong cùng giao dịch, {@link #codeOf} sau đó không đọc lại từng cái. */
    void load(java.util.Collection<UUID> promotionIds) {
        promotions.findAllById(promotionIds);
    }

    /** Mã hiển thị (null nếu không có). */
    @Transactional(readOnly = true)
    public String codeOf(UUID promotionId) {
        if (promotionId == null) return null;
        Optional<Promotion> p = promotions.findById(promotionId);
        return p.isPresent() ? p.get().getCode() : null;
    }

    /** Số điện thoại của đơn: số nhập ở kiosk, không có thì số của tài khoản. */
    private String phoneOf(Order o) {
        if (o.getGuestPhone() != null) return o.getGuestPhone();
        if (o.getCustomerId() == null) return null;
        Optional<User> u = users.findById(o.getCustomerId());
        return u.isPresent() ? u.get().getPhone() : null;
    }

    private long usedBy(UUID promotionId, UUID customerId, String phone) {
        Long n = jdbc.queryForObject("select count(*) from promotion_redemptions\n"
                + "where promotion_id = ? and (customer_id = ? or phone = ? or phone = ?)", Long.class, promotionId, customerId, phone,
                phone == null ? null : codes.phoneMark(promotionId, phone));
        return n == null ? 0 : n;
    }

    // ==================================================================================
    // Chủ cửa hàng
    // ==================================================================================

    @Transactional(readOnly = true)
    public List<PromotionView> list() {
        final Map<UUID, long[]> usage = new HashMap<>();
        jdbc.query("select r.promotion_id, " + USAGE_COLUMNS + " from promotion_redemptions r join orders o on o.id = r.order_id\n"
                + "group by r.promotion_id", new RowCallbackHandler() {
            @Override
            public void processRow(ResultSet rs) throws SQLException {
                usage.put(rs.getObject(1, UUID.class), new long[]{rs.getLong(2), rs.getLong(3), rs.getLong(4)});
            }
        });
        ZoneId zone = store.settings().zone();
        Instant now = clock.instant();
        List<PromotionView> out = new ArrayList<>();
        for (Promotion p : promotions.findAllByOrderByCreatedAtDesc()) {
            long[] u = usage.get(p.getId());
            out.add(view(p, u == null ? 0 : u[0], u == null ? 0 : u[1], u == null ? 0 : u[2], zone, now));
        }
        return out;
    }

    @Transactional
    public PromotionView create(CreateBody body) {
        String reason = Reasons.require(body.getReason());
        String code = VoucherService.normalize(body.getCode());
        if (code.length() < CODE_MIN || code.length() > CODE_MAX) {
            throw invalid("Mã gồm " + CODE_MIN + "-" + CODE_MAX + " chữ hoặc số");
        }
        if (code.startsWith(VoucherService.CHECKOUT_PREFIX)) {
            throw invalid("Mã bắt đầu bằng " + VoucherService.CHECKOUT_PREFIX + " dành cho mã thưởng check-out; chọn mã khác");
        }
        if (promotions.existsByCode(code)) throw new BusinessException(ErrorCode.CONFLICT, "Mã " + code + " đã có");
        ZoneId zone = store.settings().zone();
        if (body.getTerms().getEndDate().isBefore(LocalDate.now(clock.withZone(zone)))) {
            throw invalid("Ngày kết thúc đã qua");
        }
        Promotion p = new Promotion();
        p.setCode(code);
        p.setCreatedBy(Actor.userIdOrNull());
        apply(p, body.getTerms(), zone, 0);
        promotions.saveAndFlush(p);
        audit.user("PROMOTION_CREATED", "promotion", p.getId().toString(), reason, null, snapshot(p));
        return view(p, 0, 0, 0, zone, clock.instant());
    }

    /** Sửa điều kiện (không đổi mã). Đơn đã dùng mã giữ số tiền đã giảm. */
    @Transactional
    public PromotionView update(UUID id, UpdateBody body) {
        String reason = Reasons.require(body.getReason());
        Promotion p = get(id);
        BusinessException.requireFresh(body.getExpectedVersion(), p.getVersion());
        Map<String, Object> before = snapshot(p);
        long used = redemptions.countByPromotionId(id);
        ZoneId zone = store.settings().zone();
        apply(p, body.getTerms(), zone, used);
        promotions.saveAndFlush(p);
        audit.user("PROMOTION_CHANGED", "promotion", id.toString(), reason, before, snapshot(p));
        return view(id, zone);
    }

    /** Tạm dừng / chạy lại. */
    @Transactional
    public PromotionView setActive(UUID id, ActiveBody body) {
        String reason = Reasons.require(body.getReason());
        Promotion p = get(id);
        if (p.isActive() != body.isActive()) {
            p.setActive(body.isActive());
            promotions.saveAndFlush(p);
            audit.user(body.isActive() ? "PROMOTION_RESUMED" : "PROMOTION_PAUSED", "promotion", id.toString(), reason,
                    Map.of("active", !body.isActive()), Map.of("active", body.isActive()));
        }
        return view(id, store.settings().zone());
    }

    private void apply(Promotion p, Terms t, ZoneId zone, long used) {
        String name = t.getName() == null ? "" : t.getName().strip();
        if (name.isEmpty()) throw invalid("Nhập tên chương trình");
        if (t.getEndDate().isBefore(t.getStartDate())) throw invalid("Ngày kết thúc phải từ ngày bắt đầu trở đi");
        if (t.getMaxUses() != null && t.getMaxUses() < used) {
            throw invalid("Mã đã được dùng " + used + " lượt; tổng số lượt không nhỏ hơn số đó");
        }
        p.setName(name);
        p.setDiscountType(t.getType());
        if (t.getType() == Promotion.DiscountType.AMOUNT) {
            if (t.getAmountVnd() == null || t.getAmountVnd() < 1000) throw invalid("Số tiền giảm từ 1.000 đ");
            if (t.getAmountVnd() > Money.MAX_PROMOTION_AMOUNT_VND) throw invalid(Money.MAX_PROMOTION_AMOUNT_MESSAGE);
            p.setAmountVnd(t.getAmountVnd());
            p.setPercent(null);
            p.setMaxDiscountVnd(null);
        } else {
            if (t.getPercent() == null || t.getPercent() < 1 || t.getPercent() > 100) throw invalid("Phần trăm giảm 1-100");
            if (t.getMaxDiscountVnd() != null && t.getMaxDiscountVnd() < 1000) throw invalid("Mức giảm tối đa từ 1.000 đ");
            if (t.getMaxDiscountVnd() != null && t.getMaxDiscountVnd() > Money.MAX_PROMOTION_AMOUNT_VND) {
                throw invalid("Mức giảm tối đa không quá 1.000.000 đ");
            }
            p.setAmountVnd(null);
            p.setPercent(t.getPercent());
            p.setMaxDiscountVnd(t.getMaxDiscountVnd());
        }
        p.setMinOrderVnd(t.getMinOrderVnd());
        p.setStartsAt(t.getStartDate().atStartOfDay(zone).toInstant());
        p.setEndsAt(t.getEndDate().plusDays(1).atStartOfDay(zone).toInstant());
        p.setMaxUses(t.getMaxUses());
        p.setPerCustomerLimit(t.getPerCustomerLimit());
    }

    private PromotionView view(UUID id, ZoneId zone) {
        Promotion p = get(id);
        long[] u = jdbc.queryForObject("select " + USAGE_COLUMNS + " from promotion_redemptions r join orders o on o.id = r.order_id\n"
                + "where r.promotion_id = ?", new RowMapper<long[]>() {
            @Override
            public long[] mapRow(ResultSet rs, int rowNum) throws SQLException {
                return new long[]{rs.getLong(1), rs.getLong(2), rs.getLong(3)};
            }
        }, id);
        return view(p, u[0], u[1], u[2], zone, clock.instant());
    }

    /**
     * Lượt đã dùng (đơn đã thanh toán), lượt đang giữ (đơn HOLD chờ thanh toán) và tiền đã giảm trên các đơn đã thanh
     * toán (UAT B7b). Lượt đang giữ vẫn tính vào giới hạn số lượt; đơn hủy / hết giữ chỗ thì lượt được trả (xóa bản ghi).
     */
    private static final String USAGE_COLUMNS = "count(*) filter (where o.status <> 'HOLD'),\n"
            + "       count(*) filter (where o.status = 'HOLD'),\n"
            + "       coalesce(sum(r.discount_amount) filter (where o.status <> 'HOLD'), 0)\n";

    static PromotionView view(Promotion p, long used, long held, long discountVnd, ZoneId zone, Instant now) {
        State state;
        if (!now.isBefore(p.getEndsAt())) state = State.ENDED;
        else if (!p.isActive()) state = State.PAUSED;
        else if (now.isBefore(p.getStartsAt())) state = State.SCHEDULED;
        else if (p.getMaxUses() != null && used + held >= p.getMaxUses()) state = State.EXHAUSTED;
        else state = State.RUNNING;
        return new PromotionView(p.getId(), p.getCode(), p.getName(), p.getDiscountType(), p.getAmountVnd(),
                p.getPercent(), p.getMaxDiscountVnd(), p.getMinOrderVnd(), LocalDate.ofInstant(p.getStartsAt(), zone),
                LocalDate.ofInstant(p.getEndsAt(), zone).minusDays(1), p.getMaxUses(), p.getPerCustomerLimit(),
                p.isActive(), state, used, held, discountVnd, p.getCreatedAt(), p.getVersion());
    }

    private static Map<String, Object> snapshot(Promotion p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", p.getCode());
        m.put("name", p.getName());
        m.put("type", p.getDiscountType());
        m.put("amountVnd", p.getAmountVnd());
        m.put("percent", p.getPercent());
        m.put("maxDiscountVnd", p.getMaxDiscountVnd());
        m.put("minOrderVnd", p.getMinOrderVnd());
        m.put("startsAt", p.getStartsAt());
        m.put("endsAt", p.getEndsAt());
        m.put("maxUses", p.getMaxUses());
        m.put("perCustomerLimit", p.getPerCustomerLimit());
        m.put("active", p.isActive());
        return m;
    }

    private Promotion get(UUID id) {
        Optional<Promotion> p = promotions.findById(id);
        if (!p.isPresent()) throw BusinessException.notFound("mã khuyến mãi");
        return p.get();
    }

    private static String day(Instant at, ZoneId zone) {
        return DateTimeFormatter.ofPattern("dd/MM/yyyy").withZone(zone).format(at);
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(ErrorCode.VALIDATION_FAILED, message);
    }

    // ==================================================================================
    // API
    // ==================================================================================

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class PromotionView {
        private final UUID id;
        private final String code;
        private final String name;
        private final Promotion.DiscountType type;
        private final Long amountVnd;
        private final Integer percent;
        private final Long maxDiscountVnd;
        private final long minOrderVnd;
        /** Ngày bắt đầu / kết thúc (gồm cả ngày đó), giờ cửa hàng. */
        private final LocalDate startDate;
        private final LocalDate endDate;
        private final Integer maxUses;
        private final int perCustomerLimit;
        private final boolean active;
        private final State state;
        /** Lượt đã dùng (đơn đã thanh toán), lượt đang giữ cho đơn chờ thanh toán, tiền đã giảm trên đơn đã thanh toán. */
        private final long usedCount;
        private final long heldCount;
        private final long discountVnd;
        private final Instant createdAt;
        /** Gửi lại ở {@code expectedVersion} khi sửa. */
        private final long version;

        public PromotionView(UUID id, String code, String name, Promotion.DiscountType type, Long amountVnd, Integer percent, Long maxDiscountVnd, long minOrderVnd, LocalDate startDate, LocalDate endDate, Integer maxUses, int perCustomerLimit, boolean active, State state, long usedCount, long heldCount, long discountVnd, Instant createdAt, long version) {
            this.id = id;
            this.code = code;
            this.name = name;
            this.type = type;
            this.amountVnd = amountVnd;
            this.percent = percent;
            this.maxDiscountVnd = maxDiscountVnd;
            this.minOrderVnd = minOrderVnd;
            this.startDate = startDate;
            this.endDate = endDate;
            this.maxUses = maxUses;
            this.perCustomerLimit = perCustomerLimit;
            this.active = active;
            this.state = state;
            this.usedCount = usedCount;
            this.heldCount = heldCount;
            this.discountVnd = discountVnd;
            this.createdAt = createdAt;
            this.version = version;
        }
    }

    /** Điều kiện của mã (dùng chung khi tạo và sửa). */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static class Terms {
        @NotBlank
        @Size(max = 80)
        private final String name;
        @NotNull
        private final Promotion.DiscountType type;
        /** AMOUNT: số tiền giảm. */
        private final Long amountVnd;
        /** PERCENT: phần trăm giảm và mức giảm tối đa (null = không giới hạn). */
        private final Integer percent;
        private final Long maxDiscountVnd;
        @Min(0)
        private final long minOrderVnd;
        @NotNull
        private final LocalDate startDate;
        @NotNull
        private final LocalDate endDate;
        /** null = không giới hạn tổng số lượt. */
        @Min(1)
        private final Integer maxUses;
        @Min(1)
        @Max(100)
        private final int perCustomerLimit;

        public Terms(String name, Promotion.DiscountType type, Long amountVnd, Integer percent, Long maxDiscountVnd, long minOrderVnd, LocalDate startDate, LocalDate endDate, Integer maxUses, int perCustomerLimit) {
            this.name = name;
            this.type = type;
            this.amountVnd = amountVnd;
            this.percent = percent;
            this.maxDiscountVnd = maxDiscountVnd;
            this.minOrderVnd = minOrderVnd;
            this.startDate = startDate;
            this.endDate = endDate;
            this.maxUses = maxUses;
            this.perCustomerLimit = perCustomerLimit;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class CreateBody {
        @NotBlank
        @Size(max = 20)
        private final String code;
        @Valid
        @NotNull
        private final Terms terms;
        @NotBlank
        private final String reason;

        public CreateBody(String code, Terms terms, String reason) {
            this.code = code;
            this.terms = terms;
            this.reason = reason;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class UpdateBody {
        @Valid
        @NotNull
        private final Terms terms;
        @NotBlank
        private final String reason;
        /** Phiên bản mã đã đọc; lệch với hiện tại thì từ chối lưu. Null: không kiểm. */
        private final Long expectedVersion;

        public UpdateBody(Terms terms, String reason, Long expectedVersion) {
            this.terms = terms;
            this.reason = reason;
            this.expectedVersion = expectedVersion;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ActiveBody {
        private final boolean active;
        @NotBlank
        private final String reason;

        public ActiveBody(boolean active, String reason) {
            this.active = active;
            this.reason = reason;
        }
    }

    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Chủ cửa hàng · Mã khuyến mãi")
    public static class OwnerController {
        private final PromotionService service;

        @GetMapping("/api/owner/promotions")
        @Operation(summary = "Mã khuyến mãi, mới tạo trước; kèm số lượt đã dùng và tổng tiền đã giảm")
        public List<PromotionView> list() {
            return service.list();
        }

        @PostMapping("/api/owner/promotions")
        @ResponseStatus(HttpStatus.CREATED)
        @Operation(summary = "Tạo mã khuyến mãi: giảm số tiền hoặc %, khoảng ngày, giới hạn lượt, đơn tối thiểu")
        public PromotionView create(@Valid @RequestBody CreateBody body) {
            return service.create(body);
        }

        @PutMapping("/api/owner/promotions/{id}")
        @Operation(summary = "Sửa điều kiện mã khuyến mãi (không đổi mã); đơn đã dùng giữ số tiền đã giảm")
        public PromotionView update(@PathVariable UUID id, @Valid @RequestBody UpdateBody body) {
            return service.update(id, body);
        }

        @PutMapping("/api/owner/promotions/{id}/active")
        @Operation(summary = "Tạm dừng / chạy lại mã khuyến mãi")
        public PromotionView setActive(@PathVariable UUID id, @Valid @RequestBody ActiveBody body) {
            return service.setActive(id, body);
        }
    }
}
