package com.laundry.order;

import com.laundry.audit.AuditService;
import com.laundry.common.Money;
import com.laundry.common.Phones;
import com.laundry.common.Reasons;
import com.laundry.common.Tokens;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceCommand;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.machine.MachineReservation;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import com.laundry.payment.PaymentEvents;
import com.laundry.payment.PaymentIntent;
import com.laundry.payment.PaymentService;
import com.laundry.store.StoreService;
import com.laundry.store.StoreSettings;
import com.laundry.user.User;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Vòng đời đơn tự phục vụ (§5, §7, §8.2, §11). */
@Service
@RequiredArgsConstructor
@Slf4j
public class BookingService {

    /** Khách quét vé đúng lúc máy mất kết nối: hết hạn mà chưa dùng được thì là lỗi cửa hàng (UAT G3). */
    static final String CHECKIN_MACHINE_OFFLINE = "CHECKIN_MACHINE_OFFLINE";

    private final OrderRepository orders;
    private final OrderLegRepository legRepository;
    private final MachineRepository machines;
    private final BookingSupport support;
    private final AvailabilityService availability;
    private final ActivationService activation;
    private final StoreService store;
    private final PaymentService payments;
    private final NotificationService notifications;
    private final OrderEventLog events;
    private final AuditService audit;
    private final QrCodes qr;
    private final com.laundry.user.UserRepository users;
    private final com.laundry.assisted.LaundryService laundry;
    private final com.laundry.assisted.LockerAllocator lockers;
    private final VoucherService vouchers;
    private final com.laundry.device.DeviceCommandService devices;
    private final Clock clock;
    private final com.laundry.machine.PriceProfileService pricing;
    private final com.laundry.issue.RefundTickets refunds;
    private final DrumCheckService drums;

    public enum PayOption { DEPOSIT, FULL, BALANCE }

    // ==================================================================================
    // Đặt trước trên app (§7)
    // ==================================================================================

    @Transactional
    public Order createAdvance(UUID customerId, Order.Service service, Instant startAt, UUID washerId, UUID dryerId) {
        return createAdvance(customerId, service, startAt, washerId, dryerId, null);
    }

    /**
     * {@code expectedTotalVnd}: tổng khách đang thấy trên web (UAT CUP-02). Giá máy vừa đổi → tổng tính lúc giữ khác →
     * PRICE_CHANGED kèm tổng mới, không tạo đơn. Null = không kiểm (mobile, kiosk, bản web cũ).
     */
    @Transactional
    public Order createAdvance(UUID customerId, Order.Service service, Instant startAt, UUID washerId, UUID dryerId,
                               Long expectedTotalVnd) {
        support.lockSchedule();
        StoreSettings s = store.settings();
        store.requireReady();
        requireServiceEnabled(s, service);
        Instant start = startOf(service, startAt, washerId, dryerId, null);
        String timeProblem = availability.timeProblem(s, start);
        if (timeProblem != null) throw new BusinessException(ErrorCode.ADVANCE_LIMIT, timeProblem);

        Instant now = clock.instant();
        Optional<User> customer = users.findById(customerId);
        if (customer.isPresent() && customer.get().isDeleted()) throw new BusinessException(ErrorCode.ACCOUNT_DELETED);
        if (customer.isPresent() && customer.get().bookingBanned(now)) {
            User banned = customer.get();
            throw new BusinessException(ErrorCode.BOOKING_BANNED, ErrorCode.BOOKING_BANNED.message(),
                    Map.of("until", banned.getBookingBannedUntil().toString()));
        }
        HoldLimits.require(orders, customerId, now, s.zone());
        boolean penalty = mustPrepay(customerId, s, now);
        OrderPolicy p = OrderPolicy.from(s, penalty ? 100 : s.getDepositPercent());

        AvailabilityService.AdvanceResult avail = availability.advance(service, start, washerId, null);
        List<Machine> chosen = pickMachines(service, washerId, dryerId, avail);

        Order o = newOrder(Order.Channel.APP, service, p, start);
        o.setCustomerId(customerId);
        o.setHoldExpiresAt(now.plus(Duration.ofMinutes(StoreSettings.PAYMENT_HOLD_MINUTES)));
        o.setCheckinOpensAt(start);
        o.setCheckinDeadlineAt(start.plus(Duration.ofMinutes(p.getGraceMinutes())));
        List<Long> prices = legPrices(chosen, plannedStarts(chosen, start, p));
        long total = sum(prices);
        requireExpectedTotal(expectedTotalVnd, total);
        o.setTotalAmount(total);
        o.setDepositAmount(BookingSupport.deposit(total, p));
        orders.saveAndFlush(o);
        createLegs(o, chosen, start, p, prices);
        events.record(o.getId(), "CREATED", null, Order.Status.HOLD, Map.of("channel", "APP", "service", service,
                "start", start.toString(), "penalty", penalty));
        return o;
    }

    /** Tổng khách thấy khác tổng tính lúc giữ máy → PRICE_CHANGED kèm {expected, actual}; {@code expected} null bỏ qua. */
    static void requireExpectedTotal(Long expected, long actual) {
        if (expected != null && expected != actual) {
            throw new BusinessException(ErrorCode.PRICE_CHANGED, "Giá vừa thay đổi: tổng hiện là " + Money.format(actual)
                    + ". Kiểm tra lại rồi bấm giữ máy.", Map.of("expected", expected, "actual", actual));
        }
    }

    /** Khách trả tiền giữ chỗ / trả đủ / trả nốt phần còn lại trên app (§7.3, §7.5). */
    @Transactional
    public PaymentIntent pay(UUID customerId, UUID orderId, PayOption option, boolean useWallet) {
        if (isLaundry(orderId)) return laundry.pay(customerId, orderId, useWallet);
        Order o = lockOwned(customerId, orderId);
        Instant now = clock.instant();
        long amount;
        PaymentIntent.Purpose purpose;
        Instant expires;
        if (o.getStatus() == Order.Status.HOLD) {
            if (now.isAfter(o.getHoldExpiresAt())) throw new BusinessException(ErrorCode.PAYMENT_EXPIRED, "Hết thời gian giữ chỗ");
            purpose = option == PayOption.DEPOSIT ? PaymentIntent.Purpose.DEPOSIT : PaymentIntent.Purpose.FULL;
            amount = (purpose == PaymentIntent.Purpose.DEPOSIT ? o.getDepositAmount() : o.getTotalAmount()) - o.getPaidAmount();
            expires = o.getHoldExpiresAt();
        } else if (o.getStatus() == Order.Status.CONFIRMED || o.getStatus() == Order.Status.IN_PROGRESS) {
            purpose = PaymentIntent.Purpose.BALANCE;
            amount = o.remainingAmount();
            expires = min(now.plus(Duration.ofMinutes(StoreSettings.PAYMENT_HOLD_MINUTES)), o.getCheckinDeadlineAt());
        } else {
            throw new BusinessException(ErrorCode.ORDER_STATE);
        }
        if (amount <= 0) throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn đã được trả đủ");
        return payments.create(o, purpose, amount, useWallet, expires);
    }

    // ==================================================================================
    // Đặt ngay tại kiosk (§8.2)
    // ==================================================================================

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class WalkIn {
        private final Order order;
        private final PaymentIntent intent;

        public WalkIn(Order order, PaymentIntent intent) {
            this.order = order;
            this.intent = intent;
        }
    }

    @Transactional
    public WalkIn createWalkIn(UUID kioskId, Order.Service service, UUID washerId, UUID dryerId, String rawPhone) {
        return createWalkIn(kioskId, service, washerId, dryerId, rawPhone, List.of());
    }

