package com.laundry.order;

import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.payment.Payment;
import com.laundry.payment.PaymentIntent;
import com.laundry.payment.PaymentService;
import com.laundry.refund.Refund;
import com.laundry.refund.RefundService;
import com.laundry.user.User;
import com.laundry.user.UserRepository;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Dữ liệu trả cho app / kiosk / web quản lý. */
@Component
@RequiredArgsConstructor
public class OrderViews {

    private final OrderLegRepository legs;
    private final MachineRepository machines;
    private final PaymentService payments;
    private final RefundService refunds;
    private final OrderEventLog events;
    private final QrCodes qr;
    private final BookingSupport support;
    private final FoundItemService foundItems;
    private final com.laundry.assisted.LaundryViews laundryViews;
    private final VoucherService vouchers;
    private final UserRepository users;

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class LegView {
        private final int legNo;
        private final Machine.Type machineType;
        private final UUID machineId;
        private final String machineCode;
        /** Tên khách thấy của máy (vd. "Máy giặt số 1"); null = chưa đặt, hiện số hiệu. */
        private final String machineName;
        private final long priceAmount;
        private final int cycleMinutes;
        private final BigDecimal capacityKg;
        private final OrderLeg.Status status;
        private final Instant plannedStartAt;
        private final Instant startDeadlineAt;
        private final Instant activationExpiresAt;
        private final Instant startedAt;
        private final Instant expectedEndAt;
        private final Instant finishedAt;
        private final int extraMinutes;
        private final String interruptionReason;
        private final /** Máy xong, đang chờ lấy đồ: hạn lấy đồ (sau đó máy nhận khách sau). */
                          Instant unloadDeadlineAt;

        public LegView(int legNo, Machine.Type machineType, UUID machineId, String machineCode, String machineName, long priceAmount, int cycleMinutes, BigDecimal capacityKg, OrderLeg.Status status, Instant plannedStartAt, Instant startDeadlineAt, Instant activationExpiresAt, Instant startedAt, Instant expectedEndAt, Instant finishedAt, int extraMinutes, String interruptionReason, /** Máy xong, đang chờ lấy đồ: hạn lấy đồ (sau đó máy nhận khách sau). */
                          Instant unloadDeadlineAt) {
            this.legNo = legNo;
            this.machineType = machineType;
            this.machineId = machineId;
            this.machineCode = machineCode;
            this.machineName = machineName;
            this.priceAmount = priceAmount;
            this.cycleMinutes = cycleMinutes;
            this.capacityKg = capacityKg;
            this.status = status;
            this.plannedStartAt = plannedStartAt;
            this.startDeadlineAt = startDeadlineAt;
            this.activationExpiresAt = activationExpiresAt;
            this.startedAt = startedAt;
            this.expectedEndAt = expectedEndAt;
            this.finishedAt = finishedAt;
            this.extraMinutes = extraMinutes;
            this.interruptionReason = interruptionReason;
            this.unloadDeadlineAt = unloadDeadlineAt;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class IntentView {
        private final UUID id;
        private final PaymentIntent.Purpose purpose;
        private final long amount;
        private final long walletAmount;
        private final long gatewayAmount;
        private final PaymentIntent.Status status;
        private final String qrCode;
        private final String checkoutUrl;
        private final Instant expiresAt;
        private final Instant paidAt;
        private final PaymentIntent.Gateway gateway;

        public IntentView(UUID id, PaymentIntent.Purpose purpose, long amount, long walletAmount, long gatewayAmount, PaymentIntent.Status status, String qrCode, String checkoutUrl, Instant expiresAt, Instant paidAt, PaymentIntent.Gateway gateway) {
            this.id = id;
            this.purpose = purpose;
            this.amount = amount;
            this.walletAmount = walletAmount;
            this.gatewayAmount = gatewayAmount;
            this.status = status;
            this.qrCode = qrCode;
            this.checkoutUrl = checkoutUrl;
            this.expiresAt = expiresAt;
            this.paidAt = paidAt;
            this.gateway = gateway;
        }

        public static IntentView of(PaymentIntent i) {
            return i == null ? null : new IntentView(i.getId(), i.getPurpose(), i.getAmount(), i.getWalletAmount(),
                    i.getGatewayAmount(), i.getStatus(), i.getQrCode(), i.getCheckoutUrl(), i.getExpiresAt(), i.getPaidAt(),
                    i.getGateway());
        }
    }

    /** Biên nhận (§14). */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ReceiptView {
        private final String receiptNo;
        private final Payment.Method method;
        private final long amount;
        private final Payment.Status status;
        private final Payment.RejectReason rejectReason;
        private final Instant receivedAt;

        public ReceiptView(String receiptNo, Payment.Method method, long amount, Payment.Status status, Payment.RejectReason rejectReason, Instant receivedAt) {
            this.receiptNo = receiptNo;
            this.method = method;
            this.amount = amount;
            this.status = status;
            this.rejectReason = rejectReason;
            this.receivedAt = receivedAt;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class RefundView {
        private final UUID id;
        private final long amount;
        private final Refund.Reason reason;
        private final Refund.Destination destination;
        private final Refund.Status status;
        private final String note;
        private final Instant createdAt;
        private final Instant completedAt;

        public RefundView(UUID id, long amount, Refund.Reason reason, Refund.Destination destination, Refund.Status status, String note, Instant createdAt, Instant completedAt) {
            this.id = id;
            this.amount = amount;
            this.reason = reason;
            this.destination = destination;
            this.status = status;
            this.note = note;
            this.createdAt = createdAt;
            this.completedAt = completedAt;
        }

        public static RefundView of(Refund r) {
            return new RefundView(r.getId(), r.getAmount(), r.getReasonCode(), r.getDestination(), r.getStatus(),
                    r.getReasonText(), r.getCreatedAt(), r.getCompletedAt());
        }
    }

    /** Khách của đơn: chỉ trả cho màn của nhân viên / chủ cửa hàng (app và kiosk nhận null). */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class CustomerView {
        /** Tên tài khoản; null khi là khách vãng lai (đơn không gắn tài khoản). */
        private final String name;
        /** Số điện thoại của tài khoản; tài khoản không có số hoặc khách vãng lai thì là số khách nhập ở kiosk. */
        private final String phone;
        private final boolean registered;

        public CustomerView(String name, String phone, boolean registered) {
            this.name = name;
            this.phone = phone;
            this.registered = registered;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class OrderView {
        private final UUID id;
        private final String code;
        private final String qrToken;
        private final Order.Channel channel;
        private final Order.Service service;
        private final Order.Status status;
        private final Instant scheduledStartAt;
        private final Instant holdExpiresAt;
        private final Instant checkinOpensAt;
        private final Instant checkinDeadlineAt;
        private final long totalAmount;
        private final long depositAmount;
        private final long paidAmount;
        private final long refundedAmount;
        private final long forfeitedAmount;
        private final long remainingAmount;
        private final int rescheduleCount;
        private final Order.CancellationKind cancellationKind;
        private final String cancelReason;
        private final Instant createdAt;
        private final Instant completedAt;
        private final Instant cancelledAt;
        private final List<LegView> legs;
        private final IntentView pendingPayment;
        private final List<ReceiptView> receipts;
        private final List<RefundView> refunds;
        private final com.laundry.assisted.LaundryViews.LaundryView laundry;
        private final /** Mã trang theo dõi đơn trên điện thoại (cùng điều kiện với qrToken). */
                            String trackToken;
        private final /** Đồ khách để quên trong máy, nhân viên đang giữ hoặc đã trả (không gồm đồ đã thanh lý). */
                            List<FoundItemService.CustomerView> foundItems;
        private final /** Tiền giảm nhờ mã giảm giá (totalAmount đã trừ) và mã đã dùng (null nếu không dùng). */
                            long discountAmount;
        private final String voucherCode;
        private final /** Khách của đơn; chỉ có ở màn nhân viên / chủ cửa hàng, nơi khác là null. */
                            CustomerView customer;

        public OrderView(UUID id, String code, String qrToken, Order.Channel channel, Order.Service service, Order.Status status, Instant scheduledStartAt, Instant holdExpiresAt, Instant checkinOpensAt, Instant checkinDeadlineAt, long totalAmount, long depositAmount, long paidAmount, long refundedAmount, long forfeitedAmount, long remainingAmount, int rescheduleCount, Order.CancellationKind cancellationKind, String cancelReason, Instant createdAt, Instant completedAt, Instant cancelledAt, List<LegView> legs, IntentView pendingPayment, List<ReceiptView> receipts, List<RefundView> refunds, com.laundry.assisted.LaundryViews.LaundryView laundry, /** Mã trang theo dõi đơn trên điện thoại (cùng điều kiện với qrToken). */
                            String trackToken, /** Đồ khách để quên trong máy, nhân viên đang giữ hoặc đã trả (không gồm đồ đã thanh lý). */
                            List<FoundItemService.CustomerView> foundItems, /** Tiền giảm nhờ mã giảm giá (totalAmount đã trừ) và mã đã dùng (null nếu không dùng). */
                            long discountAmount, String voucherCode, CustomerView customer) {
            this.id = id;
            this.code = code;
            this.qrToken = qrToken;
            this.channel = channel;
            this.service = service;
            this.status = status;
            this.scheduledStartAt = scheduledStartAt;
            this.holdExpiresAt = holdExpiresAt;
            this.checkinOpensAt = checkinOpensAt;
            this.checkinDeadlineAt = checkinDeadlineAt;
            this.totalAmount = totalAmount;
            this.depositAmount = depositAmount;
            this.paidAmount = paidAmount;
            this.refundedAmount = refundedAmount;
            this.forfeitedAmount = forfeitedAmount;
            this.remainingAmount = remainingAmount;
            this.rescheduleCount = rescheduleCount;
            this.cancellationKind = cancellationKind;
            this.cancelReason = cancelReason;
            this.createdAt = createdAt;
            this.completedAt = completedAt;
            this.cancelledAt = cancelledAt;
            this.legs = legs;
            this.pendingPayment = pendingPayment;
            this.receipts = receipts;
            this.refunds = refunds;
            this.laundry = laundry;
            this.trackToken = trackToken;
            this.foundItems = foundItems;
            this.discountAmount = discountAmount;
            this.voucherCode = voucherCode;
            this.customer = customer;
        }
    }

    /** {@code withQr}: chỉ chủ đơn (app) và kiosk vừa bán (biên nhận) mới thấy mã QR. */
    @Transactional(readOnly = true)
    public OrderView view(Order o, boolean withQr) {
        return view(o, withQr, withQr, null);
    }

    /**
     * Cho kiosk: không có mã check-in nhưng có mã trang theo dõi (khách quét để theo dõi trên điện thoại; mã này chỉ xem và
     * báo "đã lấy đồ", không mở được máy).
     */
    @Transactional(readOnly = true)
    public OrderView kiosk(Order o) {
        return view(o, false, true, null);
    }

    /** Màn nhân viên / chủ cửa hàng: như {@link #view(Order, boolean)} không có mã QR, kèm khách của đơn. */
    @Transactional(readOnly = true)
    public OrderView staff(Order o) {
        List<Order> one = new ArrayList<>();
        one.add(o);
        List<OrderView> result = staff(one);
        return result.get(0);
    }

    /** Như {@link #staff(Order)} cho cả danh sách: đọc tài khoản khách một lần. */
    @Transactional(readOnly = true)
    public List<OrderView> staff(List<Order> list) {
        List<UUID> customerIds = new ArrayList<>();
        for (Order o : list) {
            if (o.getCustomerId() != null) {
                customerIds.add(o.getCustomerId());
            }
        }
        Map<UUID, User> people = new HashMap<>();
        for (User u : users.findAllById(customerIds)) {
            people.put(u.getId(), u);
        }
        List<OrderView> result = new ArrayList<>();
        for (Order o : list) {
            CustomerView customer = customerOf(o, people);
            result.add(view(o, false, false, customer));
        }
        return result;
    }

    /** Đơn gắn tài khoản: tên và số của tài khoản. Không gắn: khách vãng lai, số khách nhập ở kiosk. */
    static CustomerView customerOf(Order o, Map<UUID, User> people) {
        User u = null;
        if (o.getCustomerId() != null) {
            u = people.get(o.getCustomerId());
        }
        if (u == null) {
            return new CustomerView(null, o.getGuestPhone(), false);
        }
        String phone = u.getPhone();
        if (phone == null) {
            phone = o.getGuestPhone();
        }
        return new CustomerView(u.getFullName(), phone, true);
    }

    private OrderView view(Order o, boolean withQr, boolean withTrack, CustomerView customer) {
        List<OrderLeg> ls = legs.findByOrderIdOrderByLegNo(o.getId());
        List<UUID> machineIds = new ArrayList<>();
        for (OrderLeg l : ls) {
            machineIds.add(l.getMachineId());
        }
        Map<UUID, String> codes = new HashMap<>();
        Map<UUID, String> names = new HashMap<>();
        for (Machine m : machines.findAllById(machineIds)) {
            codes.put(m.getId(), m.getCode());
            names.put(m.getId(), m.getDisplayName());
        }
        int unloadMinutes = support.policy(o).getUnloadMinutes();
        // Phiếu thu đang chờ trả: lấy phiếu cuối cùng trong danh sách.
        PaymentIntent pending = null;
        for (PaymentIntent i : payments.intentsOf(o.getId())) {
            if (i.getStatus() == PaymentIntent.Status.PENDING) {
                pending = i;
            }
        }
        // Tính từng phần theo đúng thứ tự cũ của các tham số.
        String qrToken = withQr ? qr.orderToken(o.getId()) : null;
        List<LegView> legViews = new ArrayList<>();
        for (OrderLeg l : ls) {
            legViews.add(new LegView(l.getLegNo(), l.getMachineType(), l.getMachineId(),
                    codes.get(l.getMachineId()), names.get(l.getMachineId()), l.getPriceAmount(), l.getCycleMinutes(), l.getCapacityKg(),
                    l.getStatus(), l.getPlannedStartAt(), l.getStartDeadlineAt(), l.getActivationExpiresAt(),
                    l.getStartedAt(), l.getExpectedEndAt(), l.getFinishedAt(), l.getExtraMinutes(),
                    l.getInterruptionReason(), unloadDeadline(l, unloadMinutes)));
        }
        IntentView pendingView = IntentView.of(pending);
        List<ReceiptView> receipts = new ArrayList<>();
        for (Payment p : payments.paymentsOf(o.getId())) {
            receipts.add(new ReceiptView(p.getReceiptNo(), p.getMethod(), p.getAmount(), p.getStatus(),
                    p.getRejectReason(), p.getReceivedAt()));
        }
        List<RefundView> refundViews = new ArrayList<>();
        for (Refund r : refunds.ofOrder(o.getId())) {
            refundViews.add(RefundView.of(r));
        }
        boolean laundry = o.getService() == Order.Service.LAUNDRY;
        com.laundry.assisted.LaundryViews.LaundryView laundryView = laundry ? laundryViews.view(o.getId(), withQr, false)
                : null;
        String trackToken = withTrack && !laundry ? qr.trackToken(o.getId()) : null;
        List<FoundItemService.CustomerView> found;
        if (laundry) {
            found = List.of();
        } else {
            found = foundItems.ofOrder(o.getId());
        }
        String voucherCode = vouchers.codeOf(o);
        return new OrderView(o.getId(), o.getCode(), qrToken, o.getChannel(),
                o.getService(), o.getStatus(), o.getScheduledStartAt(), o.getHoldExpiresAt(), o.getCheckinOpensAt(),
                o.getCheckinDeadlineAt(), o.getTotalAmount(), o.getDepositAmount(), o.getPaidAmount(),
                o.getRefundedAmount(), o.getForfeitedAmount(), o.remainingAmount(), o.getRescheduleCount(),
                o.getCancellationKind(), o.getCancelReason(), o.getCreatedAt(), o.getCompletedAt(), o.getCancelledAt(),
                legViews, pendingView, receipts, refundViews, laundryView, trackToken, found,
                o.getDiscountAmount(), voucherCode, customer);
    }

    static Instant unloadDeadline(OrderLeg l, int unloadMinutes) {
        return l.getStatus() == OrderLeg.Status.AWAITING_UNLOAD && l.getFinishedAt() != null
                ? l.getFinishedAt().plusSeconds(unloadMinutes * 60L) : null;
    }

    public List<OrderEventLog.EventView> history(UUID orderId) {
        return events.history(orderId);
    }

}
