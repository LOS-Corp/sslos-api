package com.laundry.order;

import com.laundry.assisted.LockerCodeThrottle;
import com.laundry.audit.AuditService;
import com.laundry.common.Phones;
import com.laundry.common.Reasons;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceCommand;
import com.laundry.device.DeviceCommandService;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineReservation;
import com.laundry.machine.MachineRepository;
import com.laundry.payment.PaymentIntent;
import com.laundry.payment.PaymentService;
import com.laundry.store.StoreSettings;
import com.laundry.user.User;
import com.laundry.user.UserRepository;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Kiosk là nơi duy nhất check-in và kích hoạt máy (§1, §8). QR quét được nhiều lần trong thời gian check-in, tiền
 * chỉ thu một lần (§7.4).
 */
@Service
@RequiredArgsConstructor
public class CheckInService {

    public enum Outcome {
        /** Kiosk hiện "Mời ra máy số X bấm START trong N phút". */
        ACTIVATED,
        /** Đã kích hoạt, vẫn còn thời hạn bấm START. */
        ALREADY_ACTIVATED,
        /** Còn phải trả: kiosk hiện QR của {@code payment}. */
        PAYMENT_REQUIRED,
        TOO_EARLY,
        /** Máy của lượt còn bận (máy sấy chưa rảnh, máy được đổi): {@code alternatives} là máy cùng loại, cùng giá đang rảnh. */
        MACHINE_BUSY,
        CHECKIN_CLOSED,
        /** Hết giờ chờ dọn lồng, đơn (hoặc lượt sấy) sắp được đóng vì lỗi cửa hàng: quét lại sau khoảng một phút. */
        CLOSING,
        /** Máy đang chạy / đang chờ lấy đồ. */
        RUNNING,
        /** Máy sấy (combo) sẽ tự kích hoạt khi máy giặt xong. */
        WAITING_WASHER,
        /** Máy được gán hỏng, không có máy thay thế: đơn kết thúc do lỗi cửa hàng (không hoàn tự động). */
        NO_REPLACEMENT,
        /**
         * Khách trước chưa xác nhận lấy hết đồ: kiosk mời khách mở cửa máy xem lồng rồi trả lời ({@link #drumChecked}). Máy
         * chưa mở, thời gian bấm START chưa tính.
         */
        DRUM_CHECK,
        /** Lồng còn đồ của khách trước, chưa có máy khác trống: đơn giữ tới {@code until} chờ nhân viên dọn. */
        DRUM_WAIT,
        /** Không gửi được lệnh xuống máy: gặp nhân viên. */
        MACHINE_PROBLEM,
        /**
         * Vé của đơn đã đóng mà cửa hàng còn giữ đồ khách để quên: kiosk hiện đồ đang giữ ({@code order.foundItems}). Món có
         * {@code compartment} thì khách tự mở ngăn tủ (/found-items/open), món khác thì đưa mã đơn cho nhân viên.
         */
        FOUND_ITEMS
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Alternative {
        private final UUID machineId;
        private final String code;
        /** Giá khách trả trên máy này lúc này (đã áp khung giờ). */
        private final long priceVnd;
        /** H7: giá gốc trước khung giờ; bằng {@code priceVnd} khi không có khung. */
        private final Long listPriceVnd;
        /** H7: nhãn khung giờ đang áp (vd "Thấp điểm"); null khi giá gốc. */
        private final String priceLabel;

        public Alternative(UUID machineId, String code, long priceVnd) {
            this(machineId, code, priceVnd, priceVnd, null);
        }

        public Alternative(UUID machineId, String code, long priceVnd, Long listPriceVnd, String priceLabel) {
            this.machineId = machineId;
            this.code = code;
            this.priceVnd = priceVnd;
            this.listPriceVnd = listPriceVnd;
            this.priceLabel = priceLabel;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Result {
        private final Outcome outcome;
        private final Order order;
        private final String machineCode;
        private final Instant until;
        private final PaymentIntent payment;
        private final List<Alternative> alternatives;
        private final String message;

        public Result(Outcome outcome, Order order, String machineCode, Instant until, PaymentIntent payment, List<Alternative> alternatives, String message) {
            this.outcome = outcome;
            this.order = order;
            this.machineCode = machineCode;
            this.until = until;
            this.payment = payment;
            this.alternatives = alternatives;
            this.message = message;
        }
    }

    private final OrderRepository orders;
    private final MachineRepository machines;
    private final UserRepository users;
    private final BookingSupport support;
    private final ActivationService activation;
    private final ReassignmentService reassignment;
    private final PaymentService payments;
    private final DeviceCommandService devices;
    private final AuditService audit;
    private final FoundItemRepository foundItems;
    private final FoundItemLocker foundItemLocker;
    private final OrderEventLog events;
    private final DrumCheckService drums;
    private final Clock clock;
    private final com.laundry.machine.PriceProfileService pricing;
    private final LockerCodeThrottle codeThrottle;
    private final com.laundry.issue.RefundTickets refunds;

    /** Đơn đã đóng: vé không còn mở được máy. */
    private static final Set<Order.Status> CLOSED = EnumSet.of(Order.Status.COMPLETED, Order.Status.CANCELLED,
            Order.Status.NO_SHOW, Order.Status.EXPIRED);

    /**
     * Tìm đơn khách đưa ở kiosk ({@link #lookup}). Mã nhập tay bị chặn đoán theo từng mã đơn, chung bộ đếm với luồng giặt hộ
     * ({@link LockerCodeThrottle}); quét QR thì không.
     */
    public Order find(UUID kioskId, String qrToken, String code, String phoneLast4) {
        if (qrToken != null && !qrToken.isBlank()) return lookup(qrToken, code, phoneLast4);
        codeThrottle.checkOrder(kioskId, code, phoneLast4);
        Order o;
        try {
            o = lookup(qrToken, code, phoneLast4);
        } catch (BusinessException e) {
            if (e.code() == ErrorCode.NOT_FOUND) {
                throw new BusinessException(ErrorCode.NOT_FOUND,
                        LockerCodeThrottle.wrongOrder(code, codeThrottle.failedAtCheckIn(kioskId, code, phoneLast4)));
            }
            if (e.code() == ErrorCode.LAUNDRY_ORDER) {
                codeThrottle.orderSucceeded(kioskId, code); // đúng mã và số điện thoại, chỉ là đơn giặt hộ
            }
            throw e;
        }
        codeThrottle.orderSucceeded(kioskId, code);
        return o;
    }

    /** Tìm đơn theo QR, hoặc mã đơn + 4 số cuối điện thoại (§8.1, mất điện thoại). */
    private Order lookup(String qrToken, String code, String phoneLast4) {
        if (qrToken != null && !qrToken.isBlank()) {
            Optional<Order> byQr = orders.findByQrTokenHash(QrCodes.hash(qrToken));
            if (!byQr.isPresent()) {
                if (orders.isLaundryTicket(QrCodes.hash(qrToken))) throw new BusinessException(ErrorCode.LAUNDRY_ORDER);
                throw BusinessException.notFound("đơn của mã QR này");
            }
            return selfService(byQr.get());
        }
        if (code == null || phoneLast4 == null || !phoneLast4.matches("\\d{4}")) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Quét QR, hoặc nhập mã đơn và 4 số cuối điện thoại");
        }
        Optional<Order> byCode = orders.findByCode(code.trim().toUpperCase());
        if (!byCode.isPresent()) {
            throw BusinessException.notFound("đơn");
        }
        Order o = byCode.get();
        String phone;
        if (o.getGuestPhone() != null) {
            phone = o.getGuestPhone();
        } else if (o.getCustomerId() == null) {
            phone = null;
        } else {
            phone = customerPhone(o.getCustomerId());
        }
        if (phone == null || !Phones.lastFour(phone).equals(phoneLast4)) {
            throw BusinessException.notFound("đơn");
        }
        return selfService(o);
    }

    /** Đơn giặt hộ đi đường quét vé tủ: kiosk gặp mã lỗi này thì tự gọi /locker/scan (UAT G40). */
    private static Order selfService(Order o) {
        if (o.getService() == Order.Service.LAUNDRY) throw new BusinessException(ErrorCode.LAUNDRY_ORDER);
        return o;
    }

    @Transactional
    public Result scan(UUID kioskId, String qrToken, String code, String phoneLast4) {
        support.lockSchedule();
        Order o = orders.lock(find(kioskId, qrToken, code, phoneLast4).getId()).get();
        // Khách quay lại nhận đồ bỏ quên thường mang vé của đơn đã xong: cho xem đồ đang giữ thay vì báo vé hết hạn.
        if (CLOSED.contains(o.getStatus()) && foundItems.existsByOrderIdAndStatus(o.getId(), FoundItem.Status.STORED)) {
            FoundItem inLocker = foundItemLocker.ready(o.getId());
            return new Result(Outcome.FOUND_ITEMS, o, null, null, null, List.of(), inLocker != null
                    ? "Đồ bạn để quên đang ở ngăn " + foundItemLocker.readyCompartment(inLocker) + ". Bấm mở ngăn để lấy."
                    : "Nhân viên cửa hàng đang giữ đồ bạn để quên. Đưa mã đơn " + o.getCode() + " cho nhân viên để nhận lại.");
        }
        return checkIn(o, DeviceCommand.Source.KIOSK, kioskId, null);
    }

    /** Nhân viên kích hoạt thủ công khi kiosk lỗi (§12), bắt buộc lý do. */
    @Transactional
    public Result staffActivate(UUID orderId, String rawReason) {
        String reason = Reasons.require(rawReason);
        support.lockSchedule();
        Order o = lockOrder(orderId);
        audit.user("MANUAL_ACTIVATION", "order", orderId.toString(), reason, null, Map.of("code", o.getCode()));
        return checkIn(o, DeviceCommand.Source.STAFF, null, reason);
    }

    /** Máy của lượt còn bận: chuyển sang máy cùng loại, cùng giá đang rảnh (*), rồi kích hoạt. */
    @Transactional
    public Result switchMachine(UUID kioskId, UUID orderId, UUID machineId) {
        support.lockSchedule();
        Order o = lockOrder(orderId);
        OrderLeg leg = currentLeg(o);
        if (leg == null) {
            throw new BusinessException(ErrorCode.ORDER_STATE);
        }
        Alternative alt = null;
        for (Alternative candidate : alternatives(o, leg)) {
            if (candidate.getMachineId().equals(machineId)) {
                alt = candidate;
                break;
            }
        }
        if (alt == null) {
            throw new BusinessException(ErrorCode.MACHINE_UNAVAILABLE);
        }
        Instant now = clock.instant();
        Machine target = machines.findById(alt.getMachineId()).get();
        Instant end = reassignment.endOn(o, leg, target, support.reservation(leg).getEndsAt(), now);
        reassignment.releaseStart(leg, "Đổi sang máy " + target.getCode());
        support.move(leg, alt.getMachineId(), now, end);
        // Máy cùng giá nhưng có thể khác chu kỳ / sức chứa: chặng chạy theo máy mới.
        reassignment.applyMachine(o, leg, target, now);
        return checkIn(o, DeviceCommand.Source.KIOSK, kioskId, null);
    }

    /**
     * Khách trả lời sau khi xem lồng máy của lượt. Trống: mở máy. Còn đồ: khóa máy, chuyển sang máy trống rồi mở máy đó;
     * hết máy thì giữ đơn. Chỉ nhận "còn đồ" khi máy đang chờ xem lồng hoặc đã mở cho chính đơn này. {@code machineId}: máy
     * khách đã xem; đơn vừa sang máy khác (đổi máy, hoặc máy giặt đã chạy và lượt này là máy sấy) thì không ghi cho máy mới.
     */
    @Transactional
    public Result drumChecked(UUID kioskId, UUID orderId, UUID machineId, boolean empty) {
        support.lockSchedule();
        Order o = lockOrder(orderId);
        OrderLeg leg = currentLeg(o);
        if (leg == null || o.getStatus() == Order.Status.HOLD) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Lượt này đã chạy hoặc đơn đã kết thúc");
        }
        if (!leg.getMachineId().equals(machineId)) {
            return checkIn(o, DeviceCommand.Source.KIOSK, kioskId, null);
        }
        Machine m = machines.findById(machineId).get();
        if (empty) {
            if (!m.drumBlocked()) drums.emptyByCustomer(m.getId(), o);
            return checkIn(o, DeviceCommand.Source.KIOSK, kioskId, null);
        }
        boolean opened = leg.getStatus() == OrderLeg.Status.ACTIVATED || leg.getActivatedAt() != null;
        if (!opened && !m.drumBlocked() && !support.drumUnchecked(List.of(m.getId())).contains(m.getId())) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Quét vé để mở máy trước khi báo lồng còn đồ");
        }
        drums.itemsReported(o, leg);
        Result waiting = leaveBlockedMachine(o, leg);
        return waiting != null ? waiting : checkIn(o, DeviceCommand.Source.KIOSK, kioskId, null);
    }