    /** {@code drumsSeenEmpty}: các máy khách vừa mở cửa xem và báo lồng trống ({@link DrumCheckService#seenEmptyBeforePaying}). */
    @Transactional
    public WalkIn createWalkIn(UUID kioskId, Order.Service service, UUID washerId, UUID dryerId, String rawPhone,
                               java.util.Collection<UUID> drumsSeenEmpty) {
        // Bắt buộc: tra lại đơn khi mất vé, cửa hàng liên hệ khi máy lỗi, và gửi mã giảm giá check-out.
        if (rawPhone == null || rawPhone.isBlank()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Nhập số điện thoại để đặt máy");
        }
        support.lockSchedule();
        StoreSettings s = store.settings();
        store.requireReady();
        requireServiceEnabled(s, service);
        Instant now = clock.instant();
        OrderPolicy p = OrderPolicy.from(s, 100);
        List<AvailabilityService.Option> options = availability.walkIn(service, washerId);
        List<Machine> chosen = new ArrayList<>();
        Instant washerAt = null;
        for (Machine.Type type : List.of(Machine.Type.WASHER, Machine.Type.DRYER)) {
            if (!AvailabilityService.needs(service, type)) continue;
            UUID wanted = type == Machine.Type.WASHER ? washerId : dryerId;
            if (wanted == null) throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Chọn " + label(type));
            AvailabilityService.Option opt = findOption(options, wanted);
            if (opt == null) {
                throw new BusinessException(ErrorCode.MACHINE_UNAVAILABLE);
            }
            availability.requireBookable(opt);
            chosen.add(machines.findById(wanted).get());
            if (type == Machine.Type.WASHER || service == Order.Service.DRY) washerAt = opt.getAvailableAt();
        }
        Instant start = washerAt == null ? now : washerAt;
        boolean immediate = !start.isAfter(now.plusSeconds(30));
        if (chosen.size() > 1) {
            Instant worst = immediate ? now.plus(Duration.ofMinutes(StoreSettings.PAYMENT_HOLD_MINUTES)) : start;
            Timeline.Window dw = Timeline.dryerAfterWash(worst, chosen.get(0).getCycleMinutes(),
                    chosen.get(1).getCycleMinutes(), p);
            if (!store.calendar().fitsOpen(dw.getStart(), dw.getUnloadEnd())) {
                throw new BusinessException(ErrorCode.STORE_CLOSED, "Không kịp sấy xong trước giờ đóng cửa");
            }
        }
        Order o = newOrder(Order.Channel.KIOSK, service, p, immediate ? now : start);
        o.setKioskId(kioskId);
        o.setGuestPhone(Phones.normalize(rawPhone));
        o.setHoldExpiresAt(now.plus(Duration.ofMinutes(StoreSettings.PAYMENT_HOLD_MINUTES)));
        // T thật của đơn rảnh ngay = lúc trả xong; trong lúc chờ trả, tính sẵn trường hợp trả muộn nhất.
        Instant worstT = immediate ? o.getHoldExpiresAt() : start;
        o.setCheckinOpensAt(immediate ? now : start);
        o.setCheckinDeadlineAt(worstT.plus(Duration.ofMinutes(p.getGraceMinutes())));
        // Giá theo khung giờ: chặng đầu tại lúc bắt đầu (dùng ngay = bây giờ), chặng sấy tại giờ bắt đầu dự kiến của chặng sấy.
        List<Instant> planned = new ArrayList<>();
        planned.add(immediate ? now : start);
        if (chosen.size() > 1) {
            planned.add(Timeline.dryerAfterWash(worstT, chosen.get(0).getCycleMinutes(), chosen.get(1).getCycleMinutes(), p).getStart());
        }
        List<Long> prices = legPrices(chosen, planned);
        long total = sum(prices);
        o.setTotalAmount(total);
        o.setDepositAmount(total);
        orders.saveAndFlush(o);
        createLegsWalkIn(o, chosen, immediate ? now : start, worstT, p, prices);
        events.record(o.getId(), "CREATED", null, Order.Status.HOLD, Map.of("channel", "KIOSK", "service", service,
                "immediate", immediate, "start", start.toString()));
        for (Machine m : chosen) {
            if (drumsSeenEmpty.contains(m.getId())) drums.rememberSeenEmpty(o, m);
        }
        PaymentIntent intent = payments.create(o, PaymentIntent.Purpose.FULL, total, false, o.getHoldExpiresAt());
        return new WalkIn(o, intent);
    }

    // ==================================================================================
    // Tiền về
    // ==================================================================================

    @EventListener
    public void onIntentPaid(PaymentEvents.IntentPaid e) {
        PaymentIntent.Purpose purpose = e.getPurpose();
        if (purpose == PaymentIntent.Purpose.DRYER_EXTENSION || purpose == PaymentIntent.Purpose.LAUNDRY_MINIMUM
                || purpose == PaymentIntent.Purpose.LAUNDRY_BALANCE || purpose == PaymentIntent.Purpose.STORAGE_FEE) return;
        Order o = orders.lock(e.getOrderId()).get();
        if (o.getService() == Order.Service.LAUNDRY) return;
        Instant now = clock.instant();
        if (o.getStatus() == Order.Status.HOLD && o.getPaidAmount() >= o.getDepositAmount()) {
            if (!reclaimHolds(o, now)) {
                lostHoldAfterPayment(o);
                return;
            }
            if (o.getChannel() == Order.Channel.KIOSK) drums.seenEmptyBeforePaying(o);
            confirm(o, now);
        } else if (purpose == PaymentIntent.Purpose.BALANCE && o.fullyPaid() && o.isOpen()) {
            events.record(o.getId(), "PAID_IN_FULL", o.getStatus(), o.getStatus(), Map.of("paid", o.getPaidAmount()));
            notifications.paidInFull(o);
            PaymentIntent intent = payments.intent(e.getIntentId());
            // Trả nốt tại kiosk lúc check-in: tiền về đủ thì kích hoạt máy luôn (§8.1 bước 4).
            if (intent.getKioskId() != null && !now.isAfter(o.getCheckinDeadlineAt().plusSeconds(PaymentService.LATE_TOLERANCE_SECONDS))) {
                safeActivate(o, DeviceCommand.Source.KIOSK, intent.getKioskId());
            }
        }
    }

    /** Phiếu của đơn đặt ngay ở kiosk đóng mà chưa trả (cổng không tạo được mã): nhả máy ngay, không chờ hết giữ chỗ. */
    @EventListener
    @Transactional
    public void onIntentExpired(PaymentEvents.IntentExpired e) {
        if (e.getPurpose() != PaymentIntent.Purpose.FULL && e.getPurpose() != PaymentIntent.Purpose.LAUNDRY_MINIMUM) return;
        Order o = orders.lock(e.getOrderId()).get();
        if (o.getChannel() != Order.Channel.KIOSK || o.getStatus() != Order.Status.HOLD || o.getPaidAmount() > 0) return;
        close(o, Order.CancellationKind.UNPAID, Order.Status.EXPIRED, "Chưa thanh toán", null);
    }

