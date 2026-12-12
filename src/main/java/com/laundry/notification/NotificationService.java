package com.laundry.notification;

import com.laundry.common.Money;
import com.laundry.order.Order;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm dd/MM").withZone(ZoneId.of("Asia/Ho_Chi_Minh"));

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.of("Asia/Ho_Chi_Minh"));

    private final NotificationRepository repository;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final EmailSender email;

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
        repository.cancelPending(orderId, List.of(Notification.Type.REMIND_BEFORE_START,
                Notification.Type.REMIND_AT_START, Notification.Type.GRACE_ENDING));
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
        return repository.inbox(userId, org.springframework.data.domain.PageRequest.of(page, Math.min(size, 100)));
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
     * Gửi các thông báo đến hạn. IN_APP: hiện trong app. EMAIL: gửi qua SMTP (EMAIL_ENABLED=false thì chỉ ghi log), lỗi thì
     * thử lại tối đa MAX_EMAIL_ATTEMPTS lần. PUSH: chưa có nhà cung cấp.
     */
    @Transactional
    public int deliverDue() {
        List<Notification> due = repository.due(clock.instant());
        for (Notification n : due) {
            Instant now = clock.instant();
            n.setAttempts(n.getAttempts() + 1);
            switch (n.getChannel()) {
                case IN_APP:
                    n.setStatus(Notification.Status.SENT);
                    n.setSentAt(now);
                    break;
                case EMAIL:
                    sendEmail(n, now);
                    break;
                case PUSH:
                    n.setStatus(Notification.Status.FAILED);
                    n.setLastError("Chưa cấu hình nhà cung cấp PUSH");
                    break;
                default:
                    break;
            }
        }
        return due.size();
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
                customerWebUrl.isEmpty() ? null : customerWebUrl + action[1]));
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