    /** Lồng máy của lượt còn đồ: chuyển sang máy khác (trả null, làm tiếp với máy mới) hoặc giữ đơn chờ nhân viên dọn. */
    private Result leaveBlockedMachine(Order o, OrderLeg leg) {
        if (o.getCheckedInAt() == null) {
            o.setCheckedInAt(clock.instant());
        }
        String from = code(leg);
        if (reassignment.moveOrHoldForDrum(o, leg, true)) {
            return null;
        }
        return new Result(Outcome.DRUM_WAIT, o, from, leg.getStartDeadlineAt(), null, List.of(), "Lồng máy " + from
                + " còn đồ của khách trước và chưa có máy khác trống. Đơn được giữ tới " + hhmm(leg.getStartDeadlineAt())
                + ". Nhân viên đã được báo.");
    }

    private Result checkIn(Order o, DeviceCommand.Source source, UUID kioskId, String reason) {
        Instant now = clock.instant();
        OrderPolicy p = support.policy(o);
        switch (o.getStatus()) {
            case HOLD:
                throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn chưa thanh toán");
            case COMPLETED:
            case CANCELLED:
            case NO_SHOW:
            case EXPIRED:
                throw new BusinessException(ErrorCode.ORDER_STATE,
                        closedMessage(o, support.legs(o.getId()), events::stoppedByStaff) + (CancellationRules.closeHint(o) == null ? "" : " " + CancellationRules.closeHint(o))
                                + dryerNote(o) + refunds.kioskNote(o),
                        Map.of("orderStatus", o.getStatus().name()));
            default:
                break;
        }
        List<OrderLeg> legs = support.legs(o.getId());
        OrderLeg current = currentLeg(o);
        if (current == null) {
            OrderLeg running = null;
            for (OrderLeg l : legs) {
                if (l.getStatus() == OrderLeg.Status.RUNNING || l.getStatus() == OrderLeg.Status.AWAITING_UNLOAD) {
                    running = l;
                    break;
                }
            }
            if (running != null) {
                return new Result(Outcome.RUNNING, o, code(running), running.getExpectedEndAt(), null, List.of(),
                        running.getStatus() == OrderLeg.Status.RUNNING ? "Máy đang chạy" : "Máy đã xong, mời lấy đồ");
            }
            throw new BusinessException(ErrorCode.ORDER_STATE, "Không còn chặng nào chờ kích hoạt");
        }
        OrderLeg leg = current;
        for (OrderLeg l : legs) {
            if (l.getLegNo() < leg.getLegNo() && l.getStatus() == OrderLeg.Status.INTERRUPTED) {
                // Máy giặt hỏng giữa chừng: kiosk mở màn chạy lại / bỏ lượt khi gặp mã này (UAT G15).
                throw new BusinessException(ErrorCode.ORDER_STATE,
                        "Máy " + code(l) + " dừng giữa chừng. Mời chọn chạy lại miễn phí hoặc bỏ lượt này");
            }
        }
        boolean dryerOfCombo = o.getService() == Order.Service.WASH_DRY && leg.getLegNo() == 2;
        if (dryerOfCombo && leg.getStartDeadlineAt() == null) {
            return new Result(Outcome.WAITING_WASHER, o, code(leg), null, null, List.of(),
                    "Máy sấy sẽ tự kích hoạt khi máy giặt xong" + faultHold(". ", o, leg));
        }
        if (!dryerOfCombo && now.isBefore(o.getCheckinOpensAt())) {
            return new Result(Outcome.TOO_EARLY, o, code(leg), o.getCheckinOpensAt(), null, List.of(),
                    "Chưa đến giờ, mời quay lại lúc " + when(o.getCheckinOpensAt(), now) + faultHold(". ", o, leg));
        }
        Instant deadline = leg.getStartDeadlineAt() != null ? leg.getStartDeadlineAt() : o.getCheckinDeadlineAt();
        // Hết giờ chờ dọn lồng mà tác vụ nền chưa kịp đóng (khoảng một phút): không phải khách trễ check-in (L1-04).
        if (now.isAfter(deadline) && leg.getStatus() == OrderLeg.Status.SCHEDULED && reassignment.heldForDrum(o, leg)) {
            return new Result(Outcome.CLOSING, o, code(leg), null, null, List.of(), "Đã hết giờ chờ dọn lồng máy " + code(leg)
                    + ". Cửa hàng đang đóng " + (dryerOfCombo ? "lượt sấy" : "đơn") + " này, không tính vi phạm"
                    + (o.getPaidAmount() > 0 ? "; mã phiếu hoàn tiền có sau khoảng một phút." : "."));
        }
        // Máy sấy chưa mở được vì mất kết nối: MachineRunService.activateDryerIfDue tự mở và tính lại hạn khi máy nối lại.
        if (dryerOfCombo && leg.getStatus() == OrderLeg.Status.SCHEDULED && leg.getActivationCount() == 0
                && (DeviceCommandService.Link.down(devices.link(leg.getMachineId())) || now.isAfter(deadline))) {
            return new Result(Outcome.MACHINE_PROBLEM, o, code(leg), null, null, List.of(), "Máy sấy " + code(leg)
                    + " đang kết nối lại. Lượt sấy vẫn được giữ, máy tự mở khi có mạng.");
        }
        if (now.isAfter(deadline)) {
            return new Result(Outcome.CHECKIN_CLOSED, o, code(leg), deadline, null, List.of(),
                    "Đã hết thời gian check-in, mời gặp nhân viên");
        }
        if (leg.getStatus() == OrderLeg.Status.ACTIVATED && leg.getActivationExpiresAt() != null
                && leg.getActivationExpiresAt().isAfter(now)) {
            ActivationService.Result again = activation.reopen(o, leg, source, kioskId, reason);
            if (!again.isOk()) {
                return new Result(Outcome.MACHINE_PROBLEM, o, code(leg), null, null, List.of(),
                        again.getProblem() + ", mời quét lại vé sau ít giây");
            }
            return new Result(Outcome.ALREADY_ACTIVATED, o, code(leg), leg.getActivationExpiresAt(), null, List.of(),
                    "Mời ra máy số " + code(leg) + " bấm START");
        }
        Machine m = machines.findById(leg.getMachineId()).get();
        if (m.inService() && m.drumBlocked()) {
            Result waiting = leaveBlockedMachine(o, leg);
            if (waiting != null) {
                return waiting;
            }
            deadline = leg.getStartDeadlineAt();
            m = machines.findById(leg.getMachineId()).get();
        }
        // Máy được gán hỏng / bảo trì: chuyển máy, không có máy thay thế thì đơn kết thúc (§12).
        DeviceCommandService.Link link = devices.link(m.getId());
        if (m.inService() && DeviceCommandService.Link.down(link)) {
            // Khách đã tới mà máy mất mạng (UAT G3): không hủy đơn; ghi lại để hết hạn không thành "không đến".
            if (!events.has(o.getId(), BookingService.CHECKIN_MACHINE_OFFLINE)) {
                events.record(o.getId(), BookingService.CHECKIN_MACHINE_OFFLINE, o.getStatus(), o.getStatus(),
                        Map.of("legNo", leg.getLegNo(), "machine", m.getCode()));
            }
            if (link == DeviceCommandService.Link.RECONNECTING) {
                return new Result(Outcome.MACHINE_PROBLEM, o, m.getCode(), null, null, List.of(),
                        "Máy " + m.getCode() + " đang kết nối lại, mời quét lại vé sau ít giây");
            }
            if (!reassignment.moveOrHold(o, leg)) {
                return new Result(Outcome.MACHINE_PROBLEM, o, m.getCode(), null, null, List.of(), "Máy " + m.getCode()
                        + " đang mất kết nối và chưa có máy khác trống. Đơn vẫn được giữ tới " + hhmm(deadline));
            }
        } else if (!m.inService()) {
            if (!reassignment.reassign(o, leg, "Máy " + m.getCode() + " không dùng được lúc check-in")) {
                return new Result(Outcome.NO_REPLACEMENT, o, m.getCode(), null, null, List.of(),
                        "Máy gặp sự cố và không có máy thay thế nên đơn đã hủy." + refunds.kioskNote(o));
            }
        }
        // Lượt giữ bắt đầu muộn hơn bây giờ (máy sấy chưa rảnh, máy được đổi): chỉ kích hoạt khi máy đang rảnh.
        MachineReservation held = support.reservation(leg);
        if (now.isBefore(held.getStartsAt())) {
            Duration length = Duration.between(held.getStartsAt(), held.getEndsAt());
            ScheduleSnapshot snap = support.snapshot(List.of(leg.getMachineId()), now, held.getEndsAt());
            if (!snap.free(leg.getMachineId(), now, held.getStartsAt(), o.getId())) {
                // Báo lúc máy thật sự trống (khách trước lấy đồ + dọn xong), không phải mốc giữ bi quan (UAT KIO-24).
                Instant freeAt = MachineRunService.freeFrom(snap, leg.getMachineId(), o.getId(), now, held.getStartsAt(), length);
                return new Result(Outcome.MACHINE_BUSY, o, code(leg), freeAt, null,
                        alternatives(o, leg), "Máy số " + code(leg) + " đang bận, rảnh lúc " + when(freeAt, now));
            }
            // Máy đã trống: kéo khoảng giữ lên bây giờ (cùng độ dài, không lấn khách sau) rồi mở luôn.
            if (support.tryResize(leg, now, now.plus(length)) && dryerOfCombo) {
                Instant transfer = now.plus(Duration.ofMinutes(p.getTransferMinutes()));
                if (deadline.isAfter(transfer)) {
                    leg.setStartDeadlineAt(transfer);
                    deadline = transfer;
                }
            }
        }
        // Nhân viên kích hoạt tay thì đang đứng ở cửa hàng, tự xem được lồng.
        if (source == DeviceCommand.Source.KIOSK
                && support.drumUnchecked(List.of(leg.getMachineId())).contains(leg.getMachineId())) {
            // Khách ra máy xem rồi quay lại kiosk: không để hết hạn check-in trong lúc đó.
            support.extendStart(o, leg, now.plus(Duration.ofMinutes(p.getStartWindowMinutes())));
            return new Result(Outcome.DRUM_CHECK, o, code(leg), leg.getStartDeadlineAt(), null, List.of(),
                    "Khách trước chưa xác nhận đã lấy hết đồ. Mở cửa máy số " + code(leg) + " xem lồng trước khi dùng");
        }
        if (!o.fullyPaid()) {
            Instant expires = min(now.plus(Duration.ofMinutes(StoreSettings.PAYMENT_HOLD_MINUTES)), deadline);
            if (o.getCheckedInAt() == null) {
                o.setCheckedInAt(now);
            }
            PaymentIntent intent = payments.create(o, PaymentIntent.Purpose.BALANCE, o.remainingAmount(), false, expires);
            return new Result(Outcome.PAYMENT_REQUIRED, o, code(leg), intent.getExpiresAt(), intent, List.of(),
                    "Còn phải trả, quét QR để thanh toán");
        }
        int window;
        if (dryerOfCombo) {
            window = (int) Math.max(1, Duration.between(now, deadline).toMinutes());
        } else {
            window = p.getStartWindowMinutes();
        }
        ActivationService.Result r = activation.activate(o, leg, source, kioskId, reason, window);
        if (!r.isOk()) {
            return new Result(Outcome.MACHINE_PROBLEM, o, r.getMachineCode(), null, null, List.of(), r.getProblem());
        }
        return new Result(Outcome.ACTIVATED, o, r.getMachineCode(), r.getExpiresAt(), null, List.of(),
                "Mời ra máy số " + r.getMachineCode() + " bấm START trong " + window + " phút");
    }