    /**
     * Tiền được nhận trễ tối đa PaymentService.LATE_TOLERANCE_SECONDS sau hạn phiếu; trong lúc đó giữ chỗ của đơn khác
     * có thể đã nhả máy của đơn này (BookingSupport.releaseExpiredHolds). Giữ lại đúng máy, đúng giờ cho mọi chặng;
     * false khi có chặng mà máy đã bị đơn khác giữ.
     */
    private boolean reclaimHolds(Order o, Instant now) {
        if (o.getHoldExpiresAt() == null || !o.getHoldExpiresAt().isBefore(now)) {
            return true;   // còn trong hạn giữ chỗ: chưa đơn nào nhả được máy của đơn này
        }
        support.lockSchedule();
        for (OrderLeg leg : support.legs(o.getId())) {
            if (leg.notStarted() && !support.reclaim(leg)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Tiền về khi máy đã thuộc đơn khác: không xác nhận (tránh hai đơn cùng máy cùng giờ), hủy đơn như lỗi cửa hàng
     * (không tính vi phạm, trả lại mã giảm giá). Không tự hoàn tiền: hệ thống tạo yêu cầu Hoàn tiền cho chủ cửa hàng duyệt.
     */
    private void lostHoldAfterPayment(Order o) {
        String why = "Tiền về sau khi hết thời gian giữ chỗ, máy đã được khách khác giữ";
        close(o, Order.CancellationKind.STORE_FAULT, Order.Status.CANCELLED, why, null);
        events.record(o.getId(), "PAID_AFTER_HOLD_LOST", Order.Status.CANCELLED, Order.Status.CANCELLED,
                Map.of("paid", o.getPaidAmount()));
        notifications.order(o, Notification.Type.ORDER_CANCELLED, "Đơn " + o.getCode() + " chưa đặt được",
                why + ". Đơn đã hủy" + moneyNote(o) + ".", null);
    }

    /** Kích hoạt sau khi tiền về: lỗi chỉ ghi lại (khách quét lại QR được), không làm hỏng việc ghi nhận tiền. */
    private void safeActivate(Order o, DeviceCommand.Source source, UUID kioskId) {
        try {
            // Lồng chưa ai xem: không mở máy ngay, kiosk quét lại vé và hỏi khách (CheckInService.Outcome.DRUM_CHECK).
            if (firstDrumUnchecked(o)) return;
            ActivationService.Result r = activateCurrentLeg(o, source, kioskId, null);
            if (!r.isOk()) events.record(o.getId(), "ACTIVATION_FAILED", o.getStatus(), o.getStatus(), Map.of("problem", r.getProblem()));
        } catch (BusinessException ex) {
            events.record(o.getId(), "ACTIVATION_FAILED", o.getStatus(), o.getStatus(), Map.of("problem", ex.getMessage()));
        }
    }

    private boolean firstDrumUnchecked(Order o) {
        for (OrderLeg l : support.legs(o.getId())) {
            if (l.notStarted()) return support.drumUnchecked(List.of(l.getMachineId())).contains(l.getMachineId());
        }
        return false;
    }

    private void confirm(Order o, Instant now) {
        OrderPolicy p = support.policy(o);
        if (o.getChannel() == Order.Channel.KIOSK) {
            List<OrderLeg> legs = support.legs(o.getId());
            OrderLeg first = legs.get(0);
            boolean immediate = !support.reservation(first).getStartsAt().isAfter(now.plusSeconds(30))
                    && !o.getScheduledStartAt().isAfter(now.plusSeconds(30));
            // Đơn đặt ngay, máy rảnh ngay: T = lúc trả xong (§6.2). Khoảng giữ thu về theo T thật; không giãn được
            // (trả sau giờ máy rảnh, sát lượt sau) thì giữ T cũ. Không được ném lỗi ở đây: tiền đã về.
            Timeline.Window w = Timeline.firstLeg(now, first.getCycleMinutes(), p);
            if (immediate && support.tryResize(first, support.reservation(first).getStartsAt(), w.getEnd())) {
                o.setScheduledStartAt(now);
                o.setCheckinOpensAt(now);
                o.setCheckinDeadlineAt(now.plus(Duration.ofMinutes(p.getGraceMinutes())));
                first.setPlannedStartAt(now);
                first.setStartDeadlineAt(o.getCheckinDeadlineAt());
                if (legs.size() > 1) {
                    OrderLeg dryer = legs.get(1);
                    Timeline.Window dw = Timeline.dryerAfterWash(now, first.getCycleMinutes(), dryer.getCycleMinutes(), p);
                    if (support.tryResize(dryer, dw.getStart(), dw.getEnd())) dryer.setPlannedStartAt(dw.getStart());
                }
            }
            setStatus(o, Order.Status.CONFIRMED, "CONFIRMED");
            notifications.order(o, Notification.Type.PAYMENT_RECEIVED, "Đã thanh toán",
                    "Biên nhận đơn " + o.getCode() + ": " + Money.format(o.getPaidAmount()) + ".", null);
            if (!o.getScheduledStartAt().isAfter(now.plusSeconds(30))) {
                safeActivate(o, DeviceCommand.Source.KIOSK, o.getKioskId());
            } else {
                notifications.confirmed(o);
            }
            return;
        }
        setStatus(o, Order.Status.CONFIRMED, "CONFIRMED");
        notifications.confirmed(o);
    }

    /** Kích hoạt chặng hiện tại (dùng khi tiền về tại kiosk, và cho nhân viên kích hoạt thủ công). */
    @Transactional(propagation = Propagation.MANDATORY)
    public ActivationService.Result activateCurrentLeg(Order o, DeviceCommand.Source source, UUID kioskId, String reason) {
        OrderPolicy p = support.policy(o);
        OrderLeg leg = null;
        for (OrderLeg l : support.legs(o.getId())) {
            if (l.notStarted()) {
                leg = l;
                break;
            }
        }
        if (leg == null) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Không còn chặng nào chờ kích hoạt");
        }
        return activation.activate(o, leg, source, kioskId, reason, p.getStartWindowMinutes());
    }

    // ==================================================================================
    // Nhả chỗ, hủy, không đến
    // ==================================================================================

    /** Hết 5 phút giữ chỗ mà chưa trả tiền giữ chỗ: nhả máy (§7.3). */
    @Transactional
    public void expireHold(UUID orderId) {
        Optional<Order> found = orders.lock(orderId);
        Order o = found.isPresent() ? found.get() : null;
        if (o == null || o.getStatus() != Order.Status.HOLD
                || o.getHoldExpiresAt().plusSeconds(PaymentService.LATE_TOLERANCE_SECONDS).isAfter(clock.instant())) return;
        close(o, Order.CancellationKind.UNPAID, Order.Status.EXPIRED, "Hết thời gian giữ chỗ", null);
    }

    @Transactional
    public Order cancelByCustomer(UUID customerId, UUID orderId) {
        if (isLaundry(orderId)) return laundry.cancelByCustomer(customerId, orderId);
        Order o = lockOwned(customerId, orderId);
        return cancel(o, "Khách hủy");
    }

    @Transactional
    public Order cancelAtKiosk(UUID orderId) {
        if (isLaundry(orderId)) return laundry.cancelAtKiosk(orderId);
        Optional<Order> found = orders.lock(orderId);
        if (!found.isPresent()) {
            throw BusinessException.notFound("đơn");
        }
        Order o = found.get();
        if (o.getChannel() != Order.Channel.KIOSK) throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn đặt trước hủy trên app");
        return cancel(o, "Hủy tại kiosk");
    }

    private Order cancel(Order o, String why) {
        if (!o.isOpen()) throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn đã kết thúc");
        List<OrderLeg> legs = support.legs(o.getId());
        if (anyLegRan(legs)) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Máy đã chạy, không hủy được");
        }
        Instant now = clock.instant();
        if (o.getStatus() != Order.Status.HOLD && now.isAfter(o.getCheckinDeadlineAt())) {
            throw new BusinessException(ErrorCode.CHECKIN_CLOSED, "Đã hết ân hạn; gặp nhân viên");
        }
        // Máy của đơn đang lỗi, đơn được giữ chờ sửa mà khách không chờ nữa: lỗi cửa hàng (L4-07).
        for (OrderLeg l : legs) {
            if (support.faultHoldUntil(l) == null) continue;
            close(o, Order.CancellationKind.STORE_FAULT, Order.Status.CANCELLED, CancellationRules.LEFT_DURING_FAULT, null,
                    "Bạn đã hủy đơn khi máy " + machines.findById(l.getMachineId()).map(Machine::getCode).orElse("?")
                            + " đang gặp sự cố. Đơn không tính vi phạm");
            return o;
        }
        close(o, CancellationRules.cancel(o), Order.Status.CANCELLED, why, null);
        return o;
    }

    /** Khách đang bị phạt vì không đến nhiều lần: phải trả đủ 100% lúc đặt. */
    private boolean mustPrepay(UUID customerId, StoreSettings s, Instant now) {
        return prepayUntil(customerId, s, now) != null;
    }

    /** Lúc hết phạt trả đủ; null khi không bị phạt. */
    private Instant prepayUntil(UUID customerId, StoreSettings s, Instant now) {
        return ViolationPolicy.penaltyUntil(orders.violationTimes(customerId, ViolationPolicy.relevantSince(now, s)), now,
                s.getViolationThreshold(), s.getViolationWindowDays(), s.getViolationPenaltyDays());
    }

    /** Điều kiện trả trước khi đặt, để web tính đúng số tiền giữ chỗ (UAT G66). */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class BookingTerms {
        private final int depositPercent;
        private final int depositRoundingVnd;
        private final long minPaymentVnd;
        private final boolean prepayFull;
        /** Phải trả đủ tới lúc này; null khi {@link #prepayFull} là false. */
        private final Instant prepayFullUntil;
        /** Số lần khách này không đến trong {@link #violationWindowDays} ngày gần nhất (HT8-07). */
        private final long recentViolations;
        /** Luật: đủ {@code violationThreshold} lần trong {@code violationWindowDays} ngày thì trả đủ khi đặt trước trong {@code violationPenaltyDays} ngày. */
        private final int violationThreshold;
        private final int violationWindowDays;
        private final int violationPenaltyDays;

        public BookingTerms(int depositPercent, int depositRoundingVnd, long minPaymentVnd, boolean prepayFull, Instant prepayFullUntil,
                            long recentViolations, int violationThreshold, int violationWindowDays, int violationPenaltyDays) {
            this.recentViolations = recentViolations;
            this.violationThreshold = violationThreshold;
            this.violationWindowDays = violationWindowDays;
            this.violationPenaltyDays = violationPenaltyDays;
            this.prepayFullUntil = prepayFullUntil;
            this.depositPercent = depositPercent;
            this.depositRoundingVnd = depositRoundingVnd;
            this.minPaymentVnd = minPaymentVnd;
            this.prepayFull = prepayFull;
        }
    }

    @Transactional(readOnly = true)
    public BookingTerms terms(UUID customerId) {
        StoreSettings s = store.settings();
        Instant now = clock.instant();
        List<Instant> violations = orders.violationTimes(customerId, ViolationPolicy.relevantSince(now, s));
        Instant until = ViolationPolicy.penaltyUntil(violations, now,
                s.getViolationThreshold(), s.getViolationWindowDays(), s.getViolationPenaltyDays());
        boolean full = until != null;
        OrderPolicy p = OrderPolicy.from(s, full ? 100 : s.getDepositPercent());
        return new BookingTerms(p.getDepositPercent(), p.getDepositRoundingVnd(), BookingSupport.MIN_PAYMENT_VND, full, until,
                ViolationPolicy.recentCount(violations, now, s.getViolationWindowDays()),
                s.getViolationThreshold(), s.getViolationWindowDays(), s.getViolationPenaltyDays());
    }

    /**
     * Nhân viên hủy: lỗi cửa hàng thì ghi nhận lỗi cửa hàng (§12) và tạo yêu cầu Hoàn tiền nếu đã thu; nếu không thì như khách
     * hủy. Không tự hoàn tiền.
     */
    @Transactional
    public Order cancelByStaff(UUID orderId, boolean storeFault, String rawReason) {
        return cancelByStaff(orderId, storeFault, rawReason, false);
    }

    /** {@code itemsCleared}: chỉ cho đơn giặt hộ, nhân viên xác nhận không còn đồ của khách ở cửa hàng. */
    @Transactional
    public Order cancelByStaff(UUID orderId, boolean storeFault, String rawReason, boolean itemsCleared) {
        if (isLaundry(orderId)) return laundry.cancelByStaff(orderId, storeFault, rawReason, itemsCleared);
        String reason = Reasons.require(rawReason);
        Optional<Order> found = orders.lock(orderId);
        if (!found.isPresent()) {
            throw BusinessException.notFound("đơn");
        }
        Order o = found.get();
        if (!o.isOpen()) throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn đã kết thúc");
        for (OrderLeg l : support.legs(o.getId())) {
            if (l.getStatus() == OrderLeg.Status.RUNNING) {
                throw new BusinessException(ErrorCode.ORDER_STATE, "Máy đang chạy. Dừng máy trước rồi mới hủy đơn");
            }
        }
        Order.CancellationKind kind = storeFault ? Order.CancellationKind.STORE_FAULT : CancellationRules.cancel(o);
        close(o, kind, Order.Status.CANCELLED, reason, reason);
        audit.user("ORDER_CANCELLED_BY_STAFF", "order", orderId.toString(), reason, null,
                Map.of("storeFault", storeFault));
        return o;
    }

    /**
     * Miễn vi phạm vì lỗi hệ thống (khách bị tính "không đến" oan): đổi loại hủy sang lỗi cửa hàng để đơn thôi tính vi phạm
     * (phạt trả 100% tự hết nếu khách không còn đủ ngưỡng). Không hoàn tiền; khách cần thì gửi báo lỗi loại Hoàn tiền.
     */
    @Transactional
    public Order waiveViolation(UUID orderId, String rawReason) {
        String reason = Reasons.require(rawReason);
        Optional<Order> found = orders.lock(orderId);
        if (!found.isPresent()) {
            throw BusinessException.notFound("đơn");
        }
        Order o = found.get();
        if (o.getChannel() != Order.Channel.APP || o.getCancellationKind() != Order.CancellationKind.NO_SHOW) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn không bị tính vi phạm");
        }
        Order.CancellationKind before = o.getCancellationKind();
        o.setCancellationKind(Order.CancellationKind.STORE_FAULT);
        orders.saveAndFlush(o);
        vouchers.releaseOnClose(o);   // lỗi cửa hàng mà máy chưa chạy: trả lại mã giảm giá như khi hủy vì lỗi cửa hàng
        events.record(o.getId(), "VIOLATION_WAIVED", o.getStatus(), o.getStatus(),
                Map.of("from", before.name(), "reason", reason));
        audit.user("ORDER_VIOLATION_WAIVED", "order", orderId.toString(), reason,
                Map.of("cancellationKind", before.name()),
                Map.of("cancellationKind", Order.CancellationKind.STORE_FAULT.name()));
        notifications.order(o, Notification.Type.ORDER_CANCELLED, "Đơn " + o.getCode() + " được miễn vi phạm",
                "Cửa hàng xác nhận lỗi do hệ thống nên đơn không còn tính vi phạm.", null, "WAIVED");
        return o;
    }

