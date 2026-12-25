package com.laundry.assisted;

import com.laundry.audit.AuditService;
import com.laundry.common.Kilograms;
import com.laundry.common.Money;
import com.laundry.common.Phones;
import com.laundry.common.Reasons;
import com.laundry.common.Tokens;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceCommand;
import com.laundry.device.DeviceCommandService;
import com.laundry.device.DeviceEvents;
import com.laundry.device.link.DeviceNotConnectedException;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import com.laundry.security.Role;
import com.laundry.order.BookingSupport;
import com.laundry.order.HoldLimits;
import com.laundry.order.CancellationRules;
import com.laundry.order.CheckInService;
import com.laundry.order.Order;
import com.laundry.order.OrderEventLog;
import com.laundry.order.OrderPolicy;
import com.laundry.order.OrderRepository;
import com.laundry.order.ViolationPolicy;
import com.laundry.order.QrCodes;
import com.laundry.payment.PaymentEvents;
import com.laundry.payment.PaymentIntent;
import com.laundry.payment.PaymentService;
import com.laundry.security.Actor;
import com.laundry.store.StoreService;
import com.laundry.store.StoreCalendar;
import com.laundry.store.StoreSettings;
import com.laundry.user.User;
import com.laundry.user.UserRepository;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Giặt hộ qua tủ locker (§4.2, §13). Nhân viên không nhận đồ trực tiếp từ khách: mọi lần gửi / nhận đồ đi qua một ngăn
 * tủ, mở bằng vé QR quét tại kiosk (khách) hoặc lệnh có lý do từ web quản lý (nhân viên).
 * <ol>
 *   <li>Khách đặt trên app: chọn giờ gửi đồ, hệ thống giữ một ngăn và phát vé gửi đồ; trả trước giá mức tối thiểu.</li>
 *   <li>Khách quét vé gửi đồ tại kiosk, ngăn mở, bỏ đồ, đóng cửa (bo báo COMPARTMENT_CLOSED): DROPPED_OFF.</li>
 *   <li>Nhân viên mở ngăn lấy đồ: RECEIVED, ngăn được nhả. Cân, báo giá cuối: QUOTED. Giặt / sấy / gấp: PROCESSING.</li>
 *   <li>Nhân viên cất đồ vào một ngăn trả đồ (vé nhận đồ mới): READY, báo khách.</li>
 *   <li>Khách trả nốt (nếu còn) và quét vé nhận đồ tại kiosk, ngăn mở, lấy đồ, đóng cửa: PICKED_UP, đơn hoàn tất.</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class LaundryService {

    /** Thời hạn mã QR trả tiền tại kiosk / app. */
    static final Duration PAY_WINDOW = Duration.ofMinutes(StoreSettings.PAYMENT_HOLD_MINUTES);
    /** Lý do mặc định cho lệnh mở ngăn của nhân viên trong quy trình thường. */
    static final String COLLECT_REASON = "Lấy đồ giặt hộ khỏi tủ";
    static final String RETURN_REASON = "Cất đồ giặt hộ vào tủ trả đồ";
    private static final String STORAGE_REASON = "Lấy đồ quá hạn ra kho";

    /** purpose gửi kèm lệnh OPEN (bo trả lại trong COMPARTMENT_CLOSED qua accessId = commandId). */
    static final String OPEN_DROP_OFF = "DROP_OFF";
    static final String OPEN_PICKUP = "PICKUP";
    static final String OPEN_STAFF_COLLECT = "STAFF_COLLECT";
    static final String OPEN_STAFF_RETURN = "STAFF_RETURN";
    static final String OPEN_STAFF_DROP_OFF = "STAFF_DROP_OFF";
    static final String OPEN_STAFF_PICKUP = "STAFF_PICKUP";
    /** Mở ngăn để kiểm tra: không làm đơn chuyển bước. */
    static final String OPEN_STAFF_INSPECT = "STAFF_INSPECT";

    private final OrderRepository orders;
    private final LaundryJobRepository jobs;
    private final LaundryPriceItemRepository priceItems;
    private final LaundryMachineRunRepository machineRuns;
    private final LockerAssignmentRepository assignments;
    private final LockerAllocator allocator;
    private final BookingSupport support;
    private final StoreService store;
    private final PaymentService payments;
    private final NotificationService notifications;
    private final OrderEventLog events;
    private final AuditService audit;
    private final DeviceCommandService devices;
    private final com.laundry.locker.LockerCompartmentRepository compartments;
    private final UserRepository users;
    private final QrCodes qr;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final LockerCodeThrottle codeThrottle;
    private final KioskCodeAlert codeAlert;
    private final KioskPayWatch payWatch;
    private final com.laundry.issue.RefundTickets refunds;

    // ==================================================================================
    // Khách đặt và trả tiền
    // ==================================================================================

    /**
     * Khách đặt giặt hộ trên app / web để gửi đồ ngay: giữ một ngăn ở tủ đang kết nối, giữ chỗ 5 phút để trả mức tối thiểu.
     * Không nhận hẹn giờ (quyết định 13/12/2026): phiếu giữ ngăn từ lúc đặt, đơn hẹn xa khóa ngăn của khách gửi ngay.
     */
    @Transactional
    public Order create(UUID customerId, boolean express, boolean ironingRequested, String note) {
        return book(customerId, null, null, express, ironingRequested, note);
    }

    /** App / web bản cũ còn gửi giờ hẹn: từ chối, không tự đổi thành đơn gửi ngay vì khách chưa sẵn đồ. */
    public void requireDropOffNow(Instant dropOffAt) {
        if (dropOffAt != null && dropOffAt.isAfter(clock.instant().plus(Duration.ofMinutes(1)))) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "Giặt hộ không còn nhận hẹn giờ. Mời bạn tải lại trang và đặt khi sẵn sàng gửi đồ.");
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class KioskBooking {
        private final Order order;
        private final PaymentIntent intent;
        private final String compartment;

        public KioskBooking(Order order, PaymentIntent intent, String compartment) {
            this.order = order;
            this.intent = intent;
            this.compartment = compartment;
        }
    }

    /**
     * Gửi giặt hộ ngay tại kiosk (khách không cần app): số điện thoại bắt buộc (nhận đồ bằng mã đơn + 4 số cuối, cửa hàng
     * liên hệ khi cân). Số này chưa được xác minh nên đơn không gắn vào tài khoản trùng số (UAT G14); khách theo dõi bằng
     * QR. Giữ một ngăn, QR trả mức tối thiểu trong 5 phút; tiền về thì ngăn tự mở để khách bỏ đồ.
     */
    @Transactional
    public KioskBooking createAtKiosk(UUID kioskId, String rawPhone, boolean express, boolean ironingRequested,
                                      String note) {
        if (rawPhone == null || rawPhone.isBlank()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Nhập số điện thoại để nhận đồ và để cửa hàng báo giá");
        }
        String phone;
        try {
            phone = Phones.normalize(rawPhone);
        } catch (RuntimeException e) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, Phones.INVALID);
        }
        Order o = book(null, kioskId, phone, express, ironingRequested, note);
        PaymentIntent intent = payments.create(o, PaymentIntent.Purpose.LAUNDRY_MINIMUM, o.getDepositAmount(), false,
                o.getHoldExpiresAt());
        String compartment = null;
        Optional<LockerAssignment> ticket = assignments.findFirstByOrderIdAndPurposeAndActiveTrue(o.getId(),
                LockerAssignment.Purpose.DROP_OFF);
        if (ticket.isPresent()) {
            compartment = allocator.place(ticket.get().getCompartmentId()).label();
        }
        return new KioskBooking(o, intent, compartment);
    }

    /**
     * Giá cơ bản: nhóm theo kg đang dùng được đánh dấu cơ bản; chưa đánh dấu thì nhóm theo kg đầu tiên. Null khi chưa có
     * nhóm theo kg nào đang dùng (chưa nhận giặt hộ).
     */
    public LaundryPriceItem basePrice() {
        List<LaundryPriceItem> perKg = priceItems.findByCategoryAndActiveTrueOrderByBaseDescDisplayOrderAscNameAsc(
                LaundryPriceItem.Category.PER_KG);
        if (perKg.isEmpty()) {
            return null;
        }
        return perKg.get(0);
    }

    /**
     * UAT CU1-10: không nhận đơn giặt hộ khi cửa hàng đang trong lịch nghỉ. Câu báo nêu khoảng nghỉ theo giờ cửa hàng để
     * khách biết khi nào quay lại.
     */
    static void requireNotClosed(StoreCalendar calendar, Instant at) {
        StoreCalendar.Closure c = calendar.closureAt(at);
        if (c == null) return;
        ZoneId zone = calendar.zone();
        throw new BusinessException(ErrorCode.STORE_CLOSED, "Cửa hàng nghỉ " + StoreCalendar.describe(c, zone) + ". Mời bạn đặt lại sau.");
    }

    /** {@code kioskId} khác null: đơn đặt ngay tại kiosk (khách vãng lai, {@code guestPhone}). */
    private Order book(UUID customerId, UUID kioskId, String guestPhone, boolean express, boolean ironingRequested, String note) {
        support.lockSchedule();
        StoreSettings s = store.settings();
        if (!s.isLaundryServiceEnabled()) throw new BusinessException(ErrorCode.SERVICE_DISABLED);
        Instant now = clock.instant();
        requireNotClosed(store.calendar(), now);
        if (customerId != null) {
            Optional<User> customer = users.findById(customerId);
            if (customer.isPresent() && customer.get().isDeleted()) throw new BusinessException(ErrorCode.ACCOUNT_DELETED);
            if (customer.isPresent() && customer.get().bookingBanned(now)) {
                User u = customer.get();
                throw new BusinessException(ErrorCode.BOOKING_BANNED, ErrorCode.BOOKING_BANNED.message(),
                        Map.of("until", u.getBookingBannedUntil().toString()));
            }
            HoldLimits.require(orders, customerId, now, s.zone());
        }
        LaundryPriceItem perKg = basePrice();
        if (perKg == null) {
            throw new BusinessException(ErrorCode.SERVICE_DISABLED, "Cửa hàng chưa đặt giá giặt hộ theo kg");
        }
        // Không có ngăn mở được ngay thì dừng trước khi thu tiền (UAT G36): hết ngăn hoặc mọi tủ mất kết nối.
        allocator.freeCompartment();
        long expressFee = express ? s.getLaundryExpressFeeVnd() : 0;
        long minimum = LaundryPricing.minimumAmount(s.getLaundryMinWeightKg(), perKg.getUnitPrice(), expressFee);
        Instant deadline = now.plus(Duration.ofMinutes(s.getLaundryDropOffWindowMinutes()));

        Order o = new Order();
        String code;
        do {
            code = Tokens.orderCode();
        } while (orders.existsByCode(code));
        o.setCode(code);
        o.setQrTokenHash(QrCodes.hash(qr.orderToken(o.getId())));
        o.setChannel(kioskId != null ? Order.Channel.KIOSK : Order.Channel.APP);
        o.setService(Order.Service.LAUNDRY);
        o.setStatus(Order.Status.HOLD);
        o.setCustomerId(customerId);
        o.setKioskId(kioskId);
        o.setGuestPhone(guestPhone);
        o.setScheduledStartAt(now);
        o.setHoldExpiresAt(now.plus(PAY_WINDOW));
        o.setCheckinOpensAt(now);
        o.setPolicySnapshot(support.json(OrderPolicy.from(s, 100)));
        o.setTotalAmount(minimum);
        o.setDepositAmount(minimum);
        orders.saveAndFlush(o);

        LaundryJob j = new LaundryJob();
        j.setOrderId(o.getId());
        j.setExpress(express);
        j.setIroningRequested(ironingRequested);
        j.setCustomerNote(note == null || note.isBlank() ? null : note.strip());
        j.setDropOffDeadlineAt(deadline);
        j.setPricePerKg(perKg.getUnitPrice());
        j.setExpressSurchargePercent(0);
        j.setExpressFeeAmount(expressFee);
        j.setMinimumAmount(minimum);
        j.setStorageFeePerDay(s.getLaundryStorageFeePerDay());
        jobs.saveAndFlush(j);
        // Bảng giá của lúc đặt: báo giá sau khi cân dùng đúng các mức này (UAT G38).
        jdbc.update("insert into laundry_job_prices (order_id, price_item_id, code, name, category, unit_price, display_order, base)\n"
                + "select ?, id, code, name, category, unit_price, display_order, base from laundry_price_items where active", o.getId());
        LockerAssignment a = allocator.assign(o.getId(), LockerAssignment.Purpose.DROP_OFF, now, now, deadline);
        events.record(o.getId(), "CREATED", null, Order.Status.HOLD, Map.of("channel", o.getChannel().name(), "service", "LAUNDRY",
                "dropOffAt", now.toString(), "express", express, "minimum", minimum,
                "compartment", allocator.place(a.getCompartmentId()).label()));
        return o;
    }

    /**
     * Phiếu thu của đơn giặt hộ: lúc giữ chỗ trả giá mức tối thiểu (LAUNDRY_MINIMUM); sau khi cân trả phần còn lại
     * (LAUNDRY_BALANCE), hoặc chỉ phí lưu tủ (STORAGE_FEE). Ví trừ trước.
     */
    @Transactional
    public PaymentIntent pay(UUID customerId, UUID orderId, boolean useWallet) {
        Order o = lockOwned(customerId, orderId);
        LaundryJob j = jobs.locked(orderId);
        Instant now = clock.instant();
        if (o.getStatus() == Order.Status.HOLD) {
            if (now.isAfter(o.getHoldExpiresAt())) throw new BusinessException(ErrorCode.PAYMENT_EXPIRED, "Hết thời gian giữ chỗ");
            return payments.create(o, PaymentIntent.Purpose.LAUNDRY_MINIMUM, o.getDepositAmount() - o.getPaidAmount(),
                    useWallet, o.getHoldExpiresAt());
        }
        if (!o.isOpen()) throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn đã kết thúc");
        return balanceIntent(o, j, useWallet, now);
    }

    /**
     * Khách rời màn trả nốt ở kiosk ("Để sau", hết giờ chờ): hủy ngay phiếu thu kiosk vừa mở, để nhân viên chuyển đồ ra kho
     * được và trả sau trên điện thoại không làm ngăn tự mở (HT4-21, HT4-23). Phiếu không phải của kiosk này, không phải khoản
     * trả nốt giặt hộ, hoặc đã trả thì giữ nguyên.
     */
    @Transactional
    public void leftPayScreen(UUID kioskId, UUID intentId) {
        PaymentIntent intent = payments.intent(intentId);
        boolean balance = intent.getPurpose() == PaymentIntent.Purpose.LAUNDRY_BALANCE
                || intent.getPurpose() == PaymentIntent.Purpose.STORAGE_FEE;
        if (!balance || kioskId == null || !kioskId.equals(intent.getKioskId())) return;
        orders.lock(intent.getOrderId());
        payWatch.left(intent.getOrderId());
        payments.cancelIntent(intentId);
    }

    private PaymentIntent balanceIntent(Order o, LaundryJob j, boolean useWallet, Instant now) {
        long amount = o.remainingAmount();
        if (amount <= 0) throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn đã được trả đủ");
        long serviceDue = j.getQuotedAmount() != null ? j.getQuotedAmount() : j.getMinimumAmount();
        PaymentIntent.Purpose purpose = o.getPaidAmount() >= serviceDue
                ? PaymentIntent.Purpose.STORAGE_FEE : PaymentIntent.Purpose.LAUNDRY_BALANCE;
        return payments.create(o, purpose, amount, useWallet, now.plus(PAY_WINDOW));
    }

    /**
     * (10) Khách vừa đặt xong đơn giặt hộ (đã trả tối thiểu, trên app hoặc kiosk): nhân viên biết sắp có đồ, chưa phải ra tủ
     * (HT4-10); lúc đồ vào tủ có tin riêng ({@link #markDroppedOff}). Mọi đơn giặt hộ đều do khách tự đặt (không có luồng nhân
     * viên tạo đơn tại quầy).
     */
    private void laundryOrderNew(Order o, String where) {
        notifications.notifyRole(Set.of(Role.STAFF), Notification.Type.LAUNDRY_ORDER_NEW,
                "Khách đã đặt giặt hộ " + o.getCode() + ", chưa gửi đồ",
                (o.getChannel() == Order.Channel.KIOSK ? "Đặt tại kiosk." : "Đặt trên ứng dụng.") + where + " Đã trả "
                        + Money.format(o.getPaidAmount()) + ".",
                "/service-jobs?order=" + o.getId(), NotificationService.INFO, "laundry-new:" + o.getId());
    }

    @EventListener
    public void onIntentPaid(PaymentEvents.IntentPaid e) {
        PaymentIntent.Purpose purpose = e.getPurpose();
        if (purpose != PaymentIntent.Purpose.LAUNDRY_MINIMUM && purpose != PaymentIntent.Purpose.LAUNDRY_BALANCE
                && purpose != PaymentIntent.Purpose.STORAGE_FEE) return;
        Order o = orders.lock(e.getOrderId()).get();
        if (o.getService() != Order.Service.LAUNDRY) return;
        LaundryJob j = jobs.locked(o.getId());
        if (o.getStatus() == Order.Status.HOLD && o.getPaidAmount() >= o.getDepositAmount()) {
            setStatus(o, Order.Status.CONFIRMED, "CONFIRMED");
            Optional<LockerAssignment> ticket = assignments.findFirstByOrderIdAndPurposeAndActiveTrue(o.getId(),
                    LockerAssignment.Purpose.DROP_OFF);
            String where = "";
            if (ticket.isPresent()) {
                where = " Ngăn " + allocator.place(ticket.get().getCompartmentId()).label() + ".";
            }
            if (o.getChannel() == Order.Channel.KIOSK && ticket.isPresent()) {
                // Đặt ngay tại kiosk: khách đang đứng trước tủ, tiền về thì mở ngăn gửi đồ luôn.
                try {
                    open(ticket.get(), OPEN_DROP_OFF, DeviceCommand.Source.KIOSK, o.getKioskId(), null);
                } catch (DeviceNotConnectedException ex) {
                    events.record(o.getId(), "LOCKER_OPEN_FAILED", o.getStatus(), o.getStatus(),
                            Map.of("problem", ex.getMessage()));
                }
                notifications.order(o, Notification.Type.ORDER_CONFIRMED, "Đã nhận đơn giặt hộ",
                        "Đơn " + o.getCode() + ":" + where + " Bỏ đồ vào ngăn rồi đóng cửa. Nhận đồ tại kiosk bằng mã đơn "
                                + "và 4 số cuối điện thoại. Đã nhận " + Money.format(o.getPaidAmount()) + ".", null);
                laundryOrderNew(o, where);
                return;
            }
            notifications.order(o, Notification.Type.ORDER_CONFIRMED, "Đặt giặt hộ thành công",
                    "Đơn " + o.getCode() + ": đến tủ, mở ngăn ngay trên đơn hoặc quét vé tại kiosk để gửi đồ trước "
                            + hhmm(j.getDropOffDeadlineAt()) + "." + where + otpNote(ticket)
                            + " Đã nhận " + Money.format(o.getPaidAmount()) + ".", null);
            laundryOrderNew(o, where);
            return;
        }
        if (o.fullyPaid() && o.isOpen()) {
            events.record(o.getId(), "PAID_IN_FULL", o.getStatus(), o.getStatus(), Map.of("paid", o.getPaidAmount()));
            notifications.paidInFull(o);
            PaymentIntent intent = payments.intent(e.getIntentId());
            // Trả nốt ngay tại kiosk khi quét vé nhận đồ: tiền về đủ thì mở ngăn luôn, miễn là kiosk còn chờ ở màn trả tiền
            // (khách rời kiosk rồi trả bằng mã đó ở nhà thì không ai đứng trước ngăn, HT4-21).
            if (intent.getKioskId() != null && payWatch.isWaiting(o.getId()) && j.getStage() == LaundryJob.Stage.READY) {
                Optional<LockerAssignment> pickUp = assignments.findFirstByOrderIdAndPurposeAndActiveTrue(o.getId(),
                        LockerAssignment.Purpose.PICK_UP);
                if (pickUp.isPresent()) {
                    LockerAssignment a = pickUp.get();
                    try {
                        open(a, OPEN_PICKUP, DeviceCommand.Source.KIOSK, intent.getKioskId(), null);
                    } catch (DeviceNotConnectedException ex) {
                        events.record(o.getId(), "LOCKER_OPEN_FAILED", o.getStatus(), o.getStatus(),
                                Map.of("problem", ex.getMessage()));
                    }
                }
            }
        }
    }

    // ==================================================================================
    // Hủy, hết hạn
    // ==================================================================================

    /**
     * Khách hủy trước khi gửi đồ. Không hoàn tiền (khách cần hỗ trợ thì gửi báo lỗi loại Hoàn tiền). Đồ đã ở trong tủ thì
     * không tự hủy được.
     */
    @Transactional
    public Order cancelByCustomer(UUID customerId, UUID orderId) {
        Order o = lockOwned(customerId, orderId);
        LaundryJob j = jobs.locked(orderId);
        if (!o.isOpen()) throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn đã kết thúc");
        if (j.getStage() != LaundryJob.Stage.AWAITING_DROP_OFF) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Đồ đã gửi vào tủ, mời liên hệ cửa hàng");
        }
        requireNeverOpened(orderId);
        close(o, j, CancellationRules.cancel(o), Order.Status.CANCELLED, "Khách hủy", null);
        return o;
    }

    /**
     * Khách đổi ý ngay tại kiosk khi chưa bỏ đồ vào ngăn (đơn đặt tại kiosk): hủy giữ chỗ, nhả ngăn. Đã trả thì không hoàn.
     */
    @Transactional
    public Order cancelAtKiosk(UUID orderId) {
        Optional<Order> found = orders.lock(orderId);
        if (!found.isPresent() || found.get().getService() != Order.Service.LAUNDRY) {
            throw BusinessException.notFound("đơn giặt hộ");
        }
        Order o = found.get();
        LaundryJob j = jobs.locked(orderId);
        if (o.getChannel() != Order.Channel.KIOSK) throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn đặt trước hủy trên app");
        if (!o.isOpen()) throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn đã kết thúc");
        if (j.getStage() != LaundryJob.Stage.AWAITING_DROP_OFF) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Đồ đã gửi vào tủ, mời gặp nhân viên");
        }
        requireNeverOpened(orderId);
        close(o, j, CancellationRules.cancel(o), Order.Status.CANCELLED, "Hủy tại kiosk", null);
        return o;
    }

    /** Ngăn gửi đồ đã từng mở: có thể đã có đồ dù tủ chưa ghi nhận (cảm biến cửa lỗi, khách chưa bấm xác nhận). */
    private boolean dropOffOpened(UUID orderId) {
        Optional<LockerAssignment> ticket = assignments.findFirstByOrderIdAndPurposeAndActiveTrue(orderId,
                LockerAssignment.Purpose.DROP_OFF);
        return ticket.isPresent() && ticket.get().getOpenCount() > 0;
    }

    private void requireNeverOpened(UUID orderId) {
        if (dropOffOpened(orderId)) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Ngăn tủ đã mở, có thể đã có đồ. Mời gặp nhân viên để hủy.");
        }
    }

    /**
     * Nhân viên hủy trước khi giặt (UAT G8, G9): khách chưa gửi đồ, hoặc đã gửi / đã cân mà không giặt được. Ngăn đã từng mở
     * thì phải xác nhận đã trả hết đồ cho khách hoặc đã kiểm ngăn và không có đồ. Không hoàn tiền tự động.
     */
    @Transactional
    public Order cancelByStaff(UUID orderId, boolean storeFault, String rawReason, boolean itemsCleared) {
        String reason = Reasons.require(rawReason);
        Optional<Order> found = orders.lock(orderId);
        if (!found.isPresent()) {
            throw BusinessException.notFound("đơn");
        }
        Order o = found.get();
        LaundryJob j = jobs.locked(orderId);
        if (!o.isOpen()) throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn đã kết thúc");
        LaundryJob.Stage stage = j.getStage();
        if (stage != LaundryJob.Stage.AWAITING_DROP_OFF && stage != LaundryJob.Stage.DROPPED_OFF
                && stage != LaundryJob.Stage.RECEIVED && stage != LaundryJob.Stage.QUOTED) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Đồ đã vào bước giặt, không hủy được: trả đồ qua tủ");
        }
        for (LaundryMachineRun r : machineRuns.findByOrderIdOrderByCreatedAt(orderId)) {
            if (LaundryMachineService.OPEN.contains(r.getStatus()) || r.getStatus() == LaundryMachineRun.Status.DONE) {
                throw new BusinessException(ErrorCode.ORDER_STATE, "Đồ đã vào bước giặt, không hủy được: trả đồ qua tủ");
            }
        }
        if (!itemsCleared && (stage != LaundryJob.Stage.AWAITING_DROP_OFF || dropOffOpened(orderId))) {
            throw new BusinessException(ErrorCode.ORDER_STATE,
                    "Ngăn tủ đã mở: xác nhận đã trả hết đồ cho khách, hoặc đã kiểm ngăn và không có đồ, rồi mới hủy");
        }
        close(o, j, storeFault ? Order.CancellationKind.STORE_FAULT : CancellationRules.cancel(o), Order.Status.CANCELLED,
                reason, reason);
        audit.user("ORDER_CANCELLED_BY_STAFF", "order", orderId.toString(), reason, null,
                Map.of("storeFault", storeFault, "service", "LAUNDRY", "stage", stage.name(), "itemsCleared", itemsCleared));
        return o;
    }

    /** Hết hạn gửi đồ mà khách chưa gửi (§13): nhả ngăn, tính như không đến. Không hoàn tiền. */
    @Transactional
    public void dropOffExpired(UUID orderId) {
        Optional<Order> foundOrder = orders.lock(orderId);
        Order o = foundOrder.isPresent() ? foundOrder.get() : null;
        Optional<LaundryJob> foundJob = jobs.lock(orderId);
        LaundryJob j = foundJob.isPresent() ? foundJob.get() : null;
        if (o == null || j == null || o.getStatus() != Order.Status.CONFIRMED
                || j.getStage() != LaundryJob.Stage.AWAITING_DROP_OFF
                || !clock.instant().isAfter(j.getDropOffDeadlineAt())) return;
        // Ngăn đã mở: có thể đã có đồ. Không nhả ngăn cho khách khác; mục "cần xử lý" nhắc nhân viên kiểm ngăn (UAT G8).
        if (dropOffOpened(orderId)) return;
        // Khách đã tới nhưng tủ không mở được: không phải khách vắng mặt, chờ nhân viên xử lý.
        if (lockerFaultAt(orderId) != null) return;
        Instant now = clock.instant();
        StoreSettings s = store.settings();
        List<Instant> earlier = o.getCustomerId() == null ? List.of()
                : orders.violationTimes(o.getCustomerId(), ViolationPolicy.relevantSince(now, s));
        close(o, j, Order.CancellationKind.NO_SHOW, Order.Status.NO_SHOW, "Không gửi đồ đúng hạn", null,
                ViolationPolicy.noShowNotice("Bạn không gửi đồ đúng hạn", o, earlier, now, s));
    }

    /**
     * Lần đầu khách tới gửi đồ mà tủ không mở được, khi ngăn gửi đồ vẫn chưa mở lần nào; null = không có. Mục "cần xử lý"
     * của nhân viên dùng mốc này.
     */
    public Instant lockerFaultAt(UUID orderId) {
        if (dropOffOpened(orderId)) return null;
        Timestamp at = jdbc.queryForObject("select min(created_at) from order_events where order_id = ? and event_type = 'LOCKER_OPEN_FAILED'",
                Timestamp.class, orderId);
        return at == null ? null : at.toInstant();
    }

    /** Đồ đã sẵn sàng quá thời gian lưu miễn phí: cập nhật phí lưu tủ vào tổng tiền đơn. */
    @Transactional
    public void chargeStorage(UUID orderId) {
        Optional<Order> foundOrder = orders.lock(orderId);
        Order o = foundOrder.isPresent() ? foundOrder.get() : null;
        Optional<LaundryJob> foundJob = jobs.lock(orderId);
        LaundryJob j = foundJob.isPresent() ? foundJob.get() : null;
        if (o == null || j == null || j.getStage() != LaundryJob.Stage.READY) return;
        // Khách đang trả theo số đã hiện: cộng phí ở lượt sau, không để khoản vừa trả thành thiếu (UAT G71).
        if (payments.hasOpenIntent(orderId)) return;
        long fee = LaundryPricing.storageFee(j.getFreeStorageUntil(), clock.instant(), j.getStorageFeePerDay());
        if (fee == j.getStorageFeeAmount()) return;
        long before = j.getStorageFeeAmount();
        j.setStorageFeeAmount(fee);
        o.setTotalAmount(j.amountDue());
        events.record(o.getId(), "STORAGE_FEE", o.getStatus(), o.getStatus(), Map.of("from", before, "to", fee));
        if (before == 0) {
            notifications.order(o, Notification.Type.LAUNDRY_READY, "Đồ giặt hộ đang tính phí lưu tủ",
                    "Đơn " + o.getCode() + " đã quá thời gian lưu miễn phí, phí lưu tủ "
                            + Money.format(j.getStorageFeePerDay()) + " mỗi ngày.",
                    clock.instant());
            // (8) Đồ giặt hộ nằm tủ quá hạn: nhân viên nhắc khách hoặc chuyển ra kho.
            notifications.notifyRole(Set.of(Role.STAFF), Notification.Type.LOCKER_OVERDUE_STORE,
                    "Đồ giặt hộ " + o.getCode() + " quá hạn lưu tủ",
                    "Đã quá thời gian lưu miễn phí, đang tính phí " + Money.format(j.getStorageFeePerDay()) + " mỗi ngày.",
                    "/service-jobs?view=attention&order=" + o.getId(), NotificationService.INFO, "overdue:" + o.getId() + ":locker");
        }
    }

    // ==================================================================================
    // Kiosk: quét vé locker
    // ==================================================================================

    public enum LockerOutcome {
        /** Ngăn đã mở: mời bỏ / lấy đồ rồi đóng cửa. */
        OPENED,
        /** Còn phải trả trước khi nhận đồ: kiosk hiện QR của {@code payment}. */
        PAYMENT_REQUIRED,
        TOO_EARLY,
        EXPIRED,
        /** Đồ chưa giặt xong. */
        NOT_READY,
        /** Vé đã dùng xong hoặc đơn đã kết thúc. */
        USED,
        /** Không gửi được lệnh xuống tủ: gặp nhân viên. */
        LOCKER_PROBLEM
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class LockerScan {
        private final LockerOutcome outcome;
        private final Order order;
        private final LockerAssignment.Purpose purpose;
        private final String compartment;
        private final Instant until;
        private final PaymentIntent payment;
        private final String message;

        public LockerScan(LockerOutcome outcome, Order order, LockerAssignment.Purpose purpose, String compartment, Instant until, PaymentIntent payment, String message) {
            this.outcome = outcome;
            this.order = order;
            this.purpose = purpose;
            this.compartment = compartment;
            this.until = until;
            this.payment = payment;
            this.message = message;
        }
    }

    /** Khách quét vé locker (hoặc nhập mã đơn + 4 số cuối điện thoại) tại kiosk. */
    @Transactional
    public LockerScan scan(UUID kioskId, String ticketToken, String orderCode, String phoneLast4) {
        return scan(kioskId, ticketToken, orderCode, phoneLast4, null);
    }

    /**
     * Khách quét vé locker, nhập mã mở tủ 6 số, hoặc nhập mã đơn + 4 số cuối điện thoại tại kiosk. Mã mở tủ bị chặn đoán theo
     * kiosk, mã đơn theo từng mã đơn ({@link LockerCodeThrottle}); quét QR thì không.
     */
    @Transactional
    public LockerScan scan(UUID kioskId, String ticketToken, String orderCode, String phoneLast4, String otp) {
        boolean typed = ticketToken == null || ticketToken.isBlank();
        boolean typedOtp = typed && otp != null && !otp.isBlank();
        if (typedOtp) codeThrottle.check(kioskId);
        else if (typed) codeThrottle.checkOrder(kioskId, orderCode, phoneLast4);
        // Quét gửi đồ có thể phải đổi ngăn: khóa lịch trước đơn, cùng thứ tự với các luồng khác.
        support.lockSchedule();
        Found lookup;
        try {
            lookup = findTicket(ticketToken, orderCode, phoneLast4, otp);
        } catch (BusinessException e) {
            if (typed && e.code() == ErrorCode.NOT_FOUND) {
                if (!typedOtp) {
                    throw new BusinessException(ErrorCode.NOT_FOUND, LockerCodeThrottle.wrongOrder(orderCode,
                            codeThrottle.failedAtLocker(kioskId, orderCode, phoneLast4)));
                }
                int left = codeThrottle.failed(kioskId, otp);
                if (left == 0) codeAlert.otpLocked(kioskId);
                throw new BusinessException(ErrorCode.NOT_FOUND, LockerCodeThrottle.wrongOtp(left));
            }
            throw e;
        }
        if (typedOtp) codeThrottle.succeeded(kioskId);
        else if (typed) codeThrottle.orderSucceeded(kioskId, orderCode);
        if (lookup.ticket == null) {
            if (!lookup.order.isOpen()) return closed(lookup.order);
            return lookup.job.getStage() == LaundryJob.Stage.UNCLAIMED ? inStorage(lookup.order.getId())
                    : withoutTicket(lookup.order, lookup.job);
        }
        LockerAssignment found = lookup.ticket;
        Order o = orders.lock(found.getOrderId()).get();
        LaundryJob j = jobs.locked(o.getId());
        LockerAssignment a = assignments.lock(found.getId()).get();
        if (!o.isOpen()) return closed(o);
        if (j.getStage() == LaundryJob.Stage.UNCLAIMED) return inStorage(o.getId());
        return openTicket(o, j, a, kioskId);
    }

    /** Vé hoặc mã của đơn đã kết thúc: trạng thái, giờ và tiền của đơn, như đơn tự giặt ở {@link CheckInService#closedMessage}. */
    private LockerScan closed(Order o) {
        return new LockerScan(LockerOutcome.USED, o, LockerAssignment.Purpose.PICK_UP, null, null, null,
                CheckInService.closedMessage(o) + refunds.kioskNote(o));
    }

    /** Hai lần khách mở cùng ngăn từ app / web cách nhau ít nhất chừng này: bấm đúp không gửi hai lệnh xuống tủ. */
    public static final Duration REOPEN_AFTER = Duration.ofSeconds(5);

    /** Chặn khách bấm mở ngăn liên tiếp từ app / web. */
    public static void requireReopenPause(Instant lastOpenedAt, Instant now) {
        if (lastOpenedAt != null && now.isBefore(lastOpenedAt.plus(REOPEN_AFTER))) {
            throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS, "Ngăn vừa được mở. Chờ vài giây rồi mở lại nếu cửa chưa bật.");
        }
    }

    /**
     * Khách đăng nhập tự mở ngăn của đơn mình trên app / web, không qua kiosk. Cùng điều kiện với quét vé ({@link #scan}); còn
     * thiếu tiền thì chỉ báo {@link LockerOutcome#PAYMENT_REQUIRED}, khách trả ở trang thanh toán của đơn.
     */
    @Transactional
    public LockerScan openByCustomer(UUID customerId, UUID orderId) {
        support.lockSchedule();
        Order o = lockOwned(customerId, orderId);
        LaundryJob j = jobs.locked(orderId);
        if (!o.isOpen()) throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn đã kết thúc");
        LockerAssignment.Purpose purpose;
        switch (j.getStage()) {
            case AWAITING_DROP_OFF:
            case DROPPED_OFF:
                purpose = LockerAssignment.Purpose.DROP_OFF;
                break;
            case READY:
                purpose = LockerAssignment.Purpose.PICK_UP;
                break;
            case UNCLAIMED:
                throw new BusinessException(ErrorCode.ORDER_STATE, "Đồ đã chuyển ra kho, mời gặp nhân viên để nhận");
            default:
                throw new BusinessException(ErrorCode.ORDER_STATE, "Đồ đang ở cửa hàng, chưa có ngăn nào để mở");
        }
        LockerAssignment a = assignments.lock(activeTicket(o, purpose).getId()).get();
        requireReopenPause(a.getLastOpenedAt(), clock.instant());
        return openTicket(o, j, a, null);
    }

    /** Mở ngăn theo vé đã khóa. {@code kioskId} null: khách tự mở trên app / web. */
    private LockerScan openTicket(Order o, LaundryJob j, LockerAssignment a, UUID kioskId) {
        Instant now = clock.instant();
        String compartment = allocator.place(a.getCompartmentId()).label();
        if (!a.isActive() || !o.isOpen()) {
            return new LockerScan(LockerOutcome.USED, o, a.getPurpose(), compartment, null, null, "Vé đã hết hiệu lực");
        }
        if (o.getStatus() == Order.Status.HOLD) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn chưa thanh toán");
        }
        if (a.getPurpose() == LockerAssignment.Purpose.DROP_OFF) {
            if (j.getStage() != LaundryJob.Stage.AWAITING_DROP_OFF && j.getStage() != LaundryJob.Stage.DROPPED_OFF) {
                return new LockerScan(LockerOutcome.USED, o, a.getPurpose(), compartment, null, null,
                        "Nhân viên đã nhận đồ của đơn này");
            }
            if (now.isBefore(a.getValidFrom())) {
                return new LockerScan(LockerOutcome.TOO_EARLY, o, a.getPurpose(), compartment, a.getValidFrom(), null,
                        "Chưa đến giờ gửi đồ, mời quay lại lúc " + hhmm(a.getValidFrom()));
            }
            if (a.getValidUntil() != null && now.isAfter(a.getValidUntil())) {
                return new LockerScan(LockerOutcome.EXPIRED, o, a.getPurpose(), compartment, a.getValidUntil(), null,
                        "Đã hết giờ gửi đồ, mời gặp nhân viên");
            }
            // Ngăn không dùng được sau khi đặt (tủ mất kết nối, ngăn ngừng dùng, tủ bảo trì): đổi sang ngăn trống khác, khách
            // vẫn dùng vé đang cầm.
            if (allocator.moveToUsableCompartment(a)) {
                String from = compartment;
                compartment = allocator.place(a.getCompartmentId()).label();
                events.record(o.getId(), "LOCKER_COMPARTMENT_CHANGED", o.getStatus(), o.getStatus(),
                        Map.of("from", from, "to", compartment));
            } else if (a.getOpenCount() == 0 && allocator.outOfService(a.getCompartmentId())) {
                // Hết ngăn để đổi: không mời khách bỏ đồ vào ngăn hỏng.
                return new LockerScan(LockerOutcome.LOCKER_PROBLEM, o, a.getPurpose(), compartment, null, null,
                        "Ngăn " + compartment + " đang ngừng dùng và tủ đã hết ngăn trống, mời gặp nhân viên");
            }
            return openForScan(o, a, OPEN_DROP_OFF, kioskId, compartment, "Ngăn " + compartment
                    + " đã mở, mời bỏ đồ vào rồi đóng cửa");
        }
        if (j.getStage() != LaundryJob.Stage.READY) {
            return new LockerScan(LockerOutcome.NOT_READY, o, a.getPurpose(), compartment, j.getDueAt(), null,
                    "Đồ chưa sẵn sàng");
        }
        if (!o.fullyPaid()) {
            if (kioskId == null) {
                return new LockerScan(LockerOutcome.PAYMENT_REQUIRED, o, a.getPurpose(), compartment, null, null,
                        "Còn " + Money.format(o.remainingAmount()) + ", trả xong rồi mở ngăn nhận đồ");
            }
            PaymentIntent intent = balanceIntent(o, j, false, now);
            payWatch.waiting(o.getId());
            return new LockerScan(LockerOutcome.PAYMENT_REQUIRED, o, a.getPurpose(), compartment, intent.getExpiresAt(),
                    intent, "Còn " + Money.format(o.remainingAmount()) + ", quét QR để thanh toán");
        }
        return openForScan(o, a, OPEN_PICKUP, kioskId, compartment, "Ngăn " + compartment
                + " đã mở, mời lấy đồ rồi đóng cửa");
    }

    /**
     * Đồ đã chuyển ra kho (UAT G35): còn nợ thì thu ngay ở kiosk, vì khách đặt ở kiosk không có tài khoản để trả chỗ khác;
     * trả đủ rồi nhận đồ từ nhân viên. Không mở ngăn nào.
     */
    private LockerScan inStorage(UUID orderId) {
        Order o = orders.lock(orderId).get();
        LaundryJob j = jobs.locked(orderId);
        if (!o.isOpen() || o.fullyPaid()) return withoutTicket(o, j);
        PaymentIntent intent = balanceIntent(o, j, false, clock.instant());
        return new LockerScan(LockerOutcome.PAYMENT_REQUIRED, o, LockerAssignment.Purpose.PICK_UP, null, intent.getExpiresAt(),
                intent, "Đồ đã chuyển ra kho. Còn " + Money.format(o.remainingAmount()) + ", trả xong mời gặp nhân viên");
    }

    private LockerScan openForScan(Order o, LockerAssignment a, String purpose, UUID kioskId, String compartment,
                                   String message) {
        try {
            // Khách mở trên app / web: lệnh ghi nguồn SYSTEM, người mở nằm ở lịch sử đơn (LOCKER_OPENED, actor là khách).
            open(a, purpose, kioskId == null ? DeviceCommand.Source.SYSTEM : DeviceCommand.Source.KIOSK, kioskId, null);
        } catch (DeviceNotConnectedException e) {
            // Khách thử lại nhiều lần chỉ ghi một lần.
            if (!events.has(o.getId(), "LOCKER_OPEN_FAILED")) {
                events.record(o.getId(), "LOCKER_OPEN_FAILED", o.getStatus(), o.getStatus(),
                        Map.of("purpose", purpose, "problem", e.getMessage()));
            }
            return new LockerScan(LockerOutcome.LOCKER_PROBLEM, o, a.getPurpose(), compartment, null, null,
                    "Tủ đang mất kết nối, mời gặp nhân viên");
        }
        return new LockerScan(LockerOutcome.OPENED, o, a.getPurpose(), compartment, null, null, message);
    }

    /** Vé tìm được; tra bằng mã đơn mà đơn không có vé đang hiệu lực thì ticket null, kèm đơn để báo trạng thái. */
    private static final class Found {
        private final LockerAssignment ticket;
        private final Order order;
        private final LaundryJob job;

        private Found(LockerAssignment ticket, Order order, LaundryJob job) {
            this.ticket = ticket;
            this.order = order;
            this.job = job;
        }
    }

    /**
     * Tra mã đơn khi không có vé đang hiệu lực: nhân viên đã lấy đồ khỏi tủ, chưa cất đồ sạch vào ngăn trả. Báo trạng thái
     * thay vì lỗi "Đơn không có vé locker đang hiệu lực" (UAT A7c); kiosk hiện báo giá và số còn phải trả khi nhận đồ.
     * Không mở ngăn, không tạo phiếu trả tiền.
     */
    static LockerScan withoutTicket(Order o, LaundryJob j) {
        switch (j.getStage()) {
            case DROPPED_OFF:
            case RECEIVED:
            case QUOTED:
            case PROCESSING:
                return new LockerScan(LockerOutcome.NOT_READY, o, LockerAssignment.Purpose.PICK_UP, null, j.getDueAt(), null,
                        "Cửa hàng đang giặt đồ của bạn");
            case PICKED_UP:
            case CANCELLED:
                return new LockerScan(LockerOutcome.USED, o, LockerAssignment.Purpose.PICK_UP, null, null, null,
                        "Đơn đã kết thúc");
            case UNCLAIMED:
                return new LockerScan(LockerOutcome.USED, o, LockerAssignment.Purpose.PICK_UP, null, null, null,
                        "Đồ đã chuyển ra kho, mời gặp nhân viên");
            default:
                return new LockerScan(LockerOutcome.USED, o, LockerAssignment.Purpose.DROP_OFF, null, null, null,
                        "Đơn chưa có ngăn tủ, mời gặp nhân viên");
        }
    }

    private Found findTicket(String ticketToken, String orderCode, String phoneLast4, String otp) {
        if (ticketToken != null && !ticketToken.isBlank()) {
            Optional<LockerAssignment> ticket = assignments.findByTicketTokenHash(QrCodes.hash(ticketToken));
            if (!ticket.isPresent() || ticket.get().getPurpose() == LockerAssignment.Purpose.FOUND_ITEM) {
                throw BusinessException.notFound("vé locker");
            }
            return new Found(ticket.get(), null, null);
        }
        if (otp != null && !otp.isBlank()) {
            String code = otp.replace(" ", "").trim();
            if (!code.matches("\\d{6}")) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Mã mở tủ gồm 6 chữ số");
            }
            Optional<LockerAssignment> ticket = assignments.findByOtpHashAndActiveTrue(qr.lockerOtpHash(code));
            if (!ticket.isPresent() || ticket.get().getPurpose() == LockerAssignment.Purpose.FOUND_ITEM) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "Mã mở tủ không đúng hoặc đã hết hạn");
            }
            return new Found(ticket.get(), null, null);
        }
        if (orderCode == null || phoneLast4 == null || !phoneLast4.matches("\\d{4}")) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Quét vé locker, hoặc nhập mã đơn và 4 số cuối điện thoại");
        }
        Optional<Order> foundOrder = orders.findByCode(orderCode.trim().toUpperCase());
        if (!foundOrder.isPresent() || foundOrder.get().getService() != Order.Service.LAUNDRY) {
            throw BusinessException.notFound("đơn giặt hộ");
        }
        Order o = foundOrder.get();
        // Khách có tài khoản: SĐT của tài khoản; khách vãng lai đặt tại kiosk: SĐT đã nhập lúc đặt.
        String phone = o.getGuestPhone();
        if (o.getCustomerId() != null) {
            Optional<User> customer = users.findById(o.getCustomerId());
            if (customer.isPresent() && customer.get().getPhone() != null) {
                phone = customer.get().getPhone();
            }
        }
        if (phone == null || !Phones.lastFour(phone).equals(phoneLast4)) throw BusinessException.notFound("đơn giặt hộ");
        LaundryJob j = jobs.findById(o.getId()).get();
        LockerAssignment.Purpose purpose = j.getStage() == LaundryJob.Stage.READY
                ? LockerAssignment.Purpose.PICK_UP : LockerAssignment.Purpose.DROP_OFF;
        Optional<LockerAssignment> ticket = assignments.findFirstByOrderIdAndPurposeAndActiveTrue(o.getId(), purpose);
        if (!ticket.isPresent()) return new Found(null, o, j);
        return new Found(ticket.get(), null, null);
    }

    // ==================================================================================
    // Tủ báo đóng cửa
    // ==================================================================================

    /** Bo tủ: COMPARTMENT_CLOSED {accessId, compartment, opened}; OPEN_FAILED {accessId, reason}. accessId = commandId. */
    @EventListener
    @Transactional
    public void onLockerAuth(DeviceEvents.Auth e) {
        if (e.getLockerId() == null) return;
        JsonNode b = e.getBody();
        UUID commandId = uuid(b.path("accessId").asString(null));
        DeviceCommand cmd = devices.find(commandId);
        if (cmd == null || cmd.getLockerAssignmentId() == null) return;
        Optional<LockerAssignment> found = assignments.findById(cmd.getLockerAssignmentId());
        if (!found.isPresent()) return;
        if (found.get().getPurpose() == LockerAssignment.Purpose.FOUND_ITEM) return; // order.FoundItemLocker lo phần này
        if (fromOtherBoard(cmd, e, found.get().getOrderId(), events)) return;
        // Đơn trước, phiếu ngăn sau: cùng thứ tự với quét vé và xác nhận ở kiosk để hai bên không chờ nhau (UAT G71).
        Order o = orders.lock(found.get().getOrderId()).get();
        LockerAssignment a = assignments.lock(found.get().getId()).get();
        String purpose = purposeOf(cmd);
        switch (e.getType()) {
            case "COMPARTMENT_CLOSED": {
                if (!b.path("opened").asBoolean(false)) {
                    events.device(a.getOrderId(), "LOCKER_CLOSED_UNUSED", e.getDeviceId(), Map.of("purpose", purpose));
                    return;
                }
                // Chỉ ghi khi cửa thật sự đã mở rồi đóng: cũng là bằng chứng công tắc cửa của ngăn này còn dùng được.
                a.setLastClosedAt(clock.instant());
                LaundryJob j = jobs.locked(a.getOrderId());
                switch (purpose) {
                    case OPEN_DROP_OFF:
                    case OPEN_STAFF_DROP_OFF:
                        markDroppedOff(o, j, a);
                        break;
                    case OPEN_STAFF_COLLECT:
                        markReceived(o, j, cmd.getRequestedBy());
                        break;
                    case OPEN_STAFF_RETURN:
                        markReady(o, j);
                        break;
                    case OPEN_PICKUP:
                    case OPEN_STAFF_PICKUP:
                        markPickedUp(o, j);
                        break;
                    default:
                        log.debug("[LOCKER] closed with unknown purpose {}", purpose);
                        break;
                }
                break;
            }
            case "OPEN_FAILED":
                events.device(a.getOrderId(), "LOCKER_OPEN_FAILED", e.getDeviceId(),
                        Map.of("purpose", purpose, "reason", b.path("reason").asString("")));
                break;
            default:
                break;
        }
    }

    /**
     * KT-24: tin của tủ phải đến từ đúng bo đã nhận lệnh mở. Bo khác (bo giả, bo gắn nhầm tủ) gửi lại accessId thì bỏ qua,
     * ghi cảnh báo và sự kiện kỹ thuật vào đơn. Trả true khi phải bỏ qua.
     */
    public static boolean fromOtherBoard(DeviceCommand cmd, DeviceEvents.Auth e, UUID orderId, OrderEventLog events) {
        if (java.util.Objects.equals(cmd.getDeviceId(), e.getDeviceId())) return false;
        log.warn("[LOCKER] {} from {} ignored: command {} was sent to {}", e.getType(), e.getDeviceId(), cmd.getId(),
                cmd.getDeviceId());
        if (orderId != null) {
            events.device(orderId, "LOCKER_AUTH_DEVICE_MISMATCH", e.getDeviceId(),
                    Map.of("type", String.valueOf(e.getType()), "expectedDevice", cmd.getDeviceId()));
        }
        return true;
    }

    // ==================================================================================
    // Nhân viên
    // ==================================================================================

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Opened {
        private final String compartment;
        private final UUID commandId;

        public Opened(String compartment, UUID commandId) {
            this.compartment = compartment;
            this.commandId = commandId;
        }
    }

    /** Mở ngăn gửi đồ để lấy đồ đi giặt. Đóng cửa xong (bo báo) thì đơn chuyển RECEIVED. */
    @Transactional
    public Opened collect(UUID orderId, String reason) {
        Order o = lockOpen(orderId);
        LaundryJob j = jobs.locked(orderId);
        if (j.getStage() == LaundryJob.Stage.AWAITING_DROP_OFF) {
            throw new BusinessException(ErrorCode.ORDER_STATE,
                    "Chưa ghi nhận khách bỏ đồ: xác nhận khách đã gửi đồ trước khi mở ngăn lấy đồ");
        }
        if (j.getStage() != LaundryJob.Stage.DROPPED_OFF) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Đồ không còn ở ngăn gửi đồ");
        }
        acceptIfFree(o, j);
        LockerAssignment a = activeTicket(o, LockerAssignment.Purpose.DROP_OFF);
        return staffOpen(a, OPEN_STAFF_COLLECT, reason == null || reason.isBlank() ? COLLECT_REASON : reason);
    }

    /** Xác nhận đã lấy đồ khỏi tủ (khi bo không báo đóng cửa). */
    @Transactional
    public LaundryJob receive(UUID orderId) {
        Order o = lockOpen(orderId);
        LaundryJob j = jobs.locked(orderId);
        if (j.getStage() != LaundryJob.Stage.DROPPED_OFF) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn không ở bước chờ lấy đồ");
        }
        acceptIfFree(o, j);
        markReceived(o, j, Actor.userId());
        return j;
    }

    @Transactional(readOnly = true)
    public Order order(UUID orderId) {
        Optional<Order> found = orders.findById(orderId);
        if (!found.isPresent() || found.get().getService() != Order.Service.LAUNDRY) {
            throw BusinessException.notFound("đơn giặt hộ");
        }
        return found.get();
    }

    /** Nhân viên tiếp nhận đơn: đồ đã ở trong tủ, người này chịu trách nhiệm lấy đồ, cân và giặt. */
    @Transactional
    public LaundryJob accept(UUID orderId) {
        Order o = lockOpen(orderId);
        LaundryJob j = jobs.locked(orderId);
        if (j.getStage() != LaundryJob.Stage.DROPPED_OFF) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Chỉ tiếp nhận khi khách đã gửi đồ vào tủ");
        }
        UUID me = Actor.userId();
        if (j.getAcceptedBy() != null && !j.getAcceptedBy().equals(me)) {
            String who = "nhân viên khác";
            Optional<User> acceptedBy = users.findById(j.getAcceptedBy());
            if (acceptedBy.isPresent() && acceptedBy.get().getFullName() != null) {
                who = acceptedBy.get().getFullName();
            }
            throw new BusinessException(ErrorCode.CONFLICT, "Đơn đã được " + who + " tiếp nhận");
        }
        acceptIfFree(o, j);
        return j;
    }

    /**
     * Chặn ghi đè từ màn cũ (UAT A7a: hai nhân viên cùng làm một đơn, báo giá 3 kg trên màn cũ đè báo giá 4 kg đã gửi khách).
     * {@code expected} null: client cũ không gửi phiên bản, bỏ qua.
     */
    /**
     * Các nhóm theo kg không được cộng lại nhiều hơn số đã cân (UAT A7d: cân 4 kg, chia nhóm 7 kg, báo giá 132.000 đ thay vì
     * 72.000 đ). Ít hơn thì cho qua: có thể chưa chia hết đồ hoặc có món không nhận giặt.
     */
    static void ensureGroupsWithinWeight(BigDecimal measuredWeightKg, BigDecimal groupedKg) {
        if (measuredWeightKg == null || groupedKg == null) return;
        if (groupedKg.compareTo(measuredWeightKg.add(new BigDecimal("0.001"))) > 0) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Các nhóm theo kg cộng lại "
                    + Kilograms.format(groupedKg) + ", nhiều hơn số đã cân " + Kilograms.format(measuredWeightKg));
        }
    }

    static void ensureVersion(LaundryJob j, Long expected, String hint) {
        if (expected != null && expected != j.getVersion()) {
            throw new BusinessException(ErrorCode.CONFLICT, "Đơn vừa được cập nhật (" + hint + "). Xem lại rồi làm tiếp.");
        }
    }

    private void acceptIfFree(Order o, LaundryJob j) {
        if (j.getAcceptedBy() != null) return;
        j.setAcceptedBy(Actor.userId());
        j.setAcceptedAt(clock.instant());
        events.record(o.getId(), "LAUNDRY_ACCEPTED", o.getStatus(), o.getStatus(), Map.of());
    }

    /**
     * Nhân viên xác nhận khách đã bỏ đồ vào ngăn (tủ không ghi nhận, vd. công tắc cửa lỗi): đơn sang bước chờ tiếp nhận.
     * Bắt buộc lý do, ghi audit.
     */
    @Transactional
    public LaundryJob confirmDroppedOff(UUID orderId, String rawReason) {
        String reason = Reasons.require(rawReason);
        Order o = lockOpen(orderId);
        LaundryJob j = jobs.locked(orderId);
        if (j.getStage() != LaundryJob.Stage.AWAITING_DROP_OFF || o.getStatus() == Order.Status.HOLD) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn chưa thanh toán hoặc đã ghi nhận gửi đồ");
        }
        LockerAssignment a = activeTicket(o, LockerAssignment.Purpose.DROP_OFF);
        events.record(o.getId(), "STAFF_CONFIRMED_DROP_OFF", o.getStatus(), o.getStatus(), Map.of("reason", reason));
        markDroppedOff(o, j, a);
        audit.user("LAUNDRY_DROP_OFF_CONFIRMED", "order", orderId.toString(), reason, null, Map.of("code", o.getCode()));
        return j;
    }

    /** Thời gian sau lần mở ngăn mà khách còn xác nhận được tại kiosk. */
    static final Duration CONFIRM_WINDOW = Duration.ofMinutes(15);

    /**
     * Khách xác nhận tại kiosk "đã bỏ đồ và đóng cửa" / "đã lấy đồ và đóng cửa" ngay sau khi ngăn mở (không phụ thuộc
     * cảm biến cửa của tủ). Chỉ trong {@link #CONFIRM_WINDOW} sau lần mở ngăn đó.
     */
    @Transactional
    public LaundryJob confirmAtKiosk(UUID orderId, LockerAssignment.Purpose purpose) {
        Order o = lockOpen(orderId);
        return confirmUse(o, jobs.locked(orderId), purpose, false);
    }

    /**
     * Như {@link #confirmAtKiosk} nhưng khách bấm trên app / web, có thể không đứng ở tủ. Bấm lại sau khi đã ghi nhận (bo báo
     * đóng cửa trước, hoặc bấm hai lần) thì không báo lỗi.
     */
    @Transactional
    public Order confirmByCustomer(UUID customerId, UUID orderId, LockerAssignment.Purpose purpose) {
        Order o = lockOwned(customerId, orderId);
        LaundryJob j = jobs.locked(orderId);
        if (purpose == LockerAssignment.Purpose.PICK_UP && j.getStage() == LaundryJob.Stage.PICKED_UP) return o;
        if (purpose == LockerAssignment.Purpose.DROP_OFF && j.getDroppedOffAt() != null) return o;
        if (!o.isOpen()) throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn đã kết thúc");
        confirmUse(o, j, purpose, true);
        return o;
    }

    /** {@code remote}: khách bấm trên app / web. */
    private LaundryJob confirmUse(Order o, LaundryJob j, LockerAssignment.Purpose purpose, boolean remote) {
        UUID orderId = o.getId();
        Optional<LockerAssignment> opened = assignments.findFirstByOrderIdAndPurposeAndActiveTrue(orderId, purpose);
        if (!opened.isPresent()) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn không có ngăn tủ đang mở cho bước này");
        }
        LockerAssignment a = opened.get();
        Instant now = clock.instant();
        // Lần mở trước lúc đồ sẵn sàng là của nhân viên cất đồ, không phải của khách: kiosk chỉ hỏi sau khi khách mở ngăn, còn
        // app / web thì khách ở nhà cũng bấm được.
        boolean openedByStaffOnly = remote && purpose == LockerAssignment.Purpose.PICK_UP && a.getLastOpenedAt() != null
                && j.getReadyAt() != null && a.getLastOpenedAt().isBefore(j.getReadyAt());
        if (a.getLastOpenedAt() == null || openedByStaffOnly || a.getLastOpenedAt().plus(CONFIRM_WINDOW).isBefore(now)) {
            throw new BusinessException(ErrorCode.ORDER_STATE, remote
                    ? "Ngăn chưa được mở gần đây. Bấm mở lại ngăn rồi xác nhận." : "Ngăn chưa được mở gần đây, mời quét lại vé");
        }
        // Nhận đồ xong là nhả ngăn cho khách khác. Công tắc cửa đã dùng được ở lần giữ ngăn này mà chưa báo mở rồi đóng sau lần
        // mở vừa rồi thì đồ còn trong ngăn (bo báo đóng cửa thì đơn đã tự hoàn tất). Công tắc hỏng thì tin lời khách.
        if (remote && purpose == LockerAssignment.Purpose.PICK_UP && a.getLastClosedAt() != null
                && a.getLastClosedAt().isBefore(a.getLastOpenedAt())) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Tủ chưa thấy cửa ngăn mở rồi đóng lại. Lấy đồ, đóng chặt cửa rồi"
                    + " bấm lại; cửa chưa bật thì mở lại ngăn.");
        }
        if (!remote) ensureDoorAllowsConfirm(a, purpose, false);
        else if (purpose == LockerAssignment.Purpose.DROP_OFF) ensureDoorAllowsConfirm(a, purpose, true);
        Map<String, String> via = remote ? Map.of("via", "APP") : Map.of();
        if (purpose == LockerAssignment.Purpose.DROP_OFF) {
            if (j.getStage() == LaundryJob.Stage.AWAITING_DROP_OFF) {
                events.record(o.getId(), "CUSTOMER_CONFIRMED_DROP_OFF", o.getStatus(), o.getStatus(), via);
                markDroppedOff(o, j, a);
            }
        } else if (j.getStage() == LaundryJob.Stage.READY) {
            if (!o.fullyPaid()) throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn còn chưa thanh toán đủ");
            events.record(o.getId(), "CUSTOMER_CONFIRMED_PICK_UP", o.getStatus(), o.getStatus(), via);
            markPickedUp(o, j);
        }
        return j;
    }

    /**
     * UAT V2 (KIO-20): khách bấm xác nhận ở kiosk, hoặc báo đã gửi đồ trên điện thoại (L3-01), phải khớp công tắc cửa. Chỉ đối chiếu khi tủ đang kết nối và công tắc cửa
     * của ngăn đã từng báo "đóng" ({@code doorSeenClosedAt}); tủ mất kết nối hoặc công tắc chưa từng báo thì tin lời khách.
     */
    private void ensureDoorAllowsConfirm(LockerAssignment a, LockerAssignment.Purpose purpose, boolean remote) {
        Optional<com.laundry.locker.LockerCompartment> found = compartments.findById(a.getCompartmentId());
        if (!found.isPresent() || found.get().getDoorSeenClosedAt() == null) return;
        LockerAllocator.Place place = allocator.place(a.getCompartmentId());
        if (!devices.isLockerOnline(place.getLockerId())) return;
        String refusal = remote ? remoteDropOffRefusal(found.get(), a, place.label()) : doorRefusal(found.get(), a, purpose, place.label());
        if (refusal != null) throw new BusinessException(ErrorCode.ORDER_STATE, refusal);
    }

    /** Như {@link #doorRefusal} khi gửi đồ, nói với khách đang cầm điện thoại đứng trước tủ (L3-01). */
    static String remoteDropOffRefusal(com.laundry.locker.LockerCompartment c, LockerAssignment a, String label) {
        if (Boolean.FALSE.equals(c.getDoorClosed())) {
            return "Cửa ngăn " + label + " còn mở. Đóng chặt cửa rồi bấm lại.";
        }
        if (!Boolean.TRUE.equals(c.getDoorClosed())) return null;
        if (Boolean.TRUE.equals(c.getUnlocked())) {
            return "Ngăn " + label + " đang mở khóa. Kéo cửa ra, bỏ đồ vào, đóng chặt cửa rồi bấm lại.";
        }
        boolean used = a.getLastClosedAt() != null
                && (a.getLastOpenedAt() == null || !a.getLastClosedAt().isBefore(a.getLastOpenedAt()));
        return used ? null : "Tủ chưa thấy cửa ngăn " + label + " được kéo ra. Bấm mở lại ngăn, bỏ đồ vào, đóng chặt cửa rồi bấm lại;"
                + " đã bỏ đồ rồi thì gọi cửa hàng.";
    }

    /**
     * Câu từ chối theo trạng thái ngăn hiện tại, null khi cửa cho thấy khách đã mở rồi đóng lại. FOUND_ITEM: nhân viên cất đồ
     * bỏ quên trên trang quản lý (HT5-05), cùng phép kiểm, câu nói với nhân viên.
     */
    public static String doorRefusal(com.laundry.locker.LockerCompartment c, LockerAssignment a, LockerAssignment.Purpose purpose,
                                     String label) {
        boolean unlocked = Boolean.TRUE.equals(c.getUnlocked());
        boolean staff = purpose == LockerAssignment.Purpose.FOUND_ITEM;
        if (staff && Boolean.FALSE.equals(c.getDoorClosed())) {
            return "Cửa ngăn " + label + " còn mở. Đóng chặt cửa rồi bấm lại.";
        }
        String action = purpose == LockerAssignment.Purpose.PICK_UP ? "lấy đồ" : "bỏ đồ";
        if (unlocked && Boolean.TRUE.equals(c.getDoorClosed())) {
            if (staff) return "Ngăn " + label + " đang mở khóa. Kéo cửa ra, bỏ đồ vào, đóng chặt rồi bấm lại.";
            return "Ngăn " + label + " đang mở khóa, kéo cửa ra " + action + " rồi đóng lại. Kiosk tự ghi nhận khi cửa đóng.";
        }
        if (Boolean.FALSE.equals(c.getDoorClosed())) {
            return "Cửa ngăn " + label + " còn mở. Đóng chặt cửa, kiosk tự ghi nhận.";
        }
        if (!unlocked && Boolean.TRUE.equals(c.getDoorClosed()) && (a.getLastClosedAt() == null
                || (a.getLastOpenedAt() != null && a.getLastClosedAt().isBefore(a.getLastOpenedAt())))) {
            if (staff) {
                return "Tủ không thấy cửa ngăn " + label + " được kéo ra. Bấm Mở lại ngăn để bỏ đồ, hoặc cất đồ ở kệ.";
            }
            return "Tủ không thấy cửa ngăn " + label + " được kéo ra. Chưa " + action + " thì bấm Mở lại ngăn; đã "
                    + action + " rồi thì gọi nhân viên.";
        }
        return null;
    }

    /** Nhắc lại khách tới nhận đồ (đồ đã cất vào tủ). */
    @Transactional
    public LaundryJob remindPickUp(UUID orderId) {
        Order o = lockOpen(orderId);
        LaundryJob j = jobs.locked(orderId);
        if (j.getStage() != LaundryJob.Stage.READY) throw new BusinessException(ErrorCode.ORDER_STATE, "Đồ chưa cất vào tủ");
        if (o.getCustomerId() == null) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Khách không có tài khoản, hãy gọi " + o.getGuestPhone());
        }
        notifyReady(o, j, "laundry-ready:" + o.getId() + ":" + clock.instant().toEpochMilli());
        events.record(o.getId(), "LAUNDRY_REMINDED", o.getStatus(), o.getStatus(), Map.of());
        return j;
    }


    /**
     * HT4-23: mở ngăn để lấy đồ quá hạn trước khi bấm chuyển ra kho. Mở kiểu kiểm tra: khách còn nợ vẫn mở được, và đóng cửa
     * không ghi thành khách đã nhận đồ.
     */
    @Transactional
    public Opened openForStorage(UUID orderId) {
        Order o = lockOpen(orderId);
        requireStorageOver(jobs.locked(orderId));
        LockerAllocator.Place p = allocator.place(activeTicket(o, LockerAssignment.Purpose.PICK_UP).getCompartmentId());
        return openCompartment(p.getLockerId(), p.getCompartmentNo(), CompartmentAction.INSPECT, STORAGE_REASON);
    }

    /** Chỉ lấy đồ ra kho khi đồ đang ở tủ trả và đã hết thời gian lưu miễn phí. */
    private void requireStorageOver(LaundryJob j) {
        if (j.getStage() != LaundryJob.Stage.READY) throw new BusinessException(ErrorCode.ORDER_STATE, "Đồ chưa ở tủ trả đồ");
        if (j.getFreeStorageUntil() == null || !clock.instant().isAfter(j.getFreeStorageUntil())) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Đồ còn trong thời gian lưu miễn phí");
        }
    }

    /**
     * Quá hạn lưu miễn phí mà khách chưa tới (UAT G35): nhân viên đã lấy đồ khỏi tủ đem cất kho. Ngăn nhả cho khách khác, phí
     * lưu dừng ở mức hiện tại. Đơn vẫn mở: khách trả nốt như thường rồi nhận đồ từ nhân viên ({@link #confirmPickedUp}).
     */
    @Transactional
    public LaundryJob markUnclaimed(UUID orderId, String rawReason) {
        String reason = Reasons.require(rawReason);
        Order o = lockOpen(orderId);
        LaundryJob j = jobs.locked(orderId);
        requireStorageOver(j);
        if (payments.hasOpenIntent(orderId)) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Khách đang thanh toán đơn này, thử lại sau ít phút");
        }
        chargeStorage(orderId);
        LockerAssignment a = activeTicket(o, LockerAssignment.Purpose.PICK_UP);
        String compartment = allocator.place(a.getCompartmentId()).label();
        allocator.release(a);
        j.setStage(LaundryJob.Stage.UNCLAIMED);
        events.record(o.getId(), "LAUNDRY_UNCLAIMED", o.getStatus(), o.getStatus(),
                Map.of("reason", reason, "compartment", compartment, "storageFee", j.getStorageFeeAmount()));
        long remaining = o.remainingAmount();
        notifications.enqueue(Notification.Type.LAUNDRY_READY, o.getId(), o.getCustomerId(), "Đồ giặt hộ đã chuyển ra kho",
                "Đơn " + o.getCode() + " quá thời gian lưu ở tủ nên cửa hàng đã cất đồ vào kho. "
                        + (remaining > 0 ? "Trả nốt " + Money.format(remaining) + " rồi gặp" : "Mời gặp") + " nhân viên để nhận đồ.",
                null, "laundry-unclaimed:" + o.getId());
        audit.user("LAUNDRY_UNCLAIMED", "order", orderId.toString(), reason, null,
                Map.of("code", o.getCode(), "compartment", compartment));
        return j;
    }

    /** Bảng giá đơn giữ từ lúc đặt, theo thứ tự hiện ở bảng giá. */
    public List<LaundryPriceItem> pricesOf(UUID orderId) {
        return jdbc.query("select price_item_id, code, name, category, unit_price, display_order, base from laundry_job_prices\n"
                + "where order_id = ? order by category, display_order, name", (rs, i) -> {
            LaundryPriceItem p = new LaundryPriceItem();
            p.setId(rs.getObject(1, UUID.class));
            p.setCode(rs.getString(2));
            p.setName(rs.getString(3));
            p.setCategory(LaundryPriceItem.Category.valueOf(rs.getString(4)));
            p.setUnitPrice(rs.getLong(5));
            p.setDisplayOrder(rs.getInt(6));
            p.setBase(rs.getBoolean(7));
            return p;
        }, orderId);
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class QuoteItem {
        private final UUID priceItemId;
        private final BigDecimal quantity;

        public QuoteItem(UUID priceItemId, BigDecimal quantity) {
            this.priceItemId = priceItemId;
            this.quantity = quantity;
        }
    }

    /**
     * Phân loại, cân từng nhóm và báo giá cuối: nhóm theo kg (số kg cân được), theo chiếc / bộ, ủi theo món, món không
     * nhận giặt, phụ phí giặt nhanh. {@code measuredWeightKg}: tổng khối lượng cân được để ghi nhận; null thì lấy tổng các
     * nhóm theo kg. Báo khách số còn phải trả.
     */
    @Transactional
    public LaundryJob quote(UUID orderId, BigDecimal measuredWeightKg, List<QuoteItem> items, List<String> rejectedItems,
                            String note) {
        return quote(orderId, measuredWeightKg, items, rejectedItems, note, null);
    }

    /** {@code expectedVersion}: phiên bản đơn lúc nhân viên mở form báo giá; khác thì từ chối (UAT A7a). */
    @Transactional
    public LaundryJob quote(UUID orderId, BigDecimal measuredWeightKg, List<QuoteItem> items, List<String> rejectedItems,
                            String note, Long expectedVersion) {
        Order o = lockOpen(orderId);
        LaundryJob j = jobs.locked(orderId);
        ensureVersion(j, expectedVersion, "có thể đã có báo giá mới");
        if (j.getStage() != LaundryJob.Stage.RECEIVED && j.getStage() != LaundryJob.Stage.QUOTED) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Chỉ báo giá sau khi đã lấy đồ và trước khi giặt");
        }
        StoreSettings s = store.settings();
        Map<UUID, LaundryPriceItem> prices = new LinkedHashMap<>();
        for (LaundryPriceItem p : pricesOf(orderId)) prices.put(p.getId(), p);
        List<LaundryPricing.ItemInput> inputs = new ArrayList<>();
        List<UUID> itemIds = new ArrayList<>();
        BigDecimal weighedKg = BigDecimal.ZERO;
        List<QuoteItem> lines = items == null ? new ArrayList<QuoteItem>() : items;
        for (QuoteItem qi : lines) {
            LaundryPriceItem p = prices.get(qi.getPriceItemId());
            if (p == null) {
                throw BusinessException.notFound("mục trong bảng giá lúc đặt");
            }
            LaundryPricing.LineType type;
            switch (p.getCategory()) {
                case PER_KG:
                    type = LaundryPricing.LineType.WEIGHT;
                    if (qi.getQuantity() != null) {
                        weighedKg = weighedKg.add(qi.getQuantity());
                    }
                    break;
                case IRONING:
                    type = LaundryPricing.LineType.IRONING;
                    break;
                default:
                    // Theo chiếc và theo bộ: cùng loại dòng "món" (tên mục giá đã nói đơn vị).
                    type = LaundryPricing.LineType.SPECIAL_ITEM;
                    break;
            }
            inputs.add(new LaundryPricing.ItemInput(type, p.getName(), qi.getQuantity(), p.getUnitPrice()));
            itemIds.add(p.getId());
        }
        if (lines.isEmpty() && measuredWeightKg != null) {
            // Báo giá kiểu cũ (chỉ tổng số kg, không chia nhóm): cả đơn tính theo giá cơ bản đã chụp lúc đặt.
            inputs.add(new LaundryPricing.ItemInput(LaundryPricing.LineType.WEIGHT, "Giặt sấy", measuredWeightKg,
                    j.getPricePerKg()));
            itemIds.add(null);
            weighedKg = measuredWeightKg;
        }
        List<String> rejected = rejectedItems == null ? new ArrayList<String>() : rejectedItems;
        for (String r : rejected) {
            if (r == null || r.isBlank()) continue;
            inputs.add(new LaundryPricing.ItemInput(LaundryPricing.LineType.REJECTED_ITEM, "Không nhận giặt: " + r.strip(),
                    BigDecimal.ONE, 0));
            itemIds.add(null);
        }
        BigDecimal measured = measuredWeightKg != null ? measuredWeightKg : weighedKg;
        if (measured.signum() < 0 || measured.compareTo(new BigDecimal("999")) > 0) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Khối lượng cân được không hợp lệ");
        }
        ensureGroupsWithinWeight(measuredWeightKg, weighedKg);
        LaundryPricing.Quote q;
        try {
            long minimumWash = LaundryPricing.minimumWash(j.getMinimumAmount(), j.getExpressFeeAmount(),
                    j.getExpressSurchargePercent(), s.getLaundryMinWeightKg(), j.getPricePerKg());
            q = LaundryPricing.quote(s.getLaundryWeightStepKg(), j.getExpressFeeAmount(), j.getExpressSurchargePercent(),
                    j.getMinimumAmount(), minimumWash, s.getLaundryMinWeightKg(), inputs);
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, ex.getMessage());
        }
        // Sửa báo giá: phiếu thu theo giá cũ không còn đúng (UAT G34).
        payments.cancelPending(orderId);
        UUID by = Actor.userId();
        jdbc.update("delete from laundry_job_items where order_id = ?", orderId);
        int itemIndex = 0;
        for (LaundryPricing.Line line : q.getLines()) {
            // Dòng phụ phí giặt nhanh và dòng bù mức tối thiểu không gắn mục giá; các dòng khác theo đúng thứ tự đã nhập.
            UUID priceItemId = null;
            if (line.getType() != LaundryPricing.LineType.EXPRESS_SURCHARGE
                    && line.getType() != LaundryPricing.LineType.MINIMUM_TOPUP) {
                priceItemId = itemIds.get(itemIndex++);
            }
            String insertSql = "insert into laundry_job_items (order_id, line_type, price_item_id, description, quantity, unit_price,\n"
                    + "                               amount, created_by, created_at)\n"
                    + "values (?, ?, ?, ?, ?, ?, ?, ?, clock_timestamp())\n";
            jdbc.update(insertSql, orderId, line.getType().name(), priceItemId, line.getDescription(), line.getQuantity(),
                    line.getUnitPrice(), line.getAmount(), by);
        }
        Instant now = clock.instant();
        j.setMeasuredWeightKg(measured);
        j.setBillableWeightKg(q.getBillableWeightKg());
        j.setQuotedAmount(q.getAmount());
        j.setQuotedAt(now);
        j.setQuotedBy(by);
        if (note != null && !note.isBlank()) j.setStaffNote(note.strip());
        boolean requote = j.getStage() == LaundryJob.Stage.QUOTED;
        j.setStage(LaundryJob.Stage.QUOTED);
        o.setTotalAmount(j.amountDue());
        events.record(o.getId(), "LAUNDRY_QUOTED", o.getStatus(), o.getStatus(), Map.of("weightKg", measured,
                "billableKg", q.getBillableWeightKg(), "amount", q.getAmount()));
        long remaining = o.remainingAmount();
        long overpaid = o.getPaidAmount() - o.getTotalAmount();
        notifications.enqueue(Notification.Type.LAUNDRY_QUOTED, o.getId(), o.getCustomerId(),
                requote ? "Cửa hàng đã sửa báo giá" : "Đã cân đồ giặt hộ", "Đơn " + o.getCode() + ": " + weightText(q.getBillableWeightKg())
                        + "tổng " + Money.format(q.getAmount())
                        + (remaining > 0 ? ". Còn phải trả " + Money.format(remaining) + " trước khi nhận đồ."
                        : overpaid > 0 ? ". Bạn đã trả dư " + Money.format(overpaid) + ". " + CancellationRules.MONEY_HELP + "." : "."),
                null, "laundry-quote:" + o.getId() + ":" + now.getEpochSecond());
        return j;
    }

    /** "3,5 kg, " cho tin báo giá; đơn chỉ có đồ theo chiếc / bộ thì bỏ phần kg. */
    static String weightText(BigDecimal billableKg) {
        if (billableKg == null || billableKg.signum() == 0) {
            return "";
        }
        return Kilograms.format(billableKg) + ", ";
    }

    /** Nhân viên bấm "Xong bước này": cập nhật bước đang làm và nhả ngay máy của các bước trước (L4-05, L5-16). */
    @Transactional
    public LaundryJob progress(UUID orderId, LaundryJob.Step step) {
        LaundryJob j = moveTo(orderId, step);
        releaseMachines(orderId, step);
        return j;
    }

    /**
     * Đổi bước vì nhân viên vừa chọn máy cho bước đó: đồ có thể còn ở máy của bước trước, nên chưa nhả máy nào. Máy giặt được
     * nhả khi máy sấy chạy (LaundryMachineService.releaseEmptiedWashers).
     */
    @Transactional
    LaundryJob progressByMachine(UUID orderId, LaundryJob.Step step) {
        return moveTo(orderId, step);
    }

    private LaundryJob moveTo(UUID orderId, LaundryJob.Step step) {
        Order o = lockOpen(orderId);
        LaundryJob j = jobs.locked(orderId);
        if (j.getStage() != LaundryJob.Stage.QUOTED && j.getStage() != LaundryJob.Stage.PROCESSING) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Báo giá trước khi bắt đầu giặt");
        }
        if (step == LaundryJob.Step.IRONING && !j.isIroningRequested()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Khách không chọn ủi");
        }
        if (j.getProcessingStep() != null && step.ordinal() < j.getProcessingStep().ordinal()) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Không quay lại bước trước");
        }
        requireNoMachineRunBefore(orderId, step);
        requireMachineStepsDone(orderId, j.getProcessingStep(), step);
        j.setStage(LaundryJob.Stage.PROCESSING);
        j.setProcessingStep(step);
        events.record(o.getId(), "LAUNDRY_STEP", o.getStatus(), o.getStatus(), Map.of("step", step));
        return j;
    }

    /** Giữ một ngăn trả đồ (vé nhận đồ mới) và mở ngăn để cất đồ sạch. Đóng cửa xong (bo báo) thì đơn READY. */
    @Transactional
    public Opened stockReturn(UUID orderId, String reason) {
        support.lockSchedule();
        lockOpen(orderId);
        LaundryJob j = jobs.locked(orderId);
        if (j.getStage() != LaundryJob.Stage.QUOTED && j.getStage() != LaundryJob.Stage.PROCESSING) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn chưa giặt xong hoặc đã cất vào tủ");
        }
        requireNoMachineRunBefore(orderId, null);
        requireMachineStepsDone(orderId, j.getProcessingStep(), null);
        releaseMachines(orderId, null);
        Instant now = clock.instant();
        // Đã giữ ngăn trả đồ thì dùng lại, chưa thì giữ ngăn mới.
        Optional<LockerAssignment> held = assignments.findFirstByOrderIdAndPurposeAndActiveTrue(orderId,
                LockerAssignment.Purpose.PICK_UP);
        LockerAssignment a;
        if (held.isPresent()) {
            a = held.get();
        } else {
            a = allocator.assign(orderId, LockerAssignment.Purpose.PICK_UP, now, now, null);
        }
        return staffOpen(a, OPEN_STAFF_RETURN, reason == null || reason.isBlank() ? RETURN_REASON : reason);
    }

    /** Xác nhận đã cất đồ vào ngăn trả đồ (khi bo không báo đóng cửa). */
    @Transactional
    public LaundryJob confirmReady(UUID orderId) {
        Order o = lockOpen(orderId);
        LaundryJob j = jobs.locked(orderId);
        Optional<LockerAssignment> pickUp = assignments.findFirstByOrderIdAndPurposeAndActiveTrue(orderId,
                LockerAssignment.Purpose.PICK_UP);
        if (!pickUp.isPresent()) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Chưa giữ ngăn trả đồ cho đơn này");
        }
        if (j.getStage() != LaundryJob.Stage.QUOTED && j.getStage() != LaundryJob.Stage.PROCESSING) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn không ở bước cất đồ vào tủ");
        }
        markReady(o, j);
        return j;
    }

    /** Nhân viên xác nhận khách đã nhận đồ (bo không báo đóng cửa), bắt buộc lý do. */
    @Transactional
    public LaundryJob confirmPickedUp(UUID orderId, String rawReason) {
        String reason = Reasons.require(rawReason);
        Order o = lockOpen(orderId);
        LaundryJob j = jobs.locked(orderId);
        if (j.getStage() != LaundryJob.Stage.READY && j.getStage() != LaundryJob.Stage.UNCLAIMED) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Đồ chưa ở tủ trả đồ");
        }
        if (!o.fullyPaid()) throw new BusinessException(ErrorCode.ORDER_STATE, "Khách chưa trả đủ tiền");
        markPickedUp(o, j);
        audit.user("LAUNDRY_PICKUP_CONFIRMED", "order", orderId.toString(), reason, null, Map.of("code", o.getCode()));
        return j;
    }

    /** Lý do mở ngăn từ bảng tủ đồ. */
    public enum CompartmentAction { COLLECT, RETURN, INSPECT }

    /**
     * Mở một ngăn từ bảng tủ đồ (Nhân viên, Chủ cửa hàng, Quản trị viên). COLLECT: lấy đồ khách gửi (đóng cửa xong đơn
     * chuyển RECEIVED); RETURN: cất đồ sạch vào ngăn trả đồ đã giữ (đóng cửa xong đơn READY); INSPECT: mở để kiểm tra,
     * bắt buộc lý do, không đổi bước của đơn.
     */
    @Transactional
    public Opened openCompartment(UUID lockerId, int no, CompartmentAction action, String reason) {
        Optional<com.laundry.locker.LockerCompartment> foundCompartment = compartments.findByLockerIdAndCompartmentNo(lockerId, no);
        if (!foundCompartment.isPresent()) {
            throw BusinessException.notFound("ngăn tủ");
        }
        com.laundry.locker.LockerCompartment c = foundCompartment.get();
        // Ngăn ngừng dùng vẫn mở được để lấy đồ còn trong ngăn hoặc kiểm tra, sửa; chỉ không cất đồ vào (KT-11).
        if (action == CompartmentAction.RETURN && !"ACTIVE".equals(c.getAdminStatus())) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Ngăn đang ngừng dùng");
        }
        Optional<LockerAssignment> held = assignments.findFirstByCompartmentIdAndActiveTrue(c.getId());
        switch (action) {
            case COLLECT: {
                if (!held.isPresent() || held.get().getPurpose() != LockerAssignment.Purpose.DROP_OFF) {
                    throw new BusinessException(ErrorCode.ORDER_STATE, "Ngăn không có đồ khách gửi");
                }
                LockerAssignment a = held.get();
                return collect(a.getOrderId(), reason);
            }
            case RETURN: {
                if (!held.isPresent() || held.get().getPurpose() != LockerAssignment.Purpose.PICK_UP) {
                    throw new BusinessException(ErrorCode.ORDER_STATE,
                            "Ngăn chưa được giữ để trả đồ: dùng Giặt hộ → Cất đồ vào tủ");
                }
                LockerAssignment a = held.get();
                lockOpen(a.getOrderId());
                LaundryJob j = jobs.locked(a.getOrderId());
                if (j.getStage() != LaundryJob.Stage.QUOTED && j.getStage() != LaundryJob.Stage.PROCESSING) {
                    throw new BusinessException(ErrorCode.ORDER_STATE, "Đồ của ngăn này đã được cất hoặc đã giao");
                }
                return staffOpen(a, OPEN_STAFF_RETURN, reason == null || reason.isBlank() ? RETURN_REASON : reason);
            }
            case INSPECT: {
                String why = Reasons.require(reason);
                LockerAllocator.Place place = allocator.place(c.getId());
                UUID commandId = UUID.randomUUID();
                Map<String, Object> fields = new LinkedHashMap<>();
                fields.put("compartment", no);
                fields.put("accessId", commandId.toString());
                fields.put("purpose", OPEN_STAFF_INSPECT);
                UUID heldId = null;
                if (held.isPresent()) {
                    heldId = held.get().getId();
                }
                devices.send(devices.lockerTarget(lockerId), new DeviceCommandService.Spec(commandId, "OPEN", fields,
                        DeviceCommand.Source.STAFF, why, null, heldId, null));
                if (held.isPresent()) {
                    // Không tính vào số lần khách mở: ngăn vừa được nhân viên kiểm, không phải "có thể đã có đồ".
                    LockerAssignment a = held.get();
                    events.record(a.getOrderId(), "LOCKER_OPENED", null, null,
                            Map.of("compartment", place.label(), "purpose", OPEN_STAFF_INSPECT, "reason", why));
                }
                audit.user("LOCKER_COMPARTMENT_INSPECTED", "locker", lockerId.toString(), why, null,
                        Map.of("compartment", place.label()));
                return new Opened(place.label(), commandId);
            }
            default:
                // Không xảy ra: mọi giá trị của CompartmentAction đã xử lý ở trên.
                throw new IllegalStateException("Unexpected action: " + action);
        }
    }

    /** Kiosk lỗi: nhân viên mở ngăn giúp khách gửi / nhận đồ, bắt buộc lý do. */
    @Transactional
    public Opened openForCustomer(UUID orderId, String rawReason) {
        String reason = Reasons.require(rawReason);
        Order o = lockOpen(orderId);
        LaundryJob j = jobs.locked(orderId);
        if (o.getStatus() == Order.Status.HOLD) throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn chưa thanh toán");
        Opened opened;
        if (j.getStage() == LaundryJob.Stage.AWAITING_DROP_OFF || j.getStage() == LaundryJob.Stage.DROPPED_OFF) {
            opened = staffOpen(activeTicket(o, LockerAssignment.Purpose.DROP_OFF), OPEN_STAFF_DROP_OFF, reason);
        } else if (j.getStage() == LaundryJob.Stage.READY) {
            if (!o.fullyPaid()) throw new BusinessException(ErrorCode.ORDER_STATE, "Khách chưa trả đủ tiền");
            opened = staffOpen(activeTicket(o, LockerAssignment.Purpose.PICK_UP), OPEN_STAFF_PICKUP, reason);
        } else {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Đồ đang ở cửa hàng, không có ngăn nào cần mở cho khách");
        }
        audit.user("LOCKER_OPENED_BY_STAFF", "order", orderId.toString(), reason, null,
                Map.of("compartment", opened.getCompartment()));
        return opened;
    }

    // ==================================================================================
    // Chuyển giai đoạn (dùng chung cho bo báo và nhân viên xác nhận)
    // ==================================================================================

    private void markDroppedOff(Order o, LaundryJob j, LockerAssignment a) {
        if (j.getStage() != LaundryJob.Stage.AWAITING_DROP_OFF) return;
        Instant now = clock.instant();
        j.setStage(LaundryJob.Stage.DROPPED_OFF);
        j.setDroppedOffAt(now);
        a.setUsedAt(now);
        if (o.getStatus() == Order.Status.CONFIRMED) {
            o.setCheckedInAt(now);
            setStatus(o, Order.Status.IN_PROGRESS, "LAUNDRY_DROPPED_OFF");
        }
        String compartment = allocator.place(a.getCompartmentId()).label();
        notifications.enqueue(Notification.Type.LAUNDRY_DROPPED_OFF, o.getId(), o.getCustomerId(),
                "Đã nhận đồ gửi", "Đơn " + o.getCode() + ": đồ đã vào ngăn " + compartment
                        + ". Cửa hàng sẽ cân và báo giá.", null, "laundry-drop:" + o.getId());
        // HT4-10: lúc này nhân viên mới có việc, tin lúc đặt chỉ báo sắp có đồ.
        notifications.notifyRole(Set.of(Role.STAFF), Notification.Type.LAUNDRY_IN_LOCKER_STORE,
                "Khách đã gửi đồ đơn " + o.getCode() + " vào ngăn " + compartment,
                "Ra tủ lấy đồ, cân rồi báo giá cho khách.", "/service-jobs?order=" + o.getId(), NotificationService.MEDIUM, "laundry-in-locker:" + o.getId());
    }

    private void markReceived(Order o, LaundryJob j, UUID by) {
        if (j.getStage() != LaundryJob.Stage.DROPPED_OFF && j.getStage() != LaundryJob.Stage.AWAITING_DROP_OFF) return;
        Instant now = clock.instant();
        StoreSettings s = store.settings();
        if (j.getDroppedOffAt() == null) j.setDroppedOffAt(now);
        j.setStage(LaundryJob.Stage.RECEIVED);
        j.setReceivedAt(now);
        j.setReceivedBy(by);
        j.setDueAt(now.plus(Duration.ofHours(j.isExpress() ? s.getLaundryExpressHours() : s.getLaundryStandardHours())));
        Optional<LockerAssignment> dropOff = assignments.findFirstByOrderIdAndPurposeAndActiveTrue(o.getId(),
                LockerAssignment.Purpose.DROP_OFF);
        if (dropOff.isPresent()) {
            allocator.release(dropOff.get());
        }
        if (o.getStatus() == Order.Status.CONFIRMED) {
            o.setCheckedInAt(now);
            setStatus(o, Order.Status.IN_PROGRESS, "LAUNDRY_RECEIVED");
        } else {
            events.record(o.getId(), "LAUNDRY_RECEIVED", o.getStatus(), o.getStatus(), Map.of("dueAt", j.getDueAt().toString()));
        }
    }

    private void markReady(Order o, LaundryJob j) {
        if (j.getStage() != LaundryJob.Stage.QUOTED && j.getStage() != LaundryJob.Stage.PROCESSING) return;
        Instant now = clock.instant();
        StoreSettings s = store.settings();
        j.setStage(LaundryJob.Stage.READY);
        j.setProcessingStep(null);
        j.setReadyAt(now);
        j.setFreeStorageUntil(now.plus(Duration.ofHours(s.getLaundryFreeStorageHours())));
        releaseMachines(o.getId(), null);
        events.record(o.getId(), "LAUNDRY_READY", o.getStatus(), o.getStatus(), Map.of());
        notifyReady(o, j, "laundry-ready:" + o.getId());
    }

    /**
     * Đồ đã ra khỏi máy: nhả phần giữ thêm để lấy đồ của các mẻ đã xong ở những bước trước {@code step} (null = mọi bước), khách
     * sau dùng được ngay (L3-03).
     */
    private void releaseMachines(UUID orderId, LaundryJob.Step step) {
        for (LaundryMachineRun run : machineRuns.findByOrderIdAndStatusIn(orderId, List.of(LaundryMachineRun.Status.DONE))) {
            if (step == null || run.getStep().ordinal() < step.ordinal()) support.releaseReservation(run.getReservationId());
        }
    }

    /** Báo khách đồ đã xong (khách vãng lai ở kiosk nhận qua số điện thoại đã nhập). */
    private void notifyReady(Order o, LaundryJob j, String dedupeKey) {
        long remaining = o.remainingAmount();
        String where = "";
        Optional<LockerAssignment> pickUp = assignments.findFirstByOrderIdAndPurposeAndActiveTrue(o.getId(),
                LockerAssignment.Purpose.PICK_UP);
        if (pickUp.isPresent()) {
            where = " ở ngăn " + allocator.place(pickUp.get().getCompartmentId()).label();
        }
        String how = o.getCustomerId() != null ? "Đến tủ, mở ngăn ngay trên đơn hoặc quét vé tại kiosk"
                : "Chọn Giặt hộ qua tủ trên kiosk, nhập mã đơn và 4 số cuối điện thoại";
        // Khách vãng lai nhận đồ bằng mã đơn + 4 số cuối, không có mã mở tủ (ngoài phạm vi P3).
        String otp = o.getCustomerId() != null ? otpNote(pickUp) : "";
        notifications.enqueue(Notification.Type.LAUNDRY_READY, o.getId(), o.getCustomerId(),
                "Đồ giặt hộ đã xong", "Đơn " + o.getCode() + " đã sẵn sàng" + where + ". "
                        + (remaining > 0 ? "Trả nốt " + Money.format(remaining) + " trước. " : "")
                        + how + "." + otp + " " + storageNote(j.getFreeStorageUntil(), j.getStorageFeePerDay()),
                null, dedupeKey);
    }

    /** Câu kèm mã mở tủ của vé cho tin báo khách; rỗng khi không có vé hoặc vé chưa có mã. Bắt đầu bằng dấu cách. */
    String otpNote(Optional<LockerAssignment> ticket) {
        if (!ticket.isPresent()) return "";
        String otp = qr.lockerOtpOf(ticket.get().getId(), ticket.get().getOtpHash());
        if (otp == null) return "";
        return " Mã mở tủ: " + QrCodes.groupOtp(otp) + " (nhập tại kiosk nếu không quét được QR).";
    }

    private void markPickedUp(Order o, LaundryJob j) {
        if (j.getStage() != LaundryJob.Stage.READY && j.getStage() != LaundryJob.Stage.UNCLAIMED) return;
        Instant now = clock.instant();
        boolean fromLocker = j.getStage() == LaundryJob.Stage.READY;
        j.setStage(LaundryJob.Stage.PICKED_UP);
        j.setPickedUpAt(now);
        j.setComplaintDeadlineAt(now.plus(Duration.ofHours(store.settings().getLaundryComplaintWindowHours())));
        Optional<LockerAssignment> pickUp = assignments.findFirstByOrderIdAndPurposeAndActiveTrue(o.getId(),
                LockerAssignment.Purpose.PICK_UP);
        if (pickUp.isPresent()) {
            LockerAssignment a = pickUp.get();
            a.setUsedAt(now);
            allocator.release(a);
        }
        Order.Status before = o.getStatus();
        o.setStatus(Order.Status.COMPLETED);
        o.setCompletedAt(now);
        releaseMachines(o.getId(), null);
        events.record(o.getId(), "COMPLETED", before, Order.Status.COMPLETED, Map.of());
        if (fromLocker) notifyTaken(o, now);
    }

    /**
     * HT4-14: ai có mã 6 số cũng lấy được đồ, nên chủ đơn được báo ngay lúc đồ rời tủ để biết khi không phải người nhà lấy.
     * Đồ nhận từ nhân viên (đã chuyển ra kho) thì không báo.
     */
    private void notifyTaken(Order o, Instant now) {
        StoreSettings s = store.settings();
        String at = DateTimeFormatter.ofPattern("HH:mm dd/MM").withZone(s.zone()).format(now);
        String phone = s.getPhone() == null || s.getPhone().isBlank() ? "" : " " + s.getPhone().strip();
        notifications.enqueue(Notification.Type.LAUNDRY_PICKED_UP, o.getId(), o.getCustomerId(), "Đồ đã được lấy khỏi tủ",
                "Đồ của đơn " + o.getCode() + " vừa được lấy khỏi tủ lúc " + at
                        + ". Không phải bạn hay người nhà lấy thì gọi ngay cho cửa hàng" + phone + ".",
                null, "laundry-taken:" + o.getId());
    }

    /**
     * HT4-08: người đang thao tác không phải người đã tiếp nhận đơn thì ghi "làm thay" vào diễn biến (mỗi người một lần cho một
     * đơn). Không chặn: web đã hỏi lại trước. Gọi sau khi thao tác thành công.
     */
    @Transactional
    public void noteStandIn(UUID orderId) {
        UUID me = Actor.userIdOrNull();
        Optional<LaundryJob> job = jobs.findById(orderId);
        if (me == null || !job.isPresent() || job.get().getAcceptedBy() == null || job.get().getAcceptedBy().equals(me)) return;
        Boolean noted = jdbc.queryForObject("select exists (select 1 from order_events where order_id = ?"
                + " and event_type = 'LAUNDRY_STAND_IN' and actor_id = ?)", Boolean.class, orderId, me.toString());
        if (Boolean.TRUE.equals(noted)) return;
        Optional<User> handler = users.findById(job.get().getAcceptedBy());
        String name = handler.isPresent() && handler.get().getFullName() != null ? handler.get().getFullName() : "nhân viên khác";
        events.record(orderId, "LAUNDRY_STAND_IN", null, null, Map.of("handler", name));
    }

    // ==================================================================================
    // Nội bộ
    // ==================================================================================

    /** Đóng đơn giặt hộ: hủy phiếu thu, nhả ngăn. Không tự hoàn tiền; lỗi cửa hàng mà đã thu tiền thì tạo yêu cầu Hoàn tiền. */
    private void close(Order o, LaundryJob j, Order.CancellationKind kind, Order.Status status, String why,
                       String staffReason) {
        close(o, j, kind, status, why, staffReason, why);
    }

    /** Như trên; {@code notice} là câu báo khách khi khác lý do lưu ở đơn. */
    private void close(Order o, LaundryJob j, Order.CancellationKind kind, Order.Status status, String why,
                       String staffReason, String notice) {
        Order.Status before = o.getStatus();
        payments.cancelPending(o.getId());
        allocator.releaseAll(o.getId());
        j.setStage(LaundryJob.Stage.CANCELLED);
        o.setStatus(status);
        o.setCancellationKind(kind);
        o.setCancelledAt(clock.instant());
        o.setCancelReason(why);
        UUID cancelledBy = Actor.userIdOrNull();
        if (cancelledBy != null) {
            o.setCancelledBy(cancelledBy);
        }
        orders.saveAndFlush(o);
        if (kind == Order.CancellationKind.STORE_FAULT) refunds.openForOrder(o, why);
        if (before != Order.Status.HOLD) {
            String money = refunds.moneyNote(o);
            notifications.order(o, Notification.Type.ORDER_CANCELLED, "Đơn " + o.getCode() + " đã kết thúc",
                    notice + (money.isEmpty() ? "" : ". " + money) + ".", null);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kind", kind);
        if (staffReason != null) data.put("reason", staffReason);
        events.record(o.getId(), status.name(), before, status, data);
    }

    /** Dữ liệu LOCKER_OPENED; {@code via = APP}: khách tự mở trên app / web, không qua kiosk. */
    public static Map<String, Object> openedData(String compartment, String purpose, DeviceCommand.Source source) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("compartment", compartment);
        data.put("purpose", purpose);
        if (source == DeviceCommand.Source.SYSTEM) data.put("via", "APP");
        return data;
    }

    /** Gửi lệnh OPEN xuống tủ. accessId = commandId để COMPARTMENT_CLOSED trỏ về đúng phiếu. */
    private UUID open(LockerAssignment a, String purpose, DeviceCommand.Source source, UUID kioskId, String reason) {
        LockerAllocator.Place place = allocator.place(a.getCompartmentId());
        UUID commandId = UUID.randomUUID();
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("compartment", place.getCompartmentNo());
        fields.put("accessId", commandId.toString());
        fields.put("purpose", purpose);
        devices.send(devices.lockerTarget(place.getLockerId()), new DeviceCommandService.Spec(commandId, "OPEN", fields,
                source, reason, null, a.getId(), kioskId));
        a.setOpenCount(a.getOpenCount() + 1);
        a.setLastOpenedAt(clock.instant());
        events.record(a.getOrderId(), "LOCKER_OPENED", null, null, openedData(place.label(), purpose, source));
        return commandId;
    }

    private Opened staffOpen(LockerAssignment a, String purpose, String rawReason) {
        String reason = Reasons.require(rawReason);
        UUID commandId = open(a, purpose, DeviceCommand.Source.STAFF, null, reason);
        return new Opened(allocator.place(a.getCompartmentId()).label(), commandId);
    }

    private LockerAssignment activeTicket(Order o, LockerAssignment.Purpose purpose) {
        Optional<LockerAssignment> ticket = assignments.findFirstByOrderIdAndPurposeAndActiveTrue(o.getId(), purpose);
        if (!ticket.isPresent()) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn không giữ ngăn tủ nào cho bước này");
        }
        return ticket.get();
    }

    private String purposeOf(DeviceCommand c) {
        try {
            return mapper.readTree(c.getPayload()).path("purpose").asString("");
        } catch (RuntimeException ex) {
            return "";
        }
    }

    private Order lockOwned(UUID customerId, UUID orderId) {
        Optional<Order> found = orders.lock(orderId);
        if (!found.isPresent()) {
            throw BusinessException.notFound("đơn");
        }
        Order o = found.get();
        if (!customerId.equals(o.getCustomerId()) || o.getService() != Order.Service.LAUNDRY) throw BusinessException.notFound("đơn");
        return o;
    }

    /** Máy của bước trước {@code step} (null = mọi bước) còn đang chạy / chờ START thì chưa được làm tiếp. */
    private void requireNoMachineRunBefore(UUID orderId, LaundryJob.Step step) {
        List<LaundryMachineRun> openRuns = machineRuns.findByOrderIdAndStatusIn(orderId, LaundryMachineService.OPEN);
        for (LaundryMachineRun r : openRuns) {
            if (step == null || r.getStep().ordinal() < step.ordinal()) {
                throw new BusinessException(ErrorCode.ORDER_STATE, r.getStatus() == LaundryMachineRun.Status.RUNNING
                        ? "Máy " + (r.getStep() == LaundryJob.Step.WASHING ? "giặt" : "sấy") + " vẫn đang chạy: chờ máy xong"
                        + " hoặc xác nhận máy đã xong"
                        : "Đang chờ bấm START trên máy: chạy máy hoặc hủy lượt trước");
            }
        }
    }

    /**
     * Rời bước giặt / sấy (hoặc nhảy qua nó) thì bước đó phải chạy xong ít nhất một mẻ trên máy thật. Chỉ kiểm từ bước
     * đang làm {@code current} tới trước {@code step} (null = cất vào tủ): các bước đã qua từ trước không kiểm lại.
     */
    private void requireMachineStepsDone(UUID orderId, LaundryJob.Step current, LaundryJob.Step step) {
        for (LaundryJob.Step s : List.of(LaundryJob.Step.WASHING, LaundryJob.Step.DRYING)) {
            if (step != null && s.ordinal() >= step.ordinal()) continue;
            if (current != null && s.ordinal() < current.ordinal()) continue;
            if (!machineRuns.existsByOrderIdAndStepAndStatus(orderId, s, LaundryMachineRun.Status.DONE)) {
                throw new BusinessException(ErrorCode.ORDER_STATE, s == LaundryJob.Step.WASHING
                        ? "Chưa giặt: chọn máy giặt và chạy xong ít nhất một mẻ trước"
                        : "Chưa sấy: chọn máy sấy và chạy xong ít nhất một mẻ trước");
            }
        }
    }

    private Order lockOpen(UUID orderId) {
        Optional<Order> found = orders.lock(orderId);
        if (!found.isPresent() || found.get().getService() != Order.Service.LAUNDRY) {
            throw BusinessException.notFound("đơn giặt hộ");
        }
        Order o = found.get();
        if (!o.isOpen()) throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn đã kết thúc");
        return o;
    }

    private void setStatus(Order o, Order.Status status, String event) {
        Order.Status before = o.getStatus();
        o.setStatus(status);
        events.record(o.getId(), event, before, status, Map.of("paid", o.getPaidAmount()));
    }

    private static UUID uuid(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return UUID.fromString(s.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Mốc giữ đồ trong tin "đã xong": không tính phí thì chỉ nhắc nên lấy trước giờ nào (UAT CU1-04). */
    static String storageNote(Instant until, long feePerDay) {
        return feePerDay > 0
                ? "Lưu miễn phí tới " + hhmm(until) + ", sau đó " + Money.format(feePerDay) + " mỗi ngày."
                : "Lưu tủ miễn phí, nên lấy đồ trước " + hhmm(until) + ".";
    }

    private static String hhmm(Instant t) {
        return java.time.format.DateTimeFormatter.ofPattern("HH:mm dd/MM")
                .withZone(java.time.ZoneId.of("Asia/Ho_Chi_Minh")).format(t);
    }
}