    /**
     * Chặng đầu tiên chưa chạy của đơn; null nếu không có, hoặc còn chặng trước nó đang chạy / chưa chạy.
     */
    private OrderLeg currentLeg(Order o) {
        List<OrderLeg> all = support.legs(o.getId());
        OrderLeg first = null;
        for (OrderLeg leg : all) {
            if (leg.notStarted()) {
                first = leg;
                break;
            }
        }
        if (first == null) {
            return null;
        }
        for (OrderLeg other : all) {
            boolean before = other.getLegNo() < first.getLegNo();
            boolean busy = other.getStatus() == OrderLeg.Status.RUNNING || other.notStarted();
            if (before && busy) {
                return null;
            }
        }
        return first;
    }

    /** Máy cùng loại, cùng giá, đang online, rảnh từ bây giờ tới hết lượt của khách ({@link ReassignmentService#samePriceFree}). */
    private List<Alternative> alternatives(Order o, OrderLeg leg) {
        List<Alternative> result = new ArrayList<>();
        java.time.Instant now = clock.instant();
        com.laundry.machine.PriceProfileService.Pricer pricer = pricing.pricer();
        for (Machine m : reassignment.samePriceFree(o, leg)) {
            // P4: giá theo khung giờ lúc này.
            com.laundry.machine.TimePricing.Applied quote = pricer.quote(m, now);
            result.add(new Alternative(m.getId(), m.getCode(), quote.getPriceVnd(), quote.getListPriceVnd(), quote.getLabel()));
        }
        return result;
    }