    /** Sự cố cửa hàng, không có máy thay thế: đơn kết thúc, ghi lỗi cửa hàng (không tính vi phạm). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void cancelForStoreFault(Order o, String reason) {
        cancelForStoreFault(o, reason, false);
    }

    private void cancelForStoreFault(Order o, String reason, boolean refundDecided) {
        close(o, Order.CancellationKind.STORE_FAULT, Order.Status.CANCELLED, reason, null, reason, refundDecided);
    }

    /**
     * Hết máy cho chặng {@code lost} và đơn mất cả: như {@link #cancelForStoreFault(Order, String)}. Đơn giặt + sấy mất máy sấy mà
     * máy giặt vẫn dùng được thì khách được gợi ý đặt lượt giặt riêng (L1-05); phiếu hoàn tiền chỉ ghi {@code reason}.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void cancelForLostMachine(Order o, OrderLeg lost, String reason) {
        if (!washStillBookable(o, lost)) {
            cancelForStoreFault(o, reason);
            return;
        }
        refunds.openForOrder(o, reason);
        cancelForStoreFault(o, reason + ". " + CancellationRules.WASH_STILL_BOOKABLE, true);
    }

    private boolean washStillBookable(Order o, OrderLeg lost) {
        if (!BookingSupport.comboDryer(o, lost) || !store.settings().isWashEnabled()) return false;
        for (OrderLeg l : support.legs(o.getId())) {
            if (l.getLegNo() == 1) {
                return l.notStarted() && machines.findById(l.getMachineId()).map(Machine::sellable).orElse(false);
            }
        }
        return false;
    }

    /** " . <câu về tiền>" nối sau lý do trong tin báo khách; rỗng khi đơn chưa trả đồng nào. */
    @Transactional(readOnly = true)
    public String moneyNote(Order o) {
        String note = refunds.moneyNote(o);
        return note.isEmpty() ? "" : ". " + note;
    }

