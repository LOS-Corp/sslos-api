package com.laundry.order;

import com.laundry.common.error.BusinessException;
import com.laundry.machine.DryerTimePack;
import com.laundry.machine.DryerTimePackRepository;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineDtos;
import com.laundry.security.Actor;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Kiosk tại cửa hàng (header X-Kiosk-Key). 3 nút chính (§8): Quét QR đơn · Giặt / sấy ngay · Mua thêm phút sấy.
 */
@RestController
@RequestMapping("/api/kiosk")
@RequiredArgsConstructor
@Tag(name = "Kiosk")
public class KioskController {

    private final com.laundry.payment.PaymentService payments;
    private final AvailabilityService availability;
    private final BookingService booking;
    private final CheckInService checkIn;
    private final DryerExtensionService extensions;
    private final OrderRepository orders;
    private final OrderLegRepository legs;
    private final DryerTimePackRepository packs;
    private final OrderViews views;
    private final MachineSwitchService switcher;
    private final MachineRunService runs;
    private final CheckoutService checkout;
    private final VoucherService vouchers;
    private final KioskReceiptService receipts;
    private final FoundItemService foundItems;
    private final DrumCheckService drums;
    private final com.laundry.assisted.KioskPayWatch payWatch;
    private final com.laundry.issue.RefundTickets refunds;

    /** Khách xem lồng rồi trả lời: {@code empty} true = trống, false = còn đồ của khách trước. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class DrumAnswerBody {
        @NotNull
        private final Boolean empty;

        public DrumAnswerBody(Boolean empty) {
            this.empty = empty;
        }
    }

    /** Như {@link DrumAnswerBody} cho khách đã có đơn; {@code machineId}: máy khách vừa xem. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class OrderDrumAnswerBody {
        @NotNull
        private final UUID machineId;
        @NotNull
        private final Boolean empty;

        public OrderDrumAnswerBody(UUID machineId, Boolean empty) {
            this.machineId = machineId;
            this.empty = empty;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class WalkInBody {
        @NotNull
        private final Order.Service service;
        private final UUID washerId;
        private final UUID dryerId;
        @NotBlank(message = "Nhập số điện thoại để đặt máy")
        @Size(max = 20) // như bước giặt hộ: số nước ngoài gõ 00 + tối đa 15 số trên bàn phím kiosk (UAT B8a)
        private final String phone;
        /** Các máy (có needsDrumCheck) khách vừa mở cửa xem và báo lồng trống; dùng khi tiền về. Có thể bỏ trống. */
        @Size(max = 2)
        private final List<UUID> drumsSeenEmpty;