    private Order lockOrder(UUID orderId) {
        Optional<Order> found = orders.lock(orderId);
        if (!found.isPresent()) {
            throw BusinessException.notFound("đơn");
        }
        return found.get();
    }

    /** Số điện thoại của tài khoản khách; null nếu không tìm thấy. */
    private String customerPhone(UUID customerId) {
        Optional<User> user = users.findById(customerId);
        if (!user.isPresent()) {
            return null;
        }
        return user.get().getPhone();
    }

    private String code(OrderLeg leg) {
        Optional<Machine> machine = machines.findById(leg.getMachineId());
        if (!machine.isPresent()) {
            return "?";
        }
        String machineCode = machine.get().getCode();
        if (machineCode == null) {
            return "?";
        }
        return machineCode;
    }

    /** Lượt sấy bị hủy vì sao, có dấu cách đầu; rỗng khi không có (L4-06). */
    private String dryerNote(Order o) {
        for (OrderLeg l : support.legs(o.getId())) {
            String note = CancellationRules.dryerNote(o, l, code(l));
            if (note != null) return " " + note;
        }
        return "";
    }

    /** Như {@link #closedMessage(Order)}; hết giờ lấy đồ mà chưa ai xem lồng thì không nói "đã hoàn tất" (HT5-11, HT1-14). */
    static String closedMessage(Order o, List<OrderLeg> legs, java.util.function.Predicate<OrderLeg> stoppedByStaff) {
        if (o.getStatus() == Order.Status.COMPLETED) {
            boolean pending = false;
            Instant finished = null;
            boolean stopped = false;
            for (OrderLeg l : legs) {
                if (!OrderViews.drumCheckPending(l)) continue;
                pending = true;
                Instant f = l.getFinishedAt();
                if (f != null && (finished == null || f.isAfter(finished))) {
                    finished = f;
                    stopped = stoppedByStaff.test(l);
                }
            }
            if (pending) {
                // completedAt là lúc hết giờ lấy đồ, không phải lúc máy xong (L2-01).
                return "Đơn " + o.getCode() + (stopped ? " đã dừng" : " đã xong") + at(finished != null ? finished : o.getCompletedAt())
                        + ", chưa xác nhận lấy đồ. Cửa hàng đang kiểm lồng; nếu còn đồ trong máy, cửa hàng sẽ cất giúp bạn.";
            }
        }
        return closedMessage(o);
    }