    /**
     * Đơn giặt + sấy mất riêng chặng sấy vì lỗi cửa hàng (máy sấy hỏng, lồng còn đồ của khách trước): như {@link #cancelLeg},
     * kèm yêu cầu Hoàn tiền cho tiền lượt sấy và tin báo khách. Cả đơn đóng luôn thì {@link #close} đã lo cả hai.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void cancelDryerForStoreFault(Order o, OrderLeg dryer, String why) {
        cancelLeg(o, dryer, why);
        dryer.setInterruptionReason(OrderLeg.DRYER_STORE_FAULT);
        if (o.getStatus() == Order.Status.CANCELLED) return;
        refunds.openForDryer(o, dryer.getPriceAmount(), why);
        dryerLost(o, why);
    }

    /**
     * Khách bấm "Không sấy nữa" (HT3-03): thu quyền START, nhả máy sấy ngay, đơn đi tiếp như chỉ giặt. Không phải lỗi cửa hàng nên
     * không tạo yêu cầu Hoàn tiền; tiền chặng sấy vẫn nằm trong đơn.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void skipDryer(Order o, OrderLeg dryer, String machineCode) {
        if (dryer.getStatus() == OrderLeg.Status.ACTIVATED) activation.revoke(dryer, OrderLeg.SKIPPED);
        dryer.setStatus(OrderLeg.Status.CANCELLED);
        dryer.setInterruptionReason(OrderLeg.SKIPPED);
        support.release(dryer);
        orders.saveAndFlush(o);
        events.record(o.getId(), "DRYER_SKIPPED", o.getStatus(), o.getStatus(),
                Map.of("legNo", dryer.getLegNo(), "machine", machineCode));
        completeIfDone(o);
    }

    /**
     * Mất chặng sấy vì khách quá hạn chuyển đồ: không phải lỗi cửa hàng nên không tạo yêu cầu, chỉ báo khách (HT3-02). {@code cause}
     * ({@link OrderLeg#LATE_TRANSFER} hoặc {@link OrderLeg#WASH_STORED}) ghi ở lượt để các màn nói đúng nguyên nhân (L4-06).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void cancelDryerForLateTransfer(Order o, OrderLeg dryer, String cause, String why) {
        cancelLeg(o, dryer, why);
        dryer.setInterruptionReason(cause);
        if (o.getStatus() == Order.Status.CANCELLED) return;
        dryerLost(o, why);
    }

    private void dryerLost(Order o, String why) {
        notifications.order(o, Notification.Type.ORDER_CANCELLED, "Lượt sấy của đơn " + o.getCode() + " đã kết thúc",
                why + moneyNote(o) + ".", null, "DRYER_LOST");
    }

    /**
     * Hủy riêng một chặng khi chặng khác của đơn đã chạy (combo: máy sấy hỏng sau khi giặt xong, quá hạn chuyển đồ...) hoặc
     * khách bỏ lượt bị gián đoạn. Không hoàn tiền; đơn kết thúc khi các chặng còn lại xong.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void cancelLeg(Order o, OrderLeg leg, String why) {
        cancelLeg(o, leg, why, false);
    }

    /** {@code refundDecided}: chủ cửa hàng vừa ghi khoản hoàn cho đơn, đơn đóng theo thì không tạo thêm yêu cầu Hoàn tiền. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void cancelLeg(Order o, OrderLeg leg, String why, boolean refundDecided) {
        if (leg.getStatus() == OrderLeg.Status.ACTIVATED) activation.revoke(leg, why);
        // Bỏ lượt đang gián đoạn mà máy vẫn bán tiếp: đồ có thể còn trong lồng (UAT G4).
        boolean drumCheck = leg.getStatus() == OrderLeg.Status.INTERRUPTED && leg.getStartedAt() != null
                && support.reservation(leg).isActive();
        leg.setStatus(OrderLeg.Status.CANCELLED);
        if (drumCheck) drumCheckNeeded(o, leg);
        support.release(leg);
        orders.saveAndFlush(o);
        events.record(o.getId(), "LEG_CANCELLED", o.getStatus(), o.getStatus(),
                Map.of("legNo", leg.getLegNo(), "reason", why));
        // Không còn lượt nào và chưa lượt nào dùng được: lỗi cửa hàng, không để job đóng thành "không đến" (UAT G1).
        if (o.isOpen() && allCancelled(support.legs(o.getId()))) {
            cancelForStoreFault(o, why, refundDecided);
            return;
        }
        completeIfDone(o);
    }

    /**
     * Lượt chạy lại sau sự cố mà khách không kịp bấm START: nhả máy ngay và trở về "bị gián đoạn" để khách chọn lại máy
     * hoặc bỏ lượt. {@code startedAt} đang trống nên chính máy này vẫn chọn lại được.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void rerunMissed(Order o, OrderLeg leg) {
        leg.setStatus(OrderLeg.Status.INTERRUPTED);
        leg.setInterruptionReason("Lượt chạy lại chưa bắt đầu");
        drumCheckNeeded(o, leg);
        support.release(leg);
        orders.saveAndFlush(o);
        events.record(o.getId(), "ACTIVATION_EXPIRED", o.getStatus(), o.getStatus(), Map.of("legNo", leg.getLegNo()));
    }

    /** Nhắc nhân viên xem lồng trước khi khách sau bỏ đồ vào ({@link DrumCheckService}). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void drumCheckNeeded(Order o, OrderLeg leg) {
        leg.needDrumCheck(clock.instant());
        events.record(o.getId(), "DRUM_CHECK_NEEDED", o.getStatus(), o.getStatus(),
                Map.of("legNo", leg.getLegNo(), "machine", machines.findById(leg.getMachineId()).map(Machine::getCode).orElse("?")));
    }

    /** Mọi chặng đã xong / bị hủy: đơn hoàn tất. Lượt bị gián đoạn còn chờ khách chạy lại hoặc bỏ (UAT G7). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void completeIfDone(Order o) {
        if (!o.isOpen()) return;
        List<OrderLeg> legs = support.legs(o.getId());
        boolean closed = true;
        for (OrderLeg l : legs) {
            boolean finished = l.getStatus() == OrderLeg.Status.DONE || l.getStatus() == OrderLeg.Status.CANCELLED;
            if (!finished) {
                closed = false;
                break;
            }
        }
        boolean used = false;
        for (OrderLeg l : legs) {
            if (l.getStatus() == OrderLeg.Status.DONE) {
                used = true;
                break;
            }
        }
        if (closed && used) {
            Order.Status before = o.getStatus();
            o.setStatus(Order.Status.COMPLETED);
            o.setCompletedAt(clock.instant());
            events.record(o.getId(), "COMPLETED", before, Order.Status.COMPLETED, Map.of());
        }
    }

    /**
     * Lượt chưa chạy vì lồng máy còn đồ của khách trước, hoặc khách đã tới và phải chờ dọn lồng: hết hạn thì cửa hàng chịu.
     * Máy sấy của giặt + sấy chỉ tính khi lồng đang còn đồ (dọn xong thì máy tự mở, khách được giờ mới).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean heldForDrum(Order o, OrderLeg leg) {
        return machines.findById(leg.getMachineId()).map(Machine::drumBlocked).orElse(false)
                || (!BookingSupport.comboDryer(o, leg) && events.has(o.getId(), ReassignmentService.DRUM_ITEMS_HOLD));
    }

    /** Hết ân hạn mà máy chưa chạy (§11): đơn thành không đến, trả máy ngay cho khách khác. Không hoàn tiền. */
    @Transactional
    public void noShow(UUID orderId) {
        Optional<Order> found = orders.lock(orderId);
        Order o = found.isPresent() ? found.get() : null;
        if (o == null || (o.getStatus() != Order.Status.CONFIRMED && o.getStatus() != Order.Status.IN_PROGRESS)) return;
        Instant now = clock.instant();
        // Trả nốt sát hạn: tiền còn được nhận trễ thêm 30 giây rồi mở máy, chưa coi là không đến (UAT G17).
        if (!now.isAfter(o.getCheckinDeadlineAt().plusSeconds(PaymentService.LATE_TOLERANCE_SECONDS))) return;
        List<OrderLeg> legs = support.legs(o.getId());
        if (anyLegRan(legs)) {
            return;
        }
        // Vừa kích hoạt lần cuối trong ân hạn: khách còn thời hạn bấm START (cộng ít giây chờ tin máy đã chạy).
        for (OrderLeg l : legs) {
            if (l.getStatus() == OrderLeg.Status.ACTIVATED
                    && l.getActivationExpiresAt() != null
                    && l.getActivationExpiresAt().plus(MachineRunService.START_REPORT_GRACE).isAfter(now)) {
                return;
            }
        }
        // Lượt có hạn riêng còn hiệu lực (nhân viên cho chạy lại sau sự cố).
        for (OrderLeg l : legs) {
            if (l.notStarted() && l.getStartDeadlineAt() != null && l.getStartDeadlineAt().isAfter(now)) {
                return;
            }
        }
        // Máy hỏng giữa chừng rồi chạy lại mà lỡ hạn: khách đã đến, không tính "không đến" (UAT G1).
        for (OrderLeg l : legs) {
            if (l.awaitingRerun()) {
                // Còn ACTIVATED: MachineRunService.expireActivation xử lý sau khi chắc chắn máy không chạy.
                if (l.getStatus() == OrderLeg.Status.SCHEDULED) rerunMissed(o, l);
                return;
            }
        }
        // Combo đã bỏ lượt giặt vì sự cố mà máy sấy cũng không dùng được.
        if (!legs.isEmpty() && legs.get(0).getStatus() == OrderLeg.Status.CANCELLED) {
            for (OrderLeg l : legs) {
                // Máy sấy đang chờ nối lại: MachineRunService.activateDryerIfDue mở hoặc đóng lượt này.
                if (l.getStatus() == OrderLeg.Status.SCHEDULED && l.getStartDeadlineAt() != null && l.getActivationCount() == 0
                        && support.reservation(l).getEndsAt().isAfter(now)) {
                    return;
                }
            }
            cancelForStoreFault(o, CancellationRules.WASHER_FAILED);
            return;
        }
        // Lồng máy còn đồ của khách trước tới hết hạn, hoặc khách đã tới và phải chờ dọn lồng: lỗi cửa hàng.
        for (OrderLeg l : legs) {
            if (!l.notStarted()) continue;
            // Đơn giữ chờ máy lỗi mà tác vụ định kỳ không kịp xử lý ở mốc (L4-07): không phải khách không đến.
            if (support.faultHoldUntil(l) != null) {
                cancelForStoreFault(o, "Máy " + machines.findById(l.getMachineId()).map(Machine::getCode).orElse("?") + " báo lỗi"
                        + CancellationRules.NO_REPLACEMENT);
                return;
            }
            if (heldForDrum(o, l)) {
                cancelForStoreFault(o, CancellationRules.DRUM_WAIT_OVER);
                return;
            }
            break;
        }
        // Máy mất kết nối tới hết hạn, hoặc khách đã quét vé mà máy mất kết nối: lỗi cửa hàng, không phải "không đến" (UAT G3).
        com.laundry.device.DeviceCommandService.Link link = null;
        for (OrderLeg l : legs) {
            if (l.notStarted()) {
                link = devices.link(l.getMachineId());
                break;
            }
        }
        boolean waited = now.isAfter(o.getCheckinDeadlineAt().plus(com.laundry.device.DeviceCommandService.RECONNECT_GRACE));
        if (link == com.laundry.device.DeviceCommandService.Link.RECONNECTING && !waited) {
            return;
        }
        if (com.laundry.device.DeviceCommandService.Link.down(link) || events.has(o.getId(), CHECKIN_MACHINE_OFFLINE)) {
            cancelForStoreFault(o, CancellationRules.OFFLINE_AT_CHECKIN);
            return;
        }
        // TT-30 (sổ tay phản biện): khách đã quét vé tại kiosk là đã đến; máy không chạy trước hạn (thường do tiền về trễ) không
        // phải lỗi "không đến". Đơn vẫn đóng ở trạng thái không đến để nhả máy, nhưng loại hủy là lỗi cửa hàng nên không tính vi
        // phạm (counts_as_violation chỉ đúng với NO_SHOW), như khi chủ cửa hàng miễn vi phạm.
        if (o.getCheckedInAt() != null) {
            // Chỉ đơn còn thiếu tiền mới có thể có khoản đang chuyển tới (L6-02).
            close(o, Order.CancellationKind.STORE_FAULT, Order.Status.NO_SHOW, CancellationRules.STARTED_TOO_LATE, null, o.fullyPaid()
                    ? "Bạn đã quét vé nhưng máy chưa chạy trước hạn nên đơn đã đóng. Đơn không tính vi phạm"
                    : "Bạn đã quét vé nhưng chưa trả đủ tiền trước hạn nên đơn đã đóng. Đơn không tính vi phạm. "
                            + "Nếu bạn vừa chuyển khoản mà tiền đến sau khi đơn đóng, cửa hàng sẽ trả lại khoản đó");
            return;
        }
        close(o, Order.CancellationKind.NO_SHOW, Order.Status.NO_SHOW, "Không đến", null,
                noShowNotice("Bạn không đến đúng giờ đã đặt", o, now));
    }

