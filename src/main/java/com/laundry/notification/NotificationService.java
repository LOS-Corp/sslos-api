package com.laundry.notification;

import com.laundry.common.Money;
import com.laundry.machine.Machine;
import com.laundry.order.BookingSupport;
import com.laundry.order.Order;
import com.laundry.order.QrCodes;
import com.laundry.realtime.RealtimePublisher;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import com.laundry.user.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Thông báo cho khách có tài khoản (§17): mỗi thông báo một dòng trong app (IN_APP) và một email (EMAIL, gửi qua SMTP tới
 * email tài khoản). Khách vãng lai không nhận thông báo: tra cứu đơn bằng QR hoặc mã đơn + số điện thoại. Không có SMS.
 * Mỗi thông báo một dedupe_key, gọi lại không tạo trùng; nhắc lịch là dòng có scheduled_at trong tương lai.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class NotificationService {

    /** Số lần thử gửi một email trước khi đánh dấu FAILED; giữa các lần chờ RETRY_MINUTES x số lần đã thử. */
    static final int MAX_EMAIL_ATTEMPTS = 3;
    static final long RETRY_MINUTES = 5;
    /** Cạnh ảnh vé QR; thư hiện 220px, ảnh lớn hơn để nét trên màn điện thoại. */
    private static final int TICKET_PIXELS = 660;

    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm dd/MM").withZone(ZoneId.of("Asia/Ho_Chi_Minh"));

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.of("Asia/Ho_Chi_Minh"));

    private final NotificationRepository repository;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final EmailSender email;
    private final QrCodes qr;
    private final UserRepository users;
    private final RealtimePublisher realtime;
    private final BookingSupport booking;

    /** Mức độ của tin vận hành (payload.severity): web tô màu theo mức. */
    public static final String HIGH = "HIGH";
    public static final String MEDIUM = "MEDIUM";
    public static final String INFO = "INFO";

    /** Nhắc khách tới check-in; lúc gửi còn xét lại đơn ({@link #heldBack}). */
    private static final List<Notification.Type> REMINDERS = List.of(Notification.Type.REMIND_BEFORE_START,
            Notification.Type.REMIND_AT_START, Notification.Type.GRACE_ENDING);

    /** Thứ tự chọn đường dẫn khi một tài khoản có nhiều vai: vai quản lý rộng hơn trước. */
    private static final List<Role> LINK_PRIORITY = List.of(Role.ADMIN, Role.OWNER, Role.STAFF);

    /** Địa chỉ web khách cho nút trong email; trống thì email không có nút. */
    private String customerWebUrl = "";

    @Value("${app.customer-web-url:}")
    void setCustomerWebUrl(String url) {
        String u = url == null ? "" : url.trim();
        customerWebUrl = u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
    }

    /** Xếp một thông báo (trong app + email) cho khách có tài khoản; trùng dedupeKey thì bỏ qua; không có tài khoản thì thôi. */
    @Transactional
    public void enqueue(Notification.Type type, UUID orderId, UUID userId, String title, String body,
                        Instant at, String dedupeKey) {
        if (userId == null) return;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("title", title);
        payload.put("body", body);
        String json = mapper.writeValueAsString(payload);
        Timestamp when = Timestamp.from(at == null ? clock.instant() : at);
        insert(userId, orderId, type, Notification.Channel.IN_APP, json, when, dedupeKey);
        insert(userId, orderId, type, Notification.Channel.EMAIL, json, when, dedupeKey + ":email");
    }

    private void insert(UUID userId, UUID orderId, Notification.Type type, Notification.Channel channel, String json,
                        Timestamp when, String dedupeKey) {
        jdbc.update("insert into notifications (id, user_id, order_id, type, channel, payload, scheduled_at, dedupe_key)\n"
                + "values (?, ?, ?, ?, ?, cast(? as jsonb), ?, ?) on conflict (dedupe_key) do nothing\n",
                UUID.randomUUID(), userId, orderId, type.name(), channel.name(), json, when, dedupeKey);
    }

    /**
     * Tin vận hành cho mọi tài khoản đang hoạt động có ít nhất một vai trong {@code roles}: mỗi tài khoản một dòng trong
     * app (không email), hiện ngay; {@code dedupeKey} theo sự việc, gọi lại không tạo trùng. Gọi sau khi trạng thái đã ghi,
     * trong cùng transaction: rollback thì tin cũng không còn; commit xong mới báo {@code /topic/staff-inbox}.
     */
    @Transactional
    public void notifyRole(Set<Role> roles, Notification.Type type, String title, String body, String link,
                           String severity, String dedupeKey) {
        Map<Role, String> linkByRole = new EnumMap<>(Role.class);
        for (Role r : roles) linkByRole.put(r, link);
        notifyRoles(linkByRole, type, title, body, severity, dedupeKey);
    }

    /**
     * Như {@link #notifyRole} nhưng mỗi vai một đường dẫn (nhân viên và chủ cửa hàng mở hai màn khác nhau cho cùng một
     * máy). Tài khoản nhiều vai nhận một tin, đường dẫn của vai đứng trước trong {@link #LINK_PRIORITY}.
     */
    @Transactional
    public void notifyRoles(Map<Role, String> linkByRole, Notification.Type type, String title, String body,
                            String severity, String dedupeKey) {
        if (linkByRole.isEmpty()) return;
        Map<UUID, Role> recipients = new LinkedHashMap<>();
        for (Object[] row : users.activeWithRoles(linkByRole.keySet())) {
            UUID id = (UUID) row[0];
            Role role = (Role) row[1];
            Role chosen = recipients.get(id);
            if (chosen == null || LINK_PRIORITY.indexOf(role) < LINK_PRIORITY.indexOf(chosen)) recipients.put(id, role);
        }
        // Người vừa thao tác không tự nhận tin về việc mình làm (tài khoản kiêm nhiều vai, ví dụ admin kiêm chủ cửa hàng).
        recipients.remove(Actor.userIdOrNull());
        if (recipients.isEmpty()) return;
        Timestamp now = Timestamp.from(clock.instant());
        int added = 0;
        for (Map.Entry<UUID, Role> e : recipients.entrySet()) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("title", title);
            payload.put("body", body);
            payload.put("link", linkByRole.get(e.getValue()));
            payload.put("severity", severity);
            added += jdbc.update("insert into notifications (id, user_id, type, channel, payload, scheduled_at, status,"
                    + " sent_at, attempts, dedupe_key)\n"
                    + "values (?, ?, ?, ?, cast(? as jsonb), ?, ?, ?, 1, ?) on conflict (dedupe_key) do nothing\n",
                    UUID.randomUUID(), e.getKey(), type.name(), Notification.Channel.IN_APP.name(),
                    mapper.writeValueAsString(payload), now, Notification.Status.SENT.name(), now,
                    dedupeKey + ":" + e.getKey());
        }
        if (added > 0) realtime.staffInbox(type.name());
    }

    /** Màn máy theo vai: chủ cửa hàng mở chi tiết máy, nhân viên mở màn máy của ca. */
    public static Map<Role, String> machineLinks(String machineCode) {
        Map<Role, String> links = new EnumMap<>(Role.class);
        links.put(Role.OWNER, "/admin/machines/" + machineCode);
        links.put(Role.STAFF, "/operations/machines");
        return links;
    }

    /**
     * (1) Máy vừa chuyển sang Lỗi do bo báo: nhân viên và chủ cửa hàng. Gọi sau khi đã ghi trạng thái và giờ đổi trạng thái;
     * {@code extra} là câu nói thêm về lượt đang chạy (có thể trống).
     */
    @Transactional
    public void machineFault(Machine m, String error, String extra) {
        Instant at = m.getStatusChangedAt() == null ? clock.instant() : m.getStatusChangedAt();
        notifyRoles(machineLinks(m.getCode()), Notification.Type.MACHINE_FAULT, "Máy " + m.getCode() + " báo lỗi",
                "Bo mạch báo lỗi" + (error == null || error.isBlank() ? "" : ": " + error) + ", lúc " + TIME.format(at) + "."
                        + (extra == null || extra.isBlank() ? "" : " " + extra),
                HIGH, "machine-fault:" + m.getId() + ":" + at.getEpochSecond());
    }

    /** Số tin trong app chưa đọc của một tài khoản (chuông ở web quản lý). */
    public long unreadCount(UUID userId) {
        return repository.unread(userId, clock.instant());
    }

    /** Tin chỉ có một lần trong đời đơn cho mỗi loại (hoặc mỗi giờ hẹn {@code at}); việc lặp lại được thì dùng bản có event. */
    public void order(Order o, Notification.Type type, String title, String body, Instant at) {
        order(o, type, title, body, at, null);
    }

    /**
     * {@code event} nói rõ sự việc (lượt nào, lần nào): cùng loại tin nhưng khác sự việc thì gửi đủ, cùng sự việc gọi lại
     * thì không trùng (UAT G2).
     */
    public void order(Order o, Notification.Type type, String title, String body, Instant at, String event) {
        enqueue(type, o.getId(), o.getCustomerId(), title, body, at, "order:" + o.getId() + ":" + type
                + (at == null ? "" : ":" + at.getEpochSecond()) + (event == null ? "" : ":" + event));
    }

    /** " Đã nhận 6.000 đ, còn 24.000 đ." cho đơn đặt trước; đơn kiosk đã có tin "Đã thanh toán" riêng (UAT CU2-11). */
    private static String paidLine(Order o) {
        if (o.getChannel() != Order.Channel.APP || o.getPaidAmount() <= 0) return "";
        return " Đã nhận " + Money.format(o.getPaidAmount())
                + (o.remainingAmount() > 0 ? ", còn " + Money.format(o.remainingAmount()) : "") + ".";
    }

    /** Trả nốt xong (tự giặt, giặt hộ). Khóa kèm số tiền: phí lưu tủ phát sinh rồi trả tiếp thì vẫn có tin mới. */
    public void paidInFull(Order o) {
        enqueue(Notification.Type.PAYMENT_RECEIVED, o.getId(), o.getCustomerId(), "Đã trả đủ tiền",
                "Đơn " + o.getCode() + ": đã nhận đủ " + Money.format(o.getPaidAmount()) + ".", null,
                "order:" + o.getId() + ":PAID_IN_FULL:" + o.getPaidAmount());
    }

    /** Check-in lượt đặt trước. Chỉ trong app, không email: khách đang đứng ở máy và chỉ có vài phút để bấm START. */
    public void checkedIn(Order o, String machineCode, Instant startBefore) {
        if (o.getCustomerId() == null || o.getChannel() != Order.Channel.APP) return;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("title", "Check-in thành công");
        payload.put("body", "Đơn " + o.getCode() + ": máy " + machineCode + " đã sẵn sàng, bấm START trước "
                + TIME.format(startBefore) + ".");
        insert(o.getCustomerId(), o.getId(), Notification.Type.ORDER_CONFIRMED, Notification.Channel.IN_APP,
                mapper.writeValueAsString(payload), Timestamp.from(clock.instant()), "order:" + o.getId() + ":CHECKED_IN");
    }

    /** Đặt / thanh toán thành công + nhắc trước T 30', đúng T, ân hạn còn 5' (đơn đặt trước, §7.6). */
    public void confirmed(Order o) {
        order(o, Notification.Type.ORDER_CONFIRMED, "Đặt lượt thành công",
                "Đơn " + o.getCode() + " lúc " + HHMM.format(o.getScheduledStartAt()) + ". Đến kiosk quét QR để check-in."
                        + paidLine(o), null);
        remind(o);
    }

    /** Khách đổi giờ: báo giờ mới và đặt lại các nhắc lịch. */
    public void rescheduled(Order o) {
        order(o, Notification.Type.ORDER_CONFIRMED, "Đã đổi giờ", "Đơn " + o.getCode() + " chuyển sang "
                + HHMM.format(o.getScheduledStartAt()) + ". Đến kiosk quét QR để check-in." + paidLine(o), null, rescheduleKey(o));
        remind(o);
    }

    /** Lần đổi giờ thứ mấy: đổi đi rồi đổi về giờ cũ thì nhắc lịch (đã hủy ở lần trước) vẫn được tạo lại. */
    private static String rescheduleKey(Order o) {
        return o.getRescheduleCount() == 0 ? null : "R" + o.getRescheduleCount();
    }

    private void remind(Order o) {
        String event = rescheduleKey(o);
        if (o.getChannel() == Order.Channel.APP) {
            Instant t = o.getScheduledStartAt();
            Instant now = clock.instant();
            if (t.minusSeconds(1800).isAfter(now)) {
                order(o, Notification.Type.REMIND_BEFORE_START, "Còn 30 phút", "Đơn " + o.getCode()
                        + " bắt đầu lúc " + HHMM.format(t) + ".", t.minusSeconds(1800), event);
            }
            if (t.isAfter(now)) {
                order(o, Notification.Type.REMIND_AT_START, "Đến giờ rồi", "Mời bạn đến kiosk quét QR đơn "
                        + o.getCode() + ".", t, event);
            }
        }
        if (o.getCheckinDeadlineAt() != null && o.getCheckinDeadlineAt().minusSeconds(300).isAfter(clock.instant())) {
            order(o, Notification.Type.GRACE_ENDING, "Sắp hết giờ check-in", "Còn 5 phút để check-in đơn "
                    + o.getCode() + ".", o.getCheckinDeadlineAt().minusSeconds(300), event);
        }
    }

    /** Đơn đã check-in / hủy: bỏ các nhắc lịch chưa gửi. */
    @Transactional
    public void cancelReminders(UUID orderId) {
        repository.cancelPending(orderId, REMINDERS);
    }

    /**
     * Nhắc lịch không gửi lúc này (L7-01): đơn đã đóng thì hủy tin; đơn đang giữ vì máy lỗi thì để tin chờ, nên việc xử lý đơn ở mốc luôn
     * xong trước việc nhắc dù tác vụ nào chạy trước.
     */
    private boolean heldBack(Notification n) {
        if (n.getOrderId() == null || !REMINDERS.contains(n.getType())) return false;
        BookingSupport.Reminder next = booking.reminder(n.getOrderId());
        if (next == BookingSupport.Reminder.DROP) n.setStatus(Notification.Status.CANCELLED);
        return next == BookingSupport.Reminder.WAIT || next == BookingSupport.Reminder.DROP;
    }

    /** Máy dừng giữa chừng: bỏ nhắc "máy sắp xong" chưa gửi. */
    @Transactional
    public void cancelCycleReminders(UUID orderId) {
        repository.cancelPending(orderId, List.of(Notification.Type.CYCLE_ENDING));
    }

    /** Khách đã lấy đồ: bỏ nhắc "sắp hết giờ lấy đồ" chưa gửi. */
    @Transactional
    public void cancelUnloadReminders(UUID orderId) {
        repository.cancelPending(orderId, List.of(Notification.Type.UNLOAD_ENDING));
    }

    public org.springframework.data.domain.Page<Notification> inbox(UUID userId, int page, int size) {
        return inbox(userId, page, size, false);
    }

    /** {@code unreadOnly}: chỉ tin chưa đọc. */
    public org.springframework.data.domain.Page<Notification> inbox(UUID userId, int page, int size, boolean unreadOnly) {
        org.springframework.data.domain.PageRequest p = org.springframework.data.domain.PageRequest.of(Math.max(page, 0),
                Math.min(Math.max(size, 1), 100));
        return unreadOnly ? repository.unreadInbox(userId, p) : repository.inbox(userId, p);
    }

    @Transactional
    public void markRead(UUID id, UUID userId) {
        repository.markRead(id, userId, clock.instant());
    }

    @Transactional
    public void markAllRead(UUID userId, Instant upTo) {
        repository.markAllRead(userId, upTo, clock.instant());
    }

    /**
     * Cho hiện các tin trong app đã đến hạn, một giao dịch riêng: email chậm hay treo không giữ chân tin nào. App Android
     * tự đọc hộp này khi khách rời app nên đây cũng là kênh đẩy ra điện thoại. Email gửi riêng từng thư, xem
     * {@link #deliverEmail(UUID)}.
     */
    @Transactional
    public int deliverInApp() {
        List<Notification> due = repository.due(Notification.Channel.IN_APP, clock.instant());
        Instant now = clock.instant();
        int sent = 0;
        for (Notification n : due) {
            if (heldBack(n)) continue;
            n.setAttempts(n.getAttempts() + 1);
            n.setStatus(Notification.Status.SENT);
            n.setSentAt(now);
            sent++;
        }
        return sent;
    }

    /** Các email đến hạn, cũ trước. */
    @Transactional(readOnly = true)
    public List<UUID> dueEmails() {
        return repository.dueIds(Notification.Channel.EMAIL, clock.instant());
    }

    /**
     * Gửi một email qua SMTP (EMAIL_ENABLED=false thì chỉ ghi log) và ghi kết quả ngay; lỗi thì thử lại tối đa
     * MAX_EMAIL_ATTEMPTS lần. Mỗi thư một giao dịch: máy chủ tắt giữa chừng thì thư đã gửi không bị gửi lại.
     */
    @Transactional
    public void deliverEmail(UUID id) {
        Optional<Notification> found = repository.findById(id);
        if (!found.isPresent() || found.get().getStatus() != Notification.Status.PENDING) return; // vừa bị hủy
        Notification n = found.get();
        if (heldBack(n)) return;
        n.setAttempts(n.getAttempts() + 1);
        sendEmail(n, clock.instant());
    }

    /** Nút trong email: nhãn và đường dẫn trên web khách theo loại thông báo. */
    private static String[] action(Notification.Type type) {
        switch (type) {
            case WITHDRAWAL_UPDATED:
                return new String[]{"Mở ví", "/wallet"};
            case VOUCHER_ISSUED:
                return new String[]{"Xem mã giảm giá", "/vouchers"};
            case ISSUE_UPDATED:
                return new String[]{"Xem báo lỗi", "/issues"};
            default:
                return new String[]{"Xem đơn", "/orders"};
        }
    }

    /**
     * Vé QR cho thư báo đặt lượt / đổi giờ (vé check-in) và đặt giặt hộ (vé gửi đồ ở tủ). Tính lúc gửi nên mã vé không nằm
     * trong DB, và đơn đã hủy hay đã check-in trước khi thư đi thì không kèm vé. Giặt hộ đặt ngay tại kiosk: tủ đã mở,
     * không cần vé. Không vẽ được thì thư vẫn gửi, chỉ thiếu vé.
     */
    private EmailTicket ticket(Notification n) {
        if (n.getType() != Notification.Type.ORDER_CONFIRMED || n.getOrderId() == null) return null;
        List<String[]> found = jdbc.query("select o.code, o.service, o.channel, (select a.id from locker_assignments a\n"
                + "  where a.order_id = o.id and a.purpose = 'DROP_OFF' and a.active order by a.starts_at desc limit 1)\n"
                + "from orders o where o.id = ? and o.status = 'CONFIRMED'", new RowMapper<String[]>() {
                    @Override
                    public String[] mapRow(ResultSet rs, int i) throws SQLException {
                        return new String[]{rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)};
                    }
                }, n.getOrderId());
        if (found.isEmpty()) return null;
        String[] o = found.get(0);
        boolean laundry = Order.Service.LAUNDRY.name().equals(o[1]);
        if (laundry && (o[3] == null || Order.Channel.KIOSK.name().equals(o[2]))) return null;
        try {
            String token = laundry ? qr.lockerTicketToken(UUID.fromString(o[3])) : qr.orderToken(n.getOrderId());
            return new EmailTicket(laundry ? "Vé gửi đồ" : "Vé check-in", o[0], QrImage.png(token, TICKET_PIXELS));
        } catch (RuntimeException e) {
            log.warn("Cannot draw the QR ticket of order {}: {}", o[0], e.getMessage());
            return null;
        }
    }

    private void sendEmail(Notification n, Instant now) {
        List<String[]> found = jdbc.query("select email, full_name from users where id = ? and status = 'ACTIVE'",
                new RowMapper<String[]>() {
                    @Override
                    public String[] mapRow(ResultSet rs, int i) throws SQLException {
                        return new String[]{rs.getString(1), rs.getString(2)};
                    }
                }, n.getUserId());
        if (found.isEmpty()) {
            n.setStatus(Notification.Status.CANCELLED);
            n.setLastError("Tài khoản không còn hoạt động");
            return;
        }
        String to = found.get(0)[0];
        String name = found.get(0)[1];
        JsonNode payload = mapper.readTree(n.getPayload());
        String title = payload.path("title").asString("");
        String body = payload.path("body").asString("");
        String[] action = action(n.getType());
        boolean sent = email.send(to, EmailTemplates.notification(name, title, body, action[0],
                customerWebUrl.isEmpty() ? null : customerWebUrl + action[1], ticket(n)));
        if (sent) {
            n.setStatus(Notification.Status.SENT);
            n.setSentAt(now);
            n.setLastError(null);
        } else if (n.getAttempts() < MAX_EMAIL_ATTEMPTS) {
            n.setScheduledAt(now.plusSeconds(60 * RETRY_MINUTES * n.getAttempts()));
            n.setLastError("Gửi email lỗi, sẽ thử lại");
        } else {
            n.setStatus(Notification.Status.FAILED);
            n.setLastError("Gửi email lỗi sau " + n.getAttempts() + " lần");
        }
    }
}