    /**
     * Đơn đã kết thúc: nói rõ trạng thái và giờ (UAT B8e). Khách có thể gõ mã đơn chứ không quét QR, nên không nhắc tới QR.
     */
    public static String closedMessage(Order o) {
        String code = o.getCode() == null ? "" : " " + o.getCode();
        Instant cancelled = o.getCancelledAt();
        switch (o.getStatus()) {
            case COMPLETED:
                return "Đơn" + code + " đã hoàn tất" + at(o.getCompletedAt())
                        + ". Nếu còn quên đồ, vui lòng gặp nhân viên hoặc chọn Gặp sự cố.";
            case CANCELLED:
                return "Đơn" + code + " đã bị huỷ" + at(cancelled) + ".";
            case NO_SHOW:
                return "Đơn" + code + " đã kết thúc" + at(cancelled) + " vì quá giờ " + (o.getService() == Order.Service.LAUNDRY ? "gửi đồ" : "check-in") + ".";
            case EXPIRED:
                return "Đơn" + code + " đã hết hạn thanh toán" + at(cancelled) + ".";
            default:
                return "Đơn" + code + " đã kết thúc.";
        }
    }

    private static String at(Instant t) {
        // Kèm ngày: khách có thể quay lại hôm sau.
        return t == null ? "" : " lúc " + java.time.format.DateTimeFormatter.ofPattern("HH:mm 'ngày' dd/MM")
                .withZone(java.time.ZoneId.of("Asia/Ho_Chi_Minh")).format(t);
    }

    /** Câu báo đơn đang giữ vì máy lỗi (L4-07) nối sau lời mời; rỗng khi không giữ. */
    private String faultHold(String lead, Order o, OrderLeg leg) {
        String note = support.faultHoldNote(o, leg, code(leg));
        return note == null ? "" : lead + note;
    }

    /** Giờ, kèm ngày khi không phải hôm nay (UAT G60). */
    static String when(Instant t, Instant now) {
        java.time.ZoneId zone = java.time.ZoneId.of("Asia/Ho_Chi_Minh");
        if (t.atZone(zone).toLocalDate().equals(now.atZone(zone).toLocalDate())) return hhmm(t);
        return java.time.format.DateTimeFormatter.ofPattern("HH:mm 'ngày' dd/MM").withZone(zone).format(t);
    }

    private static String hhmm(Instant t) {
        return java.time.format.DateTimeFormatter.ofPattern("HH:mm").withZone(java.time.ZoneId.of("Asia/Ho_Chi_Minh")).format(t);
    }

    private static Instant min(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }
}