    private String noShowNotice(String lead, Order o, Instant now) {
        StoreSettings s = store.settings();
        List<Instant> earlier = o.getCustomerId() == null ? List.of()
                : orders.violationTimes(o.getCustomerId(), ViolationPolicy.relevantSince(now, s));
        return ViolationPolicy.noShowNotice(lead, o, earlier, now, s);
    }

    // ==================================================================================
    // Đổi giờ (§11.1)
    // ==================================================================================

    @Transactional
    public Order reschedule(UUID customerId, UUID orderId, Instant startAt, UUID washerId, UUID dryerId) {
        if (isLaundry(orderId)) throw new BusinessException(ErrorCode.RESCHEDULE_NOT_ALLOWED, "Đơn giặt hộ không đổi giờ; hủy và đặt lại");
        support.lockSchedule();
        Order o = lockOwned(customerId, orderId);
        OrderPolicy p = support.policy(o);
        Instant now = clock.instant();
        if (!CancellationRules.canReschedule(o, p, now)) {
            throw new BusinessException(ErrorCode.RESCHEDULE_NOT_ALLOWED,
                    "Chỉ đổi giờ miễn phí 1 lần, trước giờ bắt đầu " + p.getRescheduleBeforeMinutes() + " phút");
        }
        StoreSettings s = store.settings();
        List<OrderLeg> legs = support.legs(o.getId());
        for (OrderLeg l : legs) {
            if (support.faultHoldUntil(l) == null) continue;
            throw new BusinessException(ErrorCode.RESCHEDULE_NOT_ALLOWED,
                    FaultHold.rescheduleBlocked(machines.findById(l.getMachineId()).map(Machine::getCode).orElse("?")));
        }
        UUID currentWasher = firstMachineOf(legs, Machine.Type.WASHER);
        UUID currentDryer = firstMachineOf(legs, Machine.Type.DRYER);
        UUID w = washerId != null ? washerId : currentWasher;
        UUID d = dryerId != null ? dryerId : currentDryer;
        Instant start = startOf(o.getService(), startAt, w, d, o.getId());
        String timeProblem = availability.timeProblem(s, start);
        if (timeProblem != null) throw new BusinessException(ErrorCode.ADVANCE_LIMIT, timeProblem);
        AvailabilityService.AdvanceResult avail = availability.advance(o.getService(), start, w, o.getId());
        List<Machine> chosen = pickMachines(o.getService(), w, d, avail);
        Instant before = o.getScheduledStartAt();
        for (int i = 0; i < legs.size(); i++) {
            OrderLeg leg = legs.get(i);
            Machine m = chosen.get(i);
            if (!m.getMachineType().equals(leg.getMachineType())) throw new BusinessException(ErrorCode.MACHINE_TYPE_MISMATCH);
            Timeline.Window win = i == 0 ? Timeline.firstLeg(start, m.getCycleMinutes(), p)
                    : Timeline.dryerAfterWash(start, chosen.get(0).getCycleMinutes(), m.getCycleMinutes(), p);
            requireSamePrice(leg, m, win.getStart());
            support.move(leg, m.getId(), win.getStart(), win.getEnd());
            leg.setPlannedStartAt(win.getStart());
            leg.setCycleMinutes(m.getCycleMinutes());
            leg.setCapacityKg(m.getCapacityKg());
            if (i == 0) leg.setStartDeadlineAt(start.plus(Duration.ofMinutes(p.getGraceMinutes())));
        }
        o.setScheduledStartAt(start);
        o.setCheckinOpensAt(start);
        o.setCheckinDeadlineAt(start.plus(Duration.ofMinutes(p.getGraceMinutes())));
        o.setRescheduleCount(o.getRescheduleCount() + 1);
        notifications.cancelReminders(o.getId());
        notifications.rescheduled(o);
        events.record(o.getId(), "RESCHEDULED", o.getStatus(), o.getStatus(),
                Map.of("from", before.toString(), "to", start.toString()));
        return o;
    }