        public WalkInBody(Order.Service service, UUID washerId, UUID dryerId, String phone, List<UUID> drumsSeenEmpty) {
            this.drumsSeenEmpty = drumsSeenEmpty;
            this.service = service;
            this.washerId = washerId;
            this.dryerId = dryerId;
            this.phone = phone;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ScanBody {
        private final String qrToken;
        private final String orderCode;
        private final String phoneLast4;

        public ScanBody(String qrToken, String orderCode, String phoneLast4) {
            this.qrToken = qrToken;
            this.orderCode = orderCode;
            this.phoneLast4 = phoneLast4;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class SwitchBody {
        @NotNull
        private final UUID machineId;

        public SwitchBody(UUID machineId) {
            this.machineId = machineId;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class GatewayBody {
        @NotNull
        private final com.laundry.payment.PaymentIntent.Gateway gateway;

        public GatewayBody(com.laundry.payment.PaymentIntent.Gateway gateway) {
            this.gateway = gateway;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ExtensionBody {
        private final int legNo;
        @NotNull
        private final UUID packId;

        public ExtensionBody(int legNo, UUID packId) {
            this.legNo = legNo;
            this.packId = packId;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class WalkInView {
        private final OrderViews.OrderView order;
        private final OrderViews.IntentView payment;

        public WalkInView(OrderViews.OrderView order, OrderViews.IntentView payment) {
            this.order = order;
            this.payment = payment;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ScanView {
        private final CheckInService.Outcome outcome;
        private final String message;
        private final String machineCode;
        private final Instant until;
        private final OrderViews.OrderView order;
        private final OrderViews.IntentView payment;
        private final List<CheckInService.Alternative> alternatives;

        public ScanView(CheckInService.Outcome outcome, String message, String machineCode, Instant until, OrderViews.OrderView order, OrderViews.IntentView payment, List<CheckInService.Alternative> alternatives) {
            this.outcome = outcome;
            this.message = message;
            this.machineCode = machineCode;
            this.until = until;
            this.order = order;
            this.payment = payment;
            this.alternatives = alternatives;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class LookupView {
        private final OrderViews.OrderView order;
        private final List<MachineDtos.PackView> dryerPacks;
        private final Integer runningDryerLegNo;

        public LookupView(OrderViews.OrderView order, List<MachineDtos.PackView> dryerPacks, Integer runningDryerLegNo) {
            this.order = order;
            this.dryerPacks = dryerPacks;
            this.runningDryerLegNo = runningDryerLegNo;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ExtensionView {
        private final UUID extensionId;
        private final int minutes;
        private final long price;
        private final OrderViews.IntentView payment;

        public ExtensionView(UUID extensionId, int minutes, long price, OrderViews.IntentView payment) {
            this.extensionId = extensionId;
            this.minutes = minutes;
            this.price = price;
            this.payment = payment;
        }
    }

    /** Hai ô khách tick trên màn check-out. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class CheckoutBody {
        private final boolean itemsTaken;
        private final boolean drumClean;

        public CheckoutBody(boolean itemsTaken, boolean drumClean) {
            this.itemsTaken = itemsTaken;
            this.drumClean = drumClean;
        }
    }

    /**
     * Kết quả check-out: {@code voucher} là mã giảm giá khách vừa nhận (null nếu không có; {@code noRewardReason} nói vì
     * sao, null khi chương trình đang tắt).
     */
    /** {@code printed}: mã này đã in trên hoá đơn của khách, vừa được kích hoạt. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class CheckoutView {
        private final OrderViews.OrderView order;
        private final VoucherService.VoucherView voucher;
        private final String noRewardReason;
        private final boolean printed;

        public CheckoutView(OrderViews.OrderView order, VoucherService.VoucherView voucher, String noRewardReason, boolean printed) {
            this.order = order;
            this.voucher = voucher;
            this.noRewardReason = noRewardReason;
            this.printed = printed;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class LegSwitchBody {
        @NotNull
        private final UUID machineId;
        @NotNull
        private final MachineSwitch.Reason reason;

        public LegSwitchBody(UUID machineId, MachineSwitch.Reason reason) {
            this.machineId = machineId;
            this.reason = reason;
        }
    }

    /** Kết quả đổi máy ở kiosk: {@code payment} có khi phải trả phần chênh (đổi sang máy lớn hơn) qua QR. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class LegSwitchView {
        private final OrderViews.OrderView order;
        private final MachineSwitch.Status status;
        private final long priceDiff;
        private final OrderViews.IntentView payment;

        public LegSwitchView(OrderViews.OrderView order, MachineSwitch.Status status, long priceDiff, OrderViews.IntentView payment) {
            this.order = order;
            this.status = status;
            this.priceDiff = priceDiff;
            this.payment = payment;
        }
    }

    @GetMapping("/orders/{id}/legs/{legNo}/switch-options")
    @Operation(summary = "Khách đổi máy ở kiosk: máy đổi sang được (BROKEN: cùng giá hoặc rẻ hơn; UPSIZE: lớn hơn)")
    public List<MachineSwitchService.Option> legSwitchOptions(@PathVariable UUID id, @PathVariable int legNo,
                                                              @RequestParam MachineSwitch.Reason reason) {
        return switcher.options(id, legNo, reason, new MachineSwitchService.Requester(null, Actor.kiosk().getId()));
    }

    @PostMapping("/orders/{id}/legs/{legNo}/switch")
    @Operation(summary = "Khách đổi máy ở kiosk: máy hư đổi miễn phí; máy lớn hơn trả phần chênh qua QR rồi mới chuyển")
    public LegSwitchView switchLeg(@PathVariable UUID id, @PathVariable int legNo,
                                   @Valid @RequestBody LegSwitchBody body) {
        MachineSwitchService.Result r = switcher.change(id, legNo, body.getMachineId(), body.getReason(), false,
                new MachineSwitchService.Requester(null, Actor.kiosk().getId()));
        return new LegSwitchView(views.kiosk(r.getOrder()), r.getChange().getStatus(), r.getChange().getPriceDiff(),
                OrderViews.IntentView.of(r.getIntent()));
    }

    @PostMapping("/orders/{id}/legs/{legNo}/cancel")
    @Operation(summary = "Lượt bị gián đoạn do máy hỏng: khách bỏ lượt đó ở kiosk (không hoàn tiền)")
    public OrderViews.OrderView cancelInterruptedLeg(@PathVariable UUID id, @PathVariable int legNo) {
        return views.kiosk(switcher.cancelInterrupted(id, legNo, new MachineSwitchService.Requester(null, Actor.kiosk().getId())));
    }

    @PostMapping("/orders/{id}/legs/{legNo}/skip")
    @Operation(summary = "Giặt + sấy: khách không sấy nữa khi máy giặt đã chạy, máy sấy chưa chạy; nhả máy sấy ngay, không hoàn tiền."
            + " Đã check-out máy giặt thì đơn hoàn tất và trả luôn mã giảm giá")
    public CheckoutView skipDryer(@PathVariable UUID id, @PathVariable int legNo) {
        return checkoutView(checkout.skipDryer(id, legNo, new MachineSwitchService.Requester(null, Actor.kiosk().getId())));
    }

    @PostMapping("/machines/{id}/drum-check")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Khách xem lồng máy vừa chọn, trước khi trả tiền (máy có needsDrumCheck): còn đồ thì khóa máy chờ nhân"
            + " viên; trống thì chỉ kiểm máy còn chọn được, câu trả lời gửi kèm drumsSeenEmpty của /walk-in")
    public void drumCheck(@PathVariable UUID id, @Valid @RequestBody DrumAnswerBody body) {
        drums.checkedAtKiosk(id, body.getEmpty());
    }

    @PostMapping("/orders/{id}/drum-check")
    @Operation(summary = "Khách có đơn xem lồng (kết quả quét DRUM_CHECK, hoặc máy vừa mở): trống thì mở máy, còn đồ thì khóa"
            + " máy và đổi máy miễn phí, hết máy thì giữ đơn (DRUM_WAIT)")
    public ScanView orderDrumCheck(@PathVariable UUID id, @Valid @RequestBody OrderDrumAnswerBody body) {
        return view(checkIn.drumChecked(Actor.kiosk().getId(), id, body.getMachineId(), body.getEmpty()));
    }

    @GetMapping("/machines")
    @Operation(summary = "Máy cho đặt ngay: rảnh ngay hoặc rảnh lúc HH:MM (chờ tối đa 30 phút)")
    public List<AvailabilityService.Option> machines(@RequestParam Order.Service service,
                                                     @RequestParam(required = false) UUID washerId) {
        return availability.walkIn(service, washerId);
    }

    @PostMapping("/walk-in")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Đặt ngay: giữ máy 5 phút, trả 100% qua QR payOS. Tiền về thì kích hoạt máy (rảnh ngay)")
    public WalkInView walkIn(@Valid @RequestBody WalkInBody body) {
        BookingService.WalkIn w = booking.createWalkIn(Actor.kiosk().getId(), body.getService(), body.getWasherId(),
                body.getDryerId(), body.getPhone(), body.getDrumsSeenEmpty() == null ? List.of() : body.getDrumsSeenEmpty());
        return new WalkInView(views.view(w.getOrder(), true), OrderViews.IntentView.of(w.getIntent()));
    }

    /** Tài khoản nhận tiền hoàn, cùng quy tắc với lệnh rút ví. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class RefundAccountBody {
        @NotBlank(message = "Chọn ngân hàng")
        @Size(max = 10)
        private final String bankBin;
        @Size(max = 120)
        private final String bankName;
        @NotBlank(message = "Nhập số tài khoản")
        @Size(max = 30)
        private final String accountNumber;
        @NotBlank(message = "Nhập tên chủ tài khoản")
        @Size(max = 120)
        private final String accountName;

        public RefundAccountBody(String bankBin, String bankName, String accountNumber, String accountName) {
            this.bankBin = bankBin;
            this.bankName = bankName;
            this.accountNumber = accountNumber;
            this.accountName = accountName;
        }
    }

    @PutMapping("/orders/{id}/refund-account")
    @Operation(summary = "Khách không có tài khoản điền / sửa tài khoản nhận tiền cho yêu cầu hoàn tiền hệ thống tự tạo, tới khi"
            + " cửa hàng ghi khoản hoàn")
    public OrderViews.OrderView refundAccount(@PathVariable UUID id, @Valid @RequestBody RefundAccountBody body) {
        refunds.savePayout(id, body.getBankBin(), body.getBankName(), body.getAccountNumber(), body.getAccountName());
        return views.kiosk(find(id));
    }

    @GetMapping("/orders/{id}")
    @Operation(summary = "Kiosk hỏi lại trạng thái (sau khi hiện QR thanh toán / kích hoạt)")
    public OrderViews.OrderView get(@PathVariable UUID id) {
        Order o = find(id);
        if (o.getService() == Order.Service.LAUNDRY) payWatch.waiting(id);
        return views.kiosk(o);
    }

    @PostMapping("/orders/{id}/cancel")
    @Operation(summary = "Hủy đơn đặt ngay khi máy chưa chạy; tiền đã trả không hoàn tự động")
    public OrderViews.OrderView cancel(@PathVariable UUID id) {
        return views.kiosk(booking.cancelAtKiosk(id));
    }

    @PostMapping("/payments/{intentId}/gateway")
    @Operation(summary = "Khách đổi cổng thanh toán (payOS / SePay) của phiếu đang hiện trên kiosk")
    public OrderViews.IntentView switchGateway(@PathVariable UUID intentId, @Valid @RequestBody GatewayBody body) {
        return OrderViews.IntentView.of(payments.switchGateway(intentId, body.getGateway()));
    }

    @PostMapping("/payments/{intentId}/renew")
    @Operation(summary = "Tạo lại link thanh toán cùng cổng sau khi khách bấm Huỷ trên trang SePay / payOS (UAT B8c)")
    public OrderViews.IntentView renewPayment(@PathVariable UUID intentId) {
        return OrderViews.IntentView.of(payments.renewLink(intentId));
    }

    @PostMapping("/scan")
    @Operation(summary = "Quét QR đơn / biên nhận (hoặc mã đơn + 4 số cuối SĐT): check-in, thu phần còn lại, kích hoạt máy")
    public ScanView scan(@RequestBody ScanBody body) {
        return view(checkIn.scan(Actor.kiosk().getId(), body.getQrToken(), body.getOrderCode(), body.getPhoneLast4()));
    }

    /** Kết quả mở ngăn lấy đồ bỏ quên; {@code opened} false thì mời khách gặp nhân viên. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class FoundItemOpenView {
        private final boolean opened;
        private final String compartment;
        private final String message;

        public FoundItemOpenView(boolean opened, String compartment, String message) {
            this.opened = opened;
            this.compartment = compartment;
            this.message = message;
        }
    }

    @PostMapping("/found-items/open")
    @Operation(summary = "Khách mở ngăn tủ giữ đồ bỏ quên (QR đơn, hoặc mã đơn + 4 số cuối SĐT). Gọi lại để mở lại")
    public FoundItemOpenView openFoundItem(@RequestBody ScanBody body) {
        Order o = checkIn.find(Actor.kiosk().getId(), body.getQrToken(), body.getOrderCode(), body.getPhoneLast4());
        FoundItemService.CustomerOpen r = foundItems.openForCustomer(Actor.kiosk().getId(), o.getId());
        return new FoundItemOpenView(r.isOpened(), r.getCompartment(), r.getMessage());
    }

    @PostMapping("/found-items/confirm")
    @Operation(summary = "Khách bấm \"Đã lấy hết đồ\": món đã trả, ngăn tủ nhả cho người khác. Trả đơn với đồ còn giữ ở kệ (nếu có)")
    public OrderViews.OrderView confirmFoundItem(@RequestBody ScanBody body) {
        Order o = checkIn.find(Actor.kiosk().getId(), body.getQrToken(), body.getOrderCode(), body.getPhoneLast4());
        foundItems.confirmTaken(o.getId());
        return views.kiosk(o);
    }

    @PostMapping("/orders/{id}/switch-machine")
    @Operation(summary = "Máy của lượt còn bận: chuyển sang máy cùng loại, cùng giá đang rảnh rồi kích hoạt")
    public ScanView switchMachine(@PathVariable UUID id, @Valid @RequestBody SwitchBody body) {
        return view(checkIn.switchMachine(Actor.kiosk().getId(), id, body.getMachineId()));
    }

    @PostMapping("/orders/{id}/unloaded")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Khách bấm \"Đã lấy hết đồ\": kết thúc phần lấy đồ sớm, máy nhường ngay cho khách sau")
    public void unloaded(@PathVariable UUID id) {
        runs.unloadedByCustomer(id);
    }

    @PostMapping("/orders/{id}/checkout")
    @Operation(summary = "Check-out: khách xác nhận đã lấy hết đồ, lồng máy đã sạch; máy nhường ngay cho khách sau và khách"
            + " nhận mã giảm giá cho lần sau")
    public CheckoutView checkout(@PathVariable UUID id, @RequestBody CheckoutBody body) {
        return checkoutView(checkout.checkout(id, body.isItemsTaken(), body.isDrumClean()));
    }

    private CheckoutView checkoutView(CheckoutService.Result r) {
        return new CheckoutView(views.kiosk(r.getOrder()), r.getVoucher() == null ? null : vouchers.viewOf(r.getVoucher()),
                r.getNoRewardReason(), r.isPrinted());
    }

    @PostMapping("/orders/{id}/receipt")
    @Operation(summary = "Hoá đơn in sau khi trả xong / check-in: thông tin đơn, QR vé, mã giảm giá chờ check-out (in lại vẫn"
            + " cùng mã)")
    public KioskReceiptService.KioskReceipt receipt(@PathVariable UUID id) {
        return receipts.receipt(id);
    }

    @PostMapping("/orders/{id}/voucher")
    @Operation(summary = "Nhập mã giảm giá cho đơn đặt ngay đang chờ trả: trả về mã QR thanh toán mới theo số tiền sau giảm")
    public WalkInView applyVoucher(@PathVariable UUID id, @Valid @RequestBody VoucherService.CodeBody body) {
        VoucherService.KioskPayment r = vouchers.applyAtKiosk(id, body.getCode());
        return new WalkInView(views.view(r.getOrder(), true), OrderViews.IntentView.of(r.getIntent()));
    }

    @DeleteMapping("/orders/{id}/voucher")
    @Operation(summary = "Bỏ mã giảm giá khỏi đơn đặt ngay đang chờ trả: trả về mã QR thanh toán mới theo giá gốc")
    public WalkInView removeVoucher(@PathVariable UUID id) {
        VoucherService.KioskPayment r = vouchers.removeAtKiosk(id);
        return new WalkInView(views.view(r.getOrder(), true), OrderViews.IntentView.of(r.getIntent()));
    }

    @PostMapping("/lookup")
    @Operation(summary = "Quét QR để mua thêm phút sấy: trả đơn và các gói của máy sấy đang chạy")
    public LookupView lookup(@RequestBody ScanBody body) {
        Order o = checkIn.find(Actor.kiosk().getId(), body.getQrToken(), body.getOrderCode(), body.getPhoneLast4());
        // Máy sấy đang chạy đầu tiên của đơn (nếu có).
        OrderLeg dryer = null;
        for (OrderLeg l : legs.findByOrderIdOrderByLegNo(o.getId())) {
            if (l.getMachineType() == Machine.Type.DRYER && l.getStatus() == OrderLeg.Status.RUNNING) {
                dryer = l;
                break;
            }
        }
        List<MachineDtos.PackView> list;
        Integer runningDryerLegNo;
        if (dryer == null) {
            list = List.of();
            runningDryerLegNo = null;
        } else {
            list = new ArrayList<>();
            for (DryerTimePack p : packs.findByMachineIdAndActiveTrueOrderByMinutesAsc(dryer.getMachineId())) {
                list.add(new MachineDtos.PackView(p.getId(), p.getMinutes(), p.getPriceVnd(), p.isActive()));
            }
            runningDryerLegNo = dryer.getLegNo();
        }
        return new LookupView(views.kiosk(o), list, runningDryerLegNo);
    }

    @PostMapping("/orders/{id}/extensions")
    public ExtensionView extend(@PathVariable UUID id, @Valid @RequestBody ExtensionBody body) {
        DryerExtensionService.Purchase p = extensions.purchase(id, body.getLegNo() == 0 ? 1 : body.getLegNo(), body.getPackId(),
                false, null);
        return new ExtensionView(p.getExtension().getId(), p.getExtension().getMinutes(), p.getExtension().getPriceAmount(),
                OrderViews.IntentView.of(p.getIntent()));
    }

    private Order find(UUID id) {
        Optional<Order> found = orders.findById(id);
        if (!found.isPresent()) {
            throw BusinessException.notFound("đơn");
        }
        return found.get();
    }

    private ScanView view(CheckInService.Result r) {
        return new ScanView(r.getOutcome(), r.getMessage(), r.getMachineCode(), r.getUntil(), views.kiosk(r.getOrder()),
                OrderViews.IntentView.of(r.getPayment()), r.getAlternatives());
    }
}
