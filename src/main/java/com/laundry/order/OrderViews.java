package com.laundry.order;

import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.payment.Payment;
import com.laundry.payment.PaymentIntent;
import com.laundry.payment.PaymentService;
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
    private final OrderEventLog events;
    private final QrCodes qr;
    private final BookingSupport support;
    private final FoundItemService foundItems;
    private final com.laundry.assisted.LaundryViews laundryViews;
    private final VoucherService vouchers;
    private final UserRepository users;
    private final com.laundry.device.DeviceCommandService devices;
    private final com.laundry.issue.RefundTickets refunds;
    private final DryerExtensionRepository extensions;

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
        /** Hết giờ lấy đồ, nhân viên chưa xem lồng: đồ có thể còn trong máy dù đơn đã hoàn tất (UAT A4). */
        private final boolean drumCheckPending;
        /** Lượt chưa chạy mà lồng máy còn đồ của khách trước: đơn đang chờ nhân viên dọn (hoặc chờ máy khác trống). */
        private final boolean drumBlocked;
        /**
         * Lượt chưa chạy mà máy đang mất kết nối (bo rớt hoặc đang chờ nối lại): lượt vẫn được giữ, máy tự mở khi có mạng
         * lại hoặc lượt được chuyển sang máy khác trống.
         */
        private final boolean machineLinkDown;
        /** Các lần mua thêm phút sấy đã thu tiền, theo thứ tự mua (HT3-01, HT3-08). */
        private final List<ExtraMinutesView> extras;
        /**
         * Máy giặt của giặt + sấy đang chờ chuyển đồ mà không giữ được tới hạn chuyển: khách kế tiếp bắt đầu lúc này, đồ phải ra
         * trước giờ đó (HT5-21); null = không vướng.
         */
        private final Instant nextCustomerAt;
        /** Máy xong thì khách có bấy nhiêu phút để lấy đồ (hoặc chuyển sang máy sấy), theo cài đặt lúc đặt đơn (HT2-03, HT2-11). */
        private final int minutesAfterEnd;
        /** Khách bấm "Không sấy nữa" (HT3-03): lượt bị bỏ theo ý khách, tiền vẫn tính trong đơn. */
        private final boolean skipped;
        /** Máy sấy đang chạy: chỉ mua thêm phút được khi còn hơn chừng này giây (HT3-12); lượt khác thì null. */
        private final Integer extensionMinSeconds;
        /** Lượt sấy bị hủy khi máy giặt đã chạy: vì sao và tiền thế nào ({@link CancellationRules#dryerNote}); không có thì null. */
        private final String cancelNote;
        /** Máy đã khóa lại vì khách chưa bấm START: quét lại vé ở kiosk trước {@code startDeadlineAt} để mở lại (L5-17). */
        private final boolean relocked;
        /** Lượt đang được giữ vì máy tự báo lỗi (L4-07): mốc chót chờ máy hoạt động lại và câu cho khách; null = không giữ. */
        private final Instant faultHoldUntil;
        private final String faultHoldNote;

        public LegView(int legNo, Machine.Type machineType, UUID machineId, String machineCode, String machineName, long priceAmount, int cycleMinutes, BigDecimal capacityKg, OrderLeg.Status status, Instant plannedStartAt, Instant startDeadlineAt, Instant activationExpiresAt, Instant startedAt, Instant expectedEndAt, Instant finishedAt, int extraMinutes, String interruptionReason, /** Máy xong, đang chờ lấy đồ: hạn lấy đồ (sau đó máy nhận khách sau). */
                          Instant unloadDeadlineAt, boolean drumCheckPending, boolean drumBlocked, boolean machineLinkDown, List<ExtraMinutesView> extras, Instant nextCustomerAt, int minutesAfterEnd, boolean skipped, Integer extensionMinSeconds, String cancelNote, boolean relocked, Instant faultHoldUntil, String faultHoldNote) {
            this.faultHoldUntil = faultHoldUntil;
            this.faultHoldNote = faultHoldNote;
            this.relocked = relocked;
            this.cancelNote = cancelNote;
            this.skipped = skipped;
            this.extensionMinSeconds = extensionMinSeconds;
            this.minutesAfterEnd = minutesAfterEnd;
            this.extras = extras;
            this.nextCustomerAt = nextCustomerAt;
            this.drumBlocked = drumBlocked;
            this.machineLinkDown = machineLinkDown;
            this.drumCheckPending = drumCheckPending;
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

    /**
     * Một lần mua thêm phút sấy đã thu tiền; {@code priceAmount} đã nằm trong tổng tiền đơn. {@code applied} false: máy chưa
     * cộng phút (đang chờ máy xác nhận, hoặc không cộng được).
     */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ExtraMinutesView {
        private final int minutes;
        private final long priceAmount;
        private final boolean applied;

        public ExtraMinutesView(int minutes, long priceAmount, boolean applied) {
            this.minutes = minutes;
            this.priceAmount = priceAmount;
            this.applied = applied;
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
        /** Khoản REJECTED cửa hàng đã chuyển trả lúc nào (V42); null nếu chưa trả hoặc khoản đã ghi nhận cho đơn. */
        private final Instant settledAt;

        public ReceiptView(String receiptNo, Payment.Method method, long amount, Payment.Status status, Payment.RejectReason rejectReason, Instant receivedAt,
                           Instant settledAt) {
            this.receiptNo = receiptNo;
            this.method = method;
            this.amount = amount;
            this.status = status;
            this.rejectReason = rejectReason;
            this.receivedAt = receivedAt;
            this.settledAt = settledAt;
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
        /** Đã thu, đã hoàn, yêu cầu hoàn tiền của đơn; null khi đơn chưa thu đồng nào. */
        private final com.laundry.issue.RefundTickets.RefundView refund;
        /** Check-out lần cuối ở kiosk thì được mã giảm giá ({@link VoucherService#rewardable}). */
        private final boolean checkoutRewardable;

        /** Vì sao cửa hàng hủy đơn, câu cho khách ở kiosk (L1B-02); không lộ lời nhân viên ghi trong {@code cancelReason}. */
        public String getCloseHint() {
            return CancellationRules.closeHint(cancellationKind, cancelReason);
        }

        public OrderView(UUID id, String code, String qrToken, Order.Channel channel, Order.Service service, Order.Status status, Instant scheduledStartAt, Instant holdExpiresAt, Instant checkinOpensAt, Instant checkinDeadlineAt, long totalAmount, long depositAmount, long paidAmount, long remainingAmount, int rescheduleCount, Order.CancellationKind cancellationKind, String cancelReason, Instant createdAt, Instant completedAt, Instant cancelledAt, List<LegView> legs, IntentView pendingPayment, List<ReceiptView> receipts, com.laundry.assisted.LaundryViews.LaundryView laundry, /** Mã trang theo dõi đơn trên điện thoại (cùng điều kiện với qrToken). */
                            String trackToken, /** Đồ khách để quên trong máy, nhân viên đang giữ hoặc đã trả (không gồm đồ đã thanh lý). */
                            List<FoundItemService.CustomerView> foundItems, /** Tiền giảm nhờ mã giảm giá (totalAmount đã trừ) và mã đã dùng (null nếu không dùng). */
                            long discountAmount, String voucherCode, CustomerView customer, com.laundry.issue.RefundTickets.RefundView refund, boolean checkoutRewardable) {
            this.checkoutRewardable = checkoutRewardable;
            this.refund = refund;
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
        return view(o, withQr, withQr);
    }

    /**
     * Cho kiosk: không có mã check-in nhưng có mã trang theo dõi (khách quét để theo dõi trên điện thoại; mã này chỉ xem và
     * báo "đã lấy đồ", không mở được máy).
     */
    @Transactional(readOnly = true)
    public OrderView kiosk(Order o) {
        return view(o, false, true);
    }

    /** Màn nhân viên / chủ cửa hàng: như {@link #view(Order, boolean)} không có mã QR, kèm khách của đơn. */
    @Transactional(readOnly = true)
    public OrderView staff(Order o) {
        return staff(List.of(o)).get(0);
    }

    /** Như {@link #staff(Order)} cho cả danh sách, cùng thứ tự. */
    @Transactional(readOnly = true)
    public List<OrderView> staff(List<Order> list) {
        return views(list, false, false, customers(list));
    }

    /** Khách của một đơn, cho danh sách của nhân viên không cần cả {@link OrderView}. */
    @Transactional(readOnly = true)
    public CustomerView customer(Order o) {
        Map<UUID, User> people = new HashMap<>();
        if (o.getCustomerId() != null) {
            users.findById(o.getCustomerId()).ifPresent(u -> people.put(u.getId(), u));
        }
        return customerOf(o, people);
    }

    /** Như {@link #customer(Order)} cho cả danh sách, theo mã đơn: đọc tài khoản khách một lần. */
    @Transactional(readOnly = true)
    public Map<UUID, CustomerView> customers(List<Order> list) {
        Map<UUID, User> people = new HashMap<>();
        for (User u : users.findAllWithRoles(list.stream().map(Order::getCustomerId).filter(java.util.Objects::nonNull).distinct().toList())) {
            people.put(u.getId(), u);
        }
        Map<UUID, CustomerView> result = new HashMap<>();
        for (Order o : list) result.put(o.getId(), customerOf(o, people));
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

    private OrderView view(Order o, boolean withQr, boolean withTrack) {
        return views(List.of(o), withQr, withTrack, Map.of()).get(0);
    }

    /** Nơi duy nhất dựng {@link OrderView}, cho một đơn lẫn danh sách: mỗi loại dữ liệu đọc một lần cho mọi đơn. */
    private List<OrderView> views(List<Order> list, boolean withQr, boolean withTrack, Map<UUID, CustomerView> customers) {
        if (list.isEmpty()) return new ArrayList<>();
        Read read = read(list, withQr);
        List<OrderView> result = new ArrayList<>();
        for (Order o : list) result.add(view(o, withQr, withTrack, customers.get(o.getId()), read));
        return result;
    }

    /** Dữ liệu đã đọc của các đơn: theo mã đơn, mã máy hoặc mã lượt. */
    private record Read(Map<UUID, List<OrderLeg>> legs, Map<UUID, Machine> machines,
                        Map<UUID, com.laundry.device.DeviceCommandService.Link> links, Map<UUID, Instant> faultHolds,
                        Map<UUID, List<DryerExtension>> extensions, Map<UUID, List<PaymentIntent>> intents,
                        Map<UUID, List<Payment>> payments, Map<UUID, com.laundry.issue.RefundTickets.RefundView> refunds,
                        Map<UUID, com.laundry.assisted.LaundryViews.LaundryView> laundry,
                        Map<UUID, List<FoundItemService.CustomerView>> foundItems, Map<UUID, String> voucherCodes,
                        java.util.Set<UUID> rewardable) {
    }

    private Read read(List<Order> list, boolean withQr) {
        List<UUID> ids = list.stream().map(Order::getId).toList();
        List<OrderLeg> allLegs = legs.findByOrderIdInOrderByLegNo(ids);
        Map<UUID, Machine> machineOf = new HashMap<>();
        for (Machine m : machines.findAllById(allLegs.stream().map(OrderLeg::getMachineId).distinct().toList())) machineOf.put(m.getId(), m);
        // Chỉ hai loại lượt này xem tới khoảng giữ máy: chờ lấy đồ, và chưa chạy trên máy đang ngừng.
        support.loadReservations(allLegs.stream().filter(l -> l.getStatus() == OrderLeg.Status.AWAITING_UNLOAD
                || l.notStarted() && machineOf.containsKey(l.getMachineId()) && !machineOf.get(l.getMachineId()).inService()).toList());
        List<UUID> dryers = allLegs.stream().filter(OrderViews::mayHaveExtras).map(OrderLeg::getId).toList();
        List<Payment> paid = payments.paymentsOf(ids);
        Map<UUID, Long> captured = new HashMap<>();
        for (Payment p : paid) {
            if (p.getStatus() == Payment.Status.CAPTURED) captured.merge(p.getOrderId(), p.getAmount(), Long::sum);
        }
        return new Read(byKey(allLegs, OrderLeg::getOrderId), machineOf,
                devices.links(allLegs.stream().filter(OrderLeg::notStarted).map(OrderLeg::getMachineId).distinct().toList()),
                support.faultHolds(allLegs),
                dryers.isEmpty() ? Map.of() : byKey(extensions.findByOrderLegIdInOrderByCreatedAt(dryers), DryerExtension::getOrderLegId),
                byKey(payments.intentsOf(ids), PaymentIntent::getOrderId), byKey(paid, Payment::getOrderId), refunds.views(captured),
                laundryViews.views(list.stream().filter(o -> o.getService() == Order.Service.LAUNDRY).map(Order::getId).toList(), withQr, false),
                foundItems.ofOrders(ids), vouchers.codesOf(list), vouchers.rewardable(list));
    }

    /** Gom theo khóa, giữ thứ tự đã đọc. */
    private static <T> Map<UUID, List<T>> byKey(List<T> list, java.util.function.Function<T, UUID> key) {
        Map<UUID, List<T>> result = new HashMap<>();
        for (T x : list) result.computeIfAbsent(key.apply(x), k -> new ArrayList<>()).add(x);
        return result;
    }

    private OrderView view(Order o, boolean withQr, boolean withTrack, CustomerView customer, Read read) {
        List<OrderLeg> ls = read.legs().getOrDefault(o.getId(), List.of());
        // Phiếu thu đang chờ trả: lấy phiếu cuối cùng trong danh sách.
        PaymentIntent pending = null;
        for (PaymentIntent i : read.intents().getOrDefault(o.getId(), List.of())) {
            // Phiếu đang chờ cổng tạo link (dưới vài giây) chưa trả được nên chưa hiện.
            if (i.getStatus() == PaymentIntent.Status.PENDING && i.getCheckoutUrl() != null) {
                pending = i;
            }
        }
        List<LegView> legViews = new ArrayList<>();
        for (OrderLeg l : ls) {
            Machine m = read.machines().get(l.getMachineId());
            String code = m == null ? null : m.getCode();
            Instant faultHold = read.faultHolds().get(l.getId());
            legViews.add(new LegView(l.getLegNo(), l.getMachineType(), l.getMachineId(),
                    code, m == null ? null : m.getDisplayName(), l.getPriceAmount(), l.getCycleMinutes(), l.getCapacityKg(),
                    l.getStatus(), l.getPlannedStartAt(), l.getStartDeadlineAt(), l.getActivationExpiresAt(),
                    l.getStartedAt(), l.getExpectedEndAt(), l.getFinishedAt(), l.getExtraMinutes(),
                    com.laundry.device.BoardErrors.reason(l.getInterruptionReason()), support.unloadDeadline(o, l, ls), drumCheckPending(l),
                    l.notStarted() && m != null && m.drumBlocked(),
                    l.notStarted() && com.laundry.device.DeviceCommandService.Link.down(read.links().get(l.getMachineId())),
                    extrasOf(read.extensions().getOrDefault(l.getId(), List.of())), support.nextCustomerAt(o, l, ls),
                    support.minutesAfterEnd(o, l, ls), l.skipped(),
                    l.getMachineType() == Machine.Type.DRYER && l.getStatus() == OrderLeg.Status.RUNNING
                            ? DryerExtensionService.EXTENSION_MIN_REMAINING_SECONDS : null,
                    CancellationRules.dryerNote(o, l, code), l.relocked(o.getService()),
                    faultHold, support.faultHoldNote(o, l, ls, faultHold, code)));
        }
        List<ReceiptView> receipts = new ArrayList<>();
        for (Payment p : read.payments().getOrDefault(o.getId(), List.of())) {
            receipts.add(new ReceiptView(p.getReceiptNo(), p.getMethod(), p.getAmount(), p.getStatus(),
                    p.getRejectReason(), p.getReceivedAt(), p.getSettledAt()));
        }
        return new OrderView(o.getId(), o.getCode(), withQr ? qr.orderToken(o.getId()) : null, o.getChannel(),
                o.getService(), o.getStatus(), o.getScheduledStartAt(), o.getHoldExpiresAt(), o.getCheckinOpensAt(),
                o.getCheckinDeadlineAt(), o.getTotalAmount(), o.getDepositAmount(), o.getPaidAmount(),
                o.remainingAmount(), o.getRescheduleCount(),
                o.getCancellationKind(), o.getCancelReason(), o.getCreatedAt(), o.getCompletedAt(), o.getCancelledAt(),
                legViews, IntentView.of(pending), receipts, read.laundry().get(o.getId()), withTrack ? qr.trackToken(o.getId()) : null,
                // Đơn giặt hộ cũng có thể có đồ để quên (vd. sót trong ngăn tủ sau khi nhận đồ, HT5-22).
                read.foundItems().getOrDefault(o.getId(), List.of()),
                o.getDiscountAmount(), read.voucherCodes().get(o.getId()), customer, read.refunds().get(o.getId()),
                read.rewardable().contains(o.getId()));
    }

    /** Lượt đã hết giờ lấy đồ mà nhân viên chưa xem lồng ({@link DrumCheckService}). */
    static boolean drumCheckPending(OrderLeg l) {
        return l.getDrumCheckDueAt() != null && l.getDrumCheckedAt() == null;
    }

    private static boolean mayHaveExtras(OrderLeg l) {
        return l.getMachineType() == Machine.Type.DRYER && l.getStartedAt() != null;
    }

    private static List<ExtraMinutesView> extrasOf(List<DryerExtension> extensions) {
        List<ExtraMinutesView> result = new ArrayList<>();
        for (DryerExtension e : extensions) {
            // FAILED: tiền đã thu và đã cộng vào tổng đơn, chỉ là máy không cộng được phút.
            if (e.getStatus() == DryerExtension.Status.PENDING_PAYMENT || e.getStatus() == DryerExtension.Status.EXPIRED) continue;
            result.add(new ExtraMinutesView(e.getMinutes(), e.getPriceAmount(), e.getStatus() == DryerExtension.Status.APPLIED));
        }
        return result;
    }

    public List<OrderEventLog.EventView> history(UUID orderId) {
        return events.history(orderId);
    }

    /** Diễn biến cho nhân viên / chủ: kèm tên người làm (UAT A7b). */
    public List<OrderEventLog.EventView> staffHistory(UUID orderId) {
        return events.history(orderId, true);
    }

}