    // ==================================================================================
    // Nội bộ
    // ==================================================================================

    /**
     * Đóng đơn: nhả máy, hủy phiếu thu. Không tự hoàn tiền; đóng vì lỗi cửa hàng mà đã thu tiền thì tạo yêu cầu Hoàn tiền.
     */
    private void close(Order o, Order.CancellationKind kind, Order.Status status, String why, String staffReason) {
        close(o, kind, status, why, staffReason, why);
    }

    private void close(Order o, Order.CancellationKind kind, Order.Status status, String why, String staffReason, String notice) {
        close(o, kind, status, why, staffReason, notice, false);
    }

    /** Như trên; {@code notice} là câu báo khách (mặc định trùng lý do lưu ở đơn), {@code refundDecided} như ở {@link #cancelLeg}. */
    private void close(Order o, Order.CancellationKind kind, Order.Status status, String why, String staffReason, String notice,
                       boolean refundDecided) {
        Order.Status before = o.getStatus();
        Instant now = clock.instant();
        for (OrderLeg leg : support.legs(o.getId())) {
            if (leg.notStarted()) {
                if (leg.getStatus() == OrderLeg.Status.ACTIVATED) activation.revoke(leg, why);
                leg.setStatus(OrderLeg.Status.CANCELLED);
                support.release(leg);
            }
        }
        payments.cancelPending(o.getId());
        if (o.getService() == Order.Service.LAUNDRY) lockers.onOrderClosed(o.getId());
        o.setStatus(status);
        o.setCancellationKind(kind);
        o.setCancelledAt(now);
        o.setCancelReason(why);
        UUID cancelledBy = com.laundry.security.Actor.userIdOrNull();
        if (cancelledBy != null) {
            o.setCancelledBy(cancelledBy);
        }
        orders.saveAndFlush(o);
        // Khách hủy / chưa trả / lỗi cửa hàng mà máy chưa chạy: mã giảm giá đã dùng được trả lại cho khách.
        vouchers.releaseOnClose(o);
        notifications.cancelReminders(o.getId());
        // Trước tin báo khách: tin nêu mã phiếu vừa tạo.
        if (kind == Order.CancellationKind.STORE_FAULT && !refundDecided) refunds.openForOrder(o, why);
        if (before != Order.Status.HOLD) {
            notifications.order(o, Notification.Type.ORDER_CANCELLED, "Đơn " + o.getCode() + " đã kết thúc",
                    notice + moneyNote(o) + ".", null);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kind", kind);
        if (staffReason != null) data.put("reason", staffReason);
        events.record(o.getId(), status.name(), before, status, data);
    }

    private Order newOrder(Order.Channel channel, Order.Service service, OrderPolicy p, Instant start) {
        Order o = new Order();
        String code;
        do {
            code = Tokens.orderCode();
        } while (orders.existsByCode(code));
        o.setCode(code);
        o.setQrTokenHash(QrCodes.hash(qr.orderToken(o.getId())));
        o.setChannel(channel);
        o.setService(service);
        o.setStatus(Order.Status.HOLD);
        o.setScheduledStartAt(start);
        o.setPolicySnapshot(support.json(p));
        return o;
    }

    private void createLegs(Order o, List<Machine> chosen, Instant start, OrderPolicy p, List<Long> prices) {
        for (int i = 0; i < chosen.size(); i++) {
            Machine m = chosen.get(i);
            Timeline.Window win = window(chosen, i, start, p);
            MachineReservation r = support.reserve(m.getId(), win.getStart(), win.getEnd());
            legRepository.save(leg(o, i + 1, m, r, win.getStart(),
                    i == 0 ? start.plus(Duration.ofMinutes(p.getGraceMinutes())) : null, prices.get(i)));
        }
        legRepository.flush();
    }

    /** Khung giữ máy của chặng thứ {@code i} (0 = chặng đầu; 1 = sấy sau giặt). */
    private static Timeline.Window window(List<Machine> chosen, int i, Instant start, OrderPolicy p) {
        Machine m = chosen.get(i);
        return i == 0 ? Timeline.firstLeg(start, m.getCycleMinutes(), p)
                : Timeline.dryerAfterWash(start, chosen.get(0).getCycleMinutes(), m.getCycleMinutes(), p);
    }

    /** Giờ bắt đầu dự kiến của từng chặng đặt trước. */
    private static List<Instant> plannedStarts(List<Machine> chosen, Instant start, OrderPolicy p) {
        List<Instant> out = new ArrayList<>();
        for (int i = 0; i < chosen.size(); i++) out.add(window(chosen, i, start, p).getStart());
        return out;
    }

    /** P4: giá chốt của từng chặng = giá máy theo khung giờ tại giờ bắt đầu dự kiến của chặng đó. */
    private List<Long> legPrices(List<Machine> chosen, List<Instant> planned) {
        com.laundry.machine.PriceProfileService.Pricer pricer = pricing.pricer();
        List<Long> out = new ArrayList<>();
        for (int i = 0; i < chosen.size(); i++) out.add(pricer.priceAt(chosen.get(i), planned.get(i)));
        return out;
    }

    private static long sum(List<Long> prices) {
        long total = 0;
        for (long x : prices) total += x;
        return total;
    }

    /**
     * Quy tắc dùng chung của {@link #requireSamePrice} và cờ {@code priceDiffers} trong lịch đổi giờ: true = chặng
     * {@code leg} chuyển sang máy {@code m} bắt đầu lúc {@code newStart} sẽ bị từ chối vì giá khác giá đã chốt. Cùng máy mà
     * giá ở giờ mới bằng giá ở giờ cũ (chủ chỉ đổi giá gốc sau khi đặt) thì không tính là khác giá (UAT G32).
     */
    static boolean priceChanges(OrderLeg leg, Machine m, Instant newStart,
                                java.util.function.BiFunction<Machine, Instant, Long> priceAt) {
        long atNew = priceAt.apply(m, newStart);
        if (atNew == leg.getPriceAmount()) return false;
        boolean sameMachine = m.getId().equals(leg.getMachineId());
        return !(sameMachine && atNew == priceAt.apply(m, leg.getPlannedStartAt()));
    }

    /**
     * Hạ-2 (A1): đánh dấu {@code priceDiffers} cho từng giờ trong lịch đổi giờ của đơn {@code o}, giữ nguyên máy của đơn.
     * Đơn giặt + sấy: giờ chặng sấy suy từ {@link Timeline#dryerAfterWash} như lúc đổi giờ; khác giá ở bất kỳ chặng nào thì
     * đánh dấu. Không ẩn giờ nào.
     */
    public AvailabilityService.MachineDay markPriceChanges(Order o, List<OrderLeg> legs, AvailabilityService.MachineDay day) {
        if (legs.isEmpty() || (day.getNow() == null && day.getStarts().isEmpty())) return day;
        List<Machine> chosen = new ArrayList<>();
        for (OrderLeg leg : legs) {
            Optional<Machine> m = machines.findById(leg.getMachineId());
            if (!m.isPresent() || m.get().getPriceVnd() == null) return day; // máy chưa có giá: không đánh dấu, đổi giờ tự báo lỗi
            chosen.add(m.get());
        }
        OrderPolicy p = support.policy(o);
        com.laundry.machine.PriceProfileService.Pricer pricer = pricing.pricer();
        java.util.function.Function<AvailabilityService.Start, AvailabilityService.Start> mark = st -> {
            if (st == null) return null;
            for (int i = 0; i < legs.size(); i++) {
                if (priceChanges(legs.get(i), chosen.get(i), window(chosen, i, st.getStart(), p).getStart(), pricer::priceAt)) {
                    return st.withPriceDiffers(true);
                }
            }
            return st;
        };
        List<AvailabilityService.Start> starts = new ArrayList<>();
        for (AvailabilityService.Start st : day.getStarts()) starts.add(mark.apply(st));
        return new AvailabilityService.MachineDay(day.getMachine(), day.getDate(), day.getHoldMinutes(), day.getMessage(),
                mark.apply(day.getNow()), starts, day.getFree());
    }

    /**
     * Đổi giờ giữ nguyên tiền: giá của máy tại giờ mới phải bằng giá đã chốt. Cùng máy mà giá ở giờ mới bằng giá ở giờ cũ
     * (chỉ chủ đổi giá gốc sau khi đặt) thì vẫn giữ giá đã chốt (UAT G32). Giờ mới rơi vào khung giá khác thì từ chối.
     */
    private void requireSamePrice(OrderLeg leg, Machine m, Instant newStart) {
        if (!priceChanges(leg, m, newStart, pricing::priceAt)) return;
        boolean sameMachine = m.getId().equals(leg.getMachineId());
        long atOld = pricing.priceAt(m, leg.getPlannedStartAt());
        if (sameMachine || atOld == leg.getPriceAmount()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Giờ mới có giá khác giá đã chốt nên không đổi được. "
                    + "Lưu ý: hủy đơn thì tiền đã trả không tự hoàn");
        }
        throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Đổi giờ chỉ chọn được máy cùng giá");
    }

