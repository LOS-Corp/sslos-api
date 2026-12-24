package com.laundry.order;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceCommand;
import com.laundry.device.DeviceCommandService;
import com.laundry.device.DeviceEvents;
import com.laundry.machine.DryerTimePack;
import com.laundry.machine.DryerTimePackRepository;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineReservation;
import com.laundry.payment.PaymentEvents;
import com.laundry.payment.PaymentIntent;
import com.laundry.payment.PaymentService;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import com.laundry.store.StoreSettings;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Mua thêm phút sấy khi máy sấy đang chạy (§8.4): chỉ bán khi phần thêm không chồng lên lượt kế tiếp, tối đa
 * {@code dryerExtensionMaxMinutes} mỗi lượt; trả xong mà máy không nhận lệnh thì báo khách (không hoàn tiền tự động).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DryerExtensionService {

    /** Máy sấy còn ít hơn chừng này giây thì thôi bán thêm phút: khách không kịp trả trước khi máy dừng. */
    static final int EXTENSION_MIN_REMAINING_SECONDS = 60;
    /** Dùng chung cho mọi đường lượt rời RUNNING: máy xong, máy lỗi / dừng giữa chừng, nhân viên dừng. */
    static final String CLOSED_ON_FINISH = "Máy sấy đã dừng trước khi nhận được tiền";

    private final DryerExtensionRepository extensions;
    private final DryerTimePackRepository packs;
    private final OrderRepository orders;
    private final OrderLegRepository legs;
    private final BookingSupport support;
    private final PaymentService payments;
    private final NotificationService notifications;
    private final DeviceCommandService commands;
    private final MachineRunService runs;
    private final OrderEventLog events;
    private final Clock clock;

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Purchase {
        private final DryerExtension extension;
        private final PaymentIntent intent;

        public Purchase(DryerExtension extension, PaymentIntent intent) {
            this.extension = extension;
            this.intent = intent;
        }
    }

    @Transactional
    public Purchase purchase(UUID orderId, int legNo, UUID packId, boolean useWallet, UUID customerId) {
        support.lockSchedule();
        Optional<Order> foundOrder = orders.lock(orderId);
        if (!foundOrder.isPresent()) {
            throw BusinessException.notFound("đơn");
        }
        Order o = foundOrder.get();
        if (customerId != null && !customerId.equals(o.getCustomerId())) {
            throw BusinessException.notFound("đơn");
        }
        OrderLeg leg = lockLeg(orderId, legNo);
        if (leg.getMachineType() != Machine.Type.DRYER || leg.getStatus() != OrderLeg.Status.RUNNING) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Chỉ mua thêm phút khi máy sấy đang chạy");
        }
        // Phiếu không được sống lâu hơn máy: máy dừng rồi mới trả thì không cộng được phút (UAT KIO-16).
        Instant now = clock.instant();
        Instant end = leg.getExpectedEndAt();
        if (end != null && Duration.between(now, end).getSeconds() < EXTENSION_MIN_REMAINING_SECONDS) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Máy sấy sắp xong. Chỉ mua thêm được khi còn hơn "
                    + EXTENSION_MIN_REMAINING_SECONDS + " giây");
        }
        Instant expiresAt = now.plus(Duration.ofMinutes(StoreSettings.PAYMENT_HOLD_MINUTES));
        if (end != null && end.isBefore(expiresAt)) {
            expiresAt = end;
        }
        Optional<DryerTimePack> foundPack = packs.findById(packId);
        boolean packUsable = foundPack.isPresent() && foundPack.get().isActive()
                && foundPack.get().getMachineId().equals(leg.getMachineId());
        if (!packUsable) {
            throw BusinessException.notFound("gói sấy của máy này");
        }
        DryerTimePack pack = foundPack.get();
        OrderPolicy p = support.policy(o);
        // Tổng phút của các lần mua thêm đang chờ trả / đã trả nhưng chưa áp vào máy.
        int pending = 0;
        for (DryerExtension e : extensions.findByOrderLegIdOrderByCreatedAt(leg.getId())) {
            if (e.getStatus() == DryerExtension.Status.PENDING_PAYMENT || e.getStatus() == DryerExtension.Status.PAID) {
                pending += e.getMinutes();
            }
        }
        if (leg.getExtraMinutes() + pending + pack.getMinutes() > p.getDryerExtensionMaxMinutes()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "Mỗi lượt chỉ sấy thêm tối đa " + p.getDryerExtensionMaxMinutes() + " phút");
        }
        MachineReservation r = support.reservation(leg);
        if (!support.tryResize(leg, r.getStartsAt(), r.getEndsAt().plus(Duration.ofMinutes(pack.getMinutes())))) {
            throw new BusinessException(ErrorCode.MACHINE_UNAVAILABLE, "Máy có lượt kế tiếp, không thêm được thời gian");
        }
        DryerExtension ext = new DryerExtension();
        ext.setOrderLegId(leg.getId());
        ext.setPackId(pack.getId());
        ext.setMinutes(pack.getMinutes());
        ext.setPriceAmount(pack.getPriceVnd());
        extensions.saveAndFlush(ext);
        PaymentIntent intent = payments.create(o, PaymentIntent.Purpose.DRYER_EXTENSION, pack.getPriceVnd(), useWallet,
                expiresAt);
        ext.setPaymentIntentId(intent.getId());
        if (intent.getStatus() == PaymentIntent.Status.PAID) {
            paid(ext, o, leg);   // ví trả đủ
        }
        return new Purchase(ext, intent);
    }

    @EventListener
    public void onPaid(PaymentEvents.IntentPaid e) {
        if (e.getPurpose() != PaymentIntent.Purpose.DRYER_EXTENSION) {
            return;
        }
        Optional<DryerExtension> found = extensions.findByPaymentIntentId(e.getIntentId());
        if (!found.isPresent()) {
            return;
        }
        DryerExtension ext = found.get();
        if (ext.getStatus() != DryerExtension.Status.PENDING_PAYMENT) {
            return;
        }
        Order o = orders.lock(e.getOrderId()).get();
        OrderLeg leg = legs.lock(ext.getOrderLegId()).get();
        paid(ext, o, leg);
    }

    private void paid(DryerExtension ext, Order o, OrderLeg leg) {
        if (ext.getStatus() != DryerExtension.Status.PENDING_PAYMENT) {
            return;
        }
        ext.setStatus(DryerExtension.Status.PAID);
        o.setTotalAmount(o.getTotalAmount() + ext.getPriceAmount());
        o.setDepositAmount(Math.min(o.getDepositAmount(), o.getTotalAmount()));
        if (leg.getStatus() != OrderLeg.Status.RUNNING) {
            // Tiền về khi lượt đã xong: không gửi lệnh, máy có thể đang chạy cho khách sau (UAT G19).
            fail(ext, o, leg, "Máy sấy đã chạy xong trước khi nhận được tiền");
            return;
        }
        UUID commandId = UUID.randomUUID();
        ext.setDeviceCommandId(commandId);
        boolean sent = false;
        try {
            sent = commands.trySend(commands.machineTarget(leg.getMachineId()), new DeviceCommandService.Spec(commandId,
                    "EXTEND_CYCLE", Map.of("extraSeconds", ext.getMinutes() * 60, "runId", leg.getId().toString()), DeviceCommand.Source.SYSTEM, null,
                    leg.getId(), null, null));
        } catch (RuntimeException ex) {
            log.warn("EXTEND_CYCLE for {} not sent: {}", o.getCode(), ex.getMessage());
        }
        if (!sent) {
            fail(ext, o, leg, "Máy không nhận lệnh");
        } else {
            events.record(o.getId(), "DRYER_EXTENSION_PAID", o.getStatus(), o.getStatus(),
                    Map.of("minutes", ext.getMinutes()));
        }
    }

    @EventListener
    @Transactional
    public void onExpired(PaymentEvents.IntentExpired e) {
        if (e.getPurpose() != PaymentIntent.Purpose.DRYER_EXTENSION) {
            return;
        }
        Optional<DryerExtension> found = extensions.findByPaymentIntentId(e.getIntentId());
        if (!found.isPresent()) {
            return;
        }
        DryerExtension ext = found.get();
        if (ext.getStatus() != DryerExtension.Status.PENDING_PAYMENT) {
            return;
        }
        ext.setStatus(DryerExtension.Status.EXPIRED);
        OrderLeg leg = legs.lock(ext.getOrderLegId()).get();
        giveBack(leg, ext.getMinutes());
    }

    /** Lượt rời RUNNING (xong, gián đoạn, nhân viên dừng): đóng phiếu mua thêm đang chờ trả của lượt sấy đó. */
    @EventListener
    public void onRunEnded(MachineRunService.RunEnded e) {
        closePendingOnFinish(e.getOrder(), e.getLeg());
    }

    /**
     * Máy sấy dừng thì phiếu mua thêm phút đang chờ trả hết hiệu lực: lần mua chuyển EXPIRED, phiếu DRYER_EXTENSION của
     * đơn bị hủy (link payOS hủy sau commit). Không trả lại giờ máy: khoảng giữ đã tính lại theo giờ xong thật (UAT G19).
     * Tiền về trễ sau đó đi luồng tiền trễ (biên nhận REJECTED, chủ trả lại).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void closePendingOnFinish(Order o, OrderLeg leg) {
        if (leg.getMachineType() != Machine.Type.DRYER) {
            return;
        }
        int closed = 0;
        for (DryerExtension ext : extensions.findByOrderLegIdOrderByCreatedAt(leg.getId())) {
            if (ext.getStatus() == DryerExtension.Status.PENDING_PAYMENT) {
                ext.setStatus(DryerExtension.Status.EXPIRED);
                closed++;
            }
        }
        if (closed == 0) {
            return;
        }
        payments.cancelPending(o.getId(), PaymentIntent.Purpose.DRYER_EXTENSION);
        events.record(o.getId(), "DRYER_EXTENSION_EXPIRED", o.getStatus(), o.getStatus(),
                Map.of("why", CLOSED_ON_FINISH, "count", closed));
    }

    @EventListener
    public void onAck(DeviceEvents.CommandAck e) {
        if (e.getCommandId() == null || !"EXTEND_CYCLE".equals(e.getCommand())) {
            return;
        }
        Optional<DryerExtension> found = extensions.findByDeviceCommandId(e.getCommandId());
        if (!found.isPresent()) {
            return;
        }
        DryerExtension ext = found.get();
        if (ext.getStatus() != DryerExtension.Status.PAID) {
            return;
        }
        Order o = orders.lock(legs.orderIdOf(ext.getOrderLegId()).get()).get();
        OrderLeg leg = legs.lock(ext.getOrderLegId()).get();
        if (e.isSuccess()) {
            ext.setStatus(DryerExtension.Status.APPLIED);
            ext.setAppliedAt(clock.instant());
            leg.setExtraMinutes(leg.getExtraMinutes() + ext.getMinutes());
            if (leg.getExpectedEndAt() != null) {
                leg.setExpectedEndAt(leg.getExpectedEndAt().plus(Duration.ofMinutes(ext.getMinutes())));
                if (leg.getStatus() == OrderLeg.Status.RUNNING) runs.remindEnding(o, leg, clock.instant());
            }
            events.record(o.getId(), "DRYER_EXTENDED", o.getStatus(), o.getStatus(),
                    Map.of("minutes", ext.getMinutes()));
        } else {
            fail(ext, o, leg, "Máy từ chối: " + e.getReason());
        }
    }

    /** Trả tiền rồi mà quá 1 phút máy không xác nhận: coi như không nhận lệnh. */
    @Transactional
    public void failIfUnconfirmed(UUID extId) {
        Optional<DryerExtension> found = extensions.lock(extId);
        if (!found.isPresent()) {
            return;
        }
        DryerExtension ext = found.get();
        if (ext.getStatus() != DryerExtension.Status.PAID) {
            return;
        }
        if (!ext.getUpdatedAt().isBefore(clock.instant().minusSeconds(60))) {
            return;
        }
        Order o = orders.lock(legs.orderIdOf(ext.getOrderLegId()).get()).get();
        OrderLeg leg = legs.lock(ext.getOrderLegId()).get();
        fail(ext, o, leg, "Máy không xác nhận");
    }

    private void fail(DryerExtension ext, Order o, OrderLeg leg, String why) {
        ext.setStatus(DryerExtension.Status.FAILED);
        giveBack(leg, ext.getMinutes());
        notifications.order(o, Notification.Type.ORDER_CANCELLED, "Đơn " + o.getCode() + ": chưa thêm được phút sấy",
                why + ". " + CancellationRules.MONEY_HELP + ".", null, "EXTENSION_FAILED:" + ext.getId());
        events.record(o.getId(), "DRYER_EXTENSION_FAILED", o.getStatus(), o.getStatus(), Map.of("why", why));
    }

    /** Trả lại phần giờ máy đã giữ thêm. Lượt đã xong thì khoảng giữ đã tính lại theo giờ xong thật, không trừ nữa (UAT G19). */
    private void giveBack(OrderLeg leg, int minutes) {
        if (leg.getStatus() != OrderLeg.Status.RUNNING) {
            return;
        }
        MachineReservation r = support.reservation(leg);
        Instant end = r.getEndsAt().minus(Duration.ofMinutes(minutes));
        Instant newEnd;
        if (end.isAfter(r.getStartsAt())) {
            newEnd = end;
        } else {
            newEnd = r.getStartsAt().plusSeconds(60);
        }
        support.tryResize(leg, r.getStartsAt(), newEnd);
    }

    /** Chặng số legNo của đơn, đã khóa; không có thì báo không tìm thấy. */
    private OrderLeg lockLeg(UUID orderId, int legNo) {
        // Khóa thẳng, không đọc thường trước: tránh 409 khi bo vừa ghi giờ xong của lượt (UAT KIO-18).
        Optional<OrderLeg> locked = legs.lockByOrderAndLegNo(orderId, legNo);
        if (!locked.isPresent()) {
            throw BusinessException.notFound("chặng");
        }
        return locked.get();
    }

    @Component
    @ConditionalOnProperty(prefix = "app.jobs", name = "enabled", havingValue = "true", matchIfMissing = true)
    @RequiredArgsConstructor
    public static class Job {
        private final DryerExtensionRepository extensions;
        private final DryerExtensionService service;
        private final Clock clock;

        @Scheduled(fixedDelay = 20_000, initialDelay = 30_000)
        public void run() {
            for (UUID id : extensions.unconfirmed(clock.instant().minusSeconds(60))) {
                try {
                    service.failIfUnconfirmed(id);
                } catch (RuntimeException e) {
                    log.warn("extension {} check failed: {}", id, e.getMessage());
                }
            }
        }
    }
}
