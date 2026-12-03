package com.laundry.order;

import com.laundry.common.error.BusinessException;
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
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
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

    public record WalkInBody(@NotNull Order.Service service, UUID washerId, UUID dryerId,
                             @NotBlank(message = "Nhập số điện thoại để đặt máy") @Size(max = 16) String phone) {
    }

    public record ScanBody(String qrToken, String orderCode, String phoneLast4) {
    }

    public record SwitchBody(@NotNull UUID machineId) {
    }

    public record GatewayBody(@NotNull com.laundry.payment.PaymentIntent.Gateway gateway) {
    }

    public record ExtensionBody(int legNo, @NotNull UUID packId) {
    }

    public record WalkInView(OrderViews.OrderView order, OrderViews.IntentView payment) {
    }

    public record ScanView(CheckInService.Outcome outcome, String message, String machineCode, Instant until,
                           OrderViews.OrderView order, OrderViews.IntentView payment,
                           List<CheckInService.Alternative> alternatives) {
    }

    public record LookupView(OrderViews.OrderView order, List<MachineDtos.PackView> dryerPacks, Integer runningDryerLegNo) {
    }

    public record ExtensionView(UUID extensionId, int minutes, long price, OrderViews.IntentView payment) {
    }

    /** Hai ô khách tick trên màn check-out. */
    public record CheckoutBody(boolean itemsTaken, boolean drumClean) {
    }

    /**
     * Kết quả check-out: {@code voucher} là mã giảm giá khách vừa nhận (null nếu không có; {@code noRewardReason} nói vì
     * sao, null khi chương trình đang tắt).
     */
    /** {@code printed}: mã này đã in trên hoá đơn của khách, vừa được kích hoạt. */
    public record CheckoutView(OrderViews.OrderView order, VoucherService.VoucherView voucher, String noRewardReason,
                               boolean printed) {
    }

    public record LegSwitchBody(@NotNull UUID machineId, @NotNull MachineSwitch.Reason reason) {
    }

    /** Kết quả đổi máy ở kiosk: {@code payment} có khi phải trả phần chênh (đổi sang máy lớn hơn) qua QR. */
    public record LegSwitchView(OrderViews.OrderView order, MachineSwitch.Status status, long priceDiff,
                                OrderViews.IntentView payment) {
    }

    @GetMapping("/orders/{id}/legs/{legNo}/switch-options")
    @Operation(summary = "Khách đổi máy ở kiosk: máy đổi sang được (BROKEN: cùng giá hoặc rẻ hơn; UPSIZE: lớn hơn)")
    public List<MachineSwitchService.Option> legSwitchOptions(@PathVariable UUID id, @PathVariable int legNo,
                                                              @RequestParam MachineSwitch.Reason reason) {
        return switcher.options(id, legNo, reason, new MachineSwitchService.Requester(null, Actor.kiosk().id()));
    }

    @PostMapping("/orders/{id}/legs/{legNo}/switch")
    @Operation(summary = "Khách đổi máy ở kiosk: máy hư đổi miễn phí; máy lớn hơn trả phần chênh qua QR rồi mới chuyển")
    public LegSwitchView switchLeg(@PathVariable UUID id, @PathVariable int legNo,
                                   @Valid @RequestBody LegSwitchBody body) {
        MachineSwitchService.Result r = switcher.change(id, legNo, body.machineId(), body.reason(), false,
                new MachineSwitchService.Requester(null, Actor.kiosk().id()));
        return new LegSwitchView(views.kiosk(r.order()), r.change().getStatus(), r.change().getPriceDiff(),
                OrderViews.IntentView.of(r.intent()));
    }

    @PostMapping("/orders/{id}/legs/{legNo}/refund")
    @Operation(summary = "Lượt bị gián đoạn do máy hỏng: khách chọn hoàn 100% giá lượt đó ở kiosk")
    public OrderViews.OrderView refundInterruptedLeg(@PathVariable UUID id, @PathVariable int legNo) {
        return views.kiosk(switcher.refundInterrupted(id, legNo, new MachineSwitchService.Requester(null, Actor.kiosk().id())));
    }

    @GetMapping("/machines")
    @Operation(summary = "Máy cho đặt ngay: rảnh ngay hoặc rảnh lúc HH:MM (chờ tối đa 30 phút)")
    public List<AvailabilityService.Option> machines(@RequestParam Order.Service service) {
        return availability.walkIn(service);
    }

    @PostMapping("/walk-in")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Đặt ngay: giữ máy 5 phút, trả 100% qua QR payOS. Tiền về thì kích hoạt máy (rảnh ngay)")
    public WalkInView walkIn(@Valid @RequestBody WalkInBody body) {
        BookingService.WalkIn w = booking.createWalkIn(Actor.kiosk().id(), body.service(), body.washerId(),
                body.dryerId(), body.phone());
        return new WalkInView(views.view(w.order(), true), OrderViews.IntentView.of(w.intent()));
    }

    @GetMapping("/orders/{id}")
    @Operation(summary = "Kiosk hỏi lại trạng thái (sau khi hiện QR thanh toán / kích hoạt)")
    public OrderViews.OrderView get(@PathVariable UUID id) {
        return views.kiosk(find(id));
    }

    @PostMapping("/orders/{id}/cancel")
    @Operation(summary = "Hủy đơn đặt ngay: chưa trả miễn phí; đã trả mà máy chưa chạy hoàn 100%")
    public OrderViews.OrderView cancel(@PathVariable UUID id) {
        return views.kiosk(booking.cancelAtKiosk(id));
    }

    @PostMapping("/payments/{intentId}/gateway")
    @Operation(summary = "Khách đổi cổng thanh toán (payOS / SePay) của phiếu đang hiện trên kiosk")
    public OrderViews.IntentView switchGateway(@PathVariable UUID intentId, @Valid @RequestBody GatewayBody body) {
        return OrderViews.IntentView.of(payments.switchGateway(intentId, body.gateway()));
    }

    @PostMapping("/scan")
    @Operation(summary = "Quét QR đơn / biên nhận (hoặc mã đơn + 4 số cuối SĐT): check-in, thu phần còn lại, kích hoạt máy")
    public ScanView scan(@RequestBody ScanBody body) {
        return view(checkIn.scan(Actor.kiosk().id(), body.qrToken(), body.orderCode(), body.phoneLast4()));
    }

    @PostMapping("/orders/{id}/switch-machine")
    @Operation(summary = "Đến sớm mà máy bận: chuyển sang máy cùng loại, cùng giá đang rảnh rồi kích hoạt")
    public ScanView switchMachine(@PathVariable UUID id, @Valid @RequestBody SwitchBody body) {
        return view(checkIn.switchMachine(Actor.kiosk().id(), id, body.machineId()));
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
        CheckoutService.Result r = checkout.checkout(id, body.itemsTaken(), body.drumClean());
        return new CheckoutView(views.kiosk(r.order()), r.voucher() == null ? null : vouchers.viewOf(r.voucher()),
                r.noRewardReason(), r.printed());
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
        VoucherService.KioskPayment r = vouchers.applyAtKiosk(id, body.code());
        return new WalkInView(views.view(r.order(), true), OrderViews.IntentView.of(r.intent()));
    }

    @DeleteMapping("/orders/{id}/voucher")
    @Operation(summary = "Bỏ mã giảm giá khỏi đơn đặt ngay đang chờ trả: trả về mã QR thanh toán mới theo giá gốc")
    public WalkInView removeVoucher(@PathVariable UUID id) {
        VoucherService.KioskPayment r = vouchers.removeAtKiosk(id);
        return new WalkInView(views.view(r.order(), true), OrderViews.IntentView.of(r.intent()));
    }

    @PostMapping("/lookup")
    @Operation(summary = "Quét QR để mua thêm phút sấy: trả đơn và các gói của máy sấy đang chạy")
    public LookupView lookup(@RequestBody ScanBody body) {
        Order o = checkIn.find(body.qrToken(), body.orderCode(), body.phoneLast4());
        OrderLeg dryer = legs.findByOrderIdOrderByLegNo(o.getId()).stream()
                .filter(l -> l.getMachineType() == Machine.Type.DRYER && l.getStatus() == OrderLeg.Status.RUNNING)
                .findFirst().orElse(null);
        List<MachineDtos.PackView> list = dryer == null ? List.of()
                : packs.findByMachineIdAndActiveTrueOrderByMinutesAsc(dryer.getMachineId()).stream()
                .map(p -> new MachineDtos.PackView(p.getId(), p.getMinutes(), p.getPriceVnd(), p.isActive())).toList();
        return new LookupView(views.kiosk(o), list, dryer == null ? null : dryer.getLegNo());
    }

    @PostMapping("/orders/{id}/extensions")
    public ExtensionView extend(@PathVariable UUID id, @Valid @RequestBody ExtensionBody body) {
        DryerExtensionService.Purchase p = extensions.purchase(id, body.legNo() == 0 ? 1 : body.legNo(), body.packId(),
                false, null);
        return new ExtensionView(p.extension().getId(), p.extension().getMinutes(), p.extension().getPriceAmount(),
                OrderViews.IntentView.of(p.intent()));
    }

    private Order find(UUID id) {
        return orders.findById(id).orElseThrow(() -> BusinessException.notFound("đơn"));
    }

    private ScanView view(CheckInService.Result r) {
        return new ScanView(r.outcome(), r.message(), r.machineCode(), r.until(), views.kiosk(r.order()),
                OrderViews.IntentView.of(r.payment()), r.alternatives());
    }
}