    /** Đặt ngay: chặng đầu giữ từ bây giờ (gồm 5' thanh toán) hoặc từ lúc máy rảnh. */
    private void createLegsWalkIn(Order o, List<Machine> chosen, Instant holdFrom, Instant worstT, OrderPolicy p,
                                  List<Long> prices) {
        Machine first = chosen.get(0);
        Timeline.Window w = Timeline.firstLeg(worstT, first.getCycleMinutes(), p);
        MachineReservation r = support.reserve(first.getId(), holdFrom, w.getEnd());
        legRepository.save(leg(o, 1, first, r, holdFrom, o.getCheckinDeadlineAt(), prices.get(0)));
        if (chosen.size() > 1) {
            Machine dryer = chosen.get(1);
            Timeline.Window dw = Timeline.dryerAfterWash(worstT, first.getCycleMinutes(), dryer.getCycleMinutes(), p);
            MachineReservation dr = support.reserve(dryer.getId(), dw.getStart(), dw.getEnd());
            legRepository.save(leg(o, 2, dryer, dr, dw.getStart(), null, prices.get(1)));
        }
        legRepository.flush();
    }

    private static OrderLeg leg(Order o, int no, Machine m, MachineReservation r, Instant planned, Instant deadline, long price) {
        OrderLeg l = new OrderLeg();
        l.setOrderId(o.getId());
        l.setLegNo(no);
        l.setMachineType(m.getMachineType());
        l.setMachineId(m.getId());
        l.setReservationId(r.getId());
        l.setPriceAmount(price);
        l.setCycleMinutes(m.getCycleMinutes());
        l.setCapacityKg(m.getCapacityKg());
        l.setPlannedStartAt(planned);
        l.setStartDeadlineAt(deadline);
        return l;
    }

    /**
     * Giờ bắt đầu theo phút. {@code startAt} null = đặt ngay: phút hiện tại, hoặc phút kế tiếp khi lượt trước vừa hết giữa
     * phút này. Máy chủ tự lấy giờ để khách xem màn hình lâu rồi mới bấm vẫn đặt được.
     */
    private Instant startOf(Order.Service service, Instant startAt, UUID washerId, UUID dryerId, UUID ignoreOrderId) {
        if (startAt != null) return AvailabilityService.floorMinute(startAt);
        Instant now = AvailabilityService.floorMinute(clock.instant());
        for (Instant t : List.of(now, now.plusSeconds(60))) {
            AvailabilityService.AdvanceResult avail = availability.advance(service, t, washerId, ignoreOrderId);
            AvailabilityService.Option w = findOption(avail.getWashers(), washerId);
            AvailabilityService.Option d = findOption(avail.getDryers(), dryerId);
            if ((!AvailabilityService.needs(service, Machine.Type.WASHER) || (w != null && w.isAvailable()))
                    && (!AvailabilityService.needs(service, Machine.Type.DRYER) || (d != null && d.isAvailable()))) return t;
        }
        return now;
    }

    private List<Machine> pickMachines(Order.Service service, UUID washerId, UUID dryerId,
                                       AvailabilityService.AdvanceResult avail) {
        List<Machine> out = new ArrayList<>();
        if (AvailabilityService.needs(service, Machine.Type.WASHER)) out.add(pick(washerId, avail.getWashers(), Machine.Type.WASHER));
        if (AvailabilityService.needs(service, Machine.Type.DRYER)) out.add(pick(dryerId, avail.getDryers(), Machine.Type.DRYER));
        return out;
    }

    private Machine pick(UUID id, List<AvailabilityService.Option> options, Machine.Type type) {
        if (id == null) throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Chọn " + label(type));
        AvailabilityService.Option o = findOption(options, id);
        if (o == null) {
            throw new BusinessException(ErrorCode.MACHINE_TYPE_MISMATCH, "Máy không phải " + label(type));
        }
        availability.requireBookable(o);
        return machines.findById(id).get();
    }

    /** Lựa chọn đầu tiên đúng máy {@code machineId}; null = không có. */
    private static AvailabilityService.Option findOption(List<AvailabilityService.Option> options, UUID machineId) {
        for (AvailabilityService.Option x : options) {
            if (x.getMachineId().equals(machineId)) {
                return x;
            }
        }
        return null;
    }

    /** Có chặng đã chạy (không còn chờ kích hoạt và không bị hủy). */
    private static boolean anyLegRan(List<OrderLeg> legs) {
        for (OrderLeg l : legs) {
            if (!l.notStarted() && l.getStatus() != OrderLeg.Status.CANCELLED) {
                return true;
            }
        }
        return false;
    }

    private static boolean allCancelled(List<OrderLeg> legs) {
        for (OrderLeg l : legs) {
            if (l.getStatus() != OrderLeg.Status.CANCELLED) {
                return false;
            }
        }
        return true;
    }

    /** Máy của chặng đầu tiên thuộc loại {@code type}; null = không có. */
    private static UUID firstMachineOf(List<OrderLeg> legs, Machine.Type type) {
        for (OrderLeg l : legs) {
            if (l.getMachineType() == type) {
                return l.getMachineId();
            }
        }
        return null;
    }

    private Order lockOwned(UUID customerId, UUID orderId) {
        Optional<Order> found = orders.lock(orderId);
        if (!found.isPresent()) {
            throw BusinessException.notFound("đơn");
        }
        Order o = found.get();
        if (!customerId.equals(o.getCustomerId())) throw BusinessException.notFound("đơn");
        return o;
    }

    private void setStatus(Order o, Order.Status status, String event) {
        Order.Status before = o.getStatus();
        o.setStatus(status);
        events.record(o.getId(), event, before, status, Map.of("paid", o.getPaidAmount()));
    }

    private static void requireServiceEnabled(StoreSettings s, Order.Service service) {
        boolean on;
        switch (service) {
            case WASH:
                on = s.isWashEnabled();
                break;
            case DRY:
                on = s.isDryEnabled();
                break;
            case WASH_DRY:
                on = s.isWashDryEnabled();
                break;
            case LAUNDRY:
                on = s.isLaundryServiceEnabled();
                break;
            default:
                throw new IllegalStateException("Unexpected value: " + service);
        }
        if (!on || service == Order.Service.LAUNDRY) throw new BusinessException(ErrorCode.SERVICE_DISABLED);
    }

    private boolean isLaundry(UUID orderId) {
        Optional<Order> found = orders.findById(orderId);
        return found.isPresent() && found.get().getService() == Order.Service.LAUNDRY;
    }

    private static String label(Machine.Type t) {
        return t == Machine.Type.WASHER ? "máy giặt" : "máy sấy";
    }

    private static Instant min(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }
}
