package com.laundry.order;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.laundry.common.PageResponse;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.security.Actor;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.data.domain.Limit;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

public final class OrderControllers {

    private OrderControllers() {
    }

    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Công khai · Lịch trống")
    public static class AvailabilityController {
        private final AvailabilityService availability;

        @GetMapping("/api/public/availability")
        @Operation(summary = "Máy còn đặt được cho giờ bắt đầu T, bỏ trống = ngay bây giờ (đã tính khoảng giữ máy, giờ mở cửa, hạn mức 70%)")
        public AvailabilityService.AdvanceResult advance(@RequestParam Order.Service service,
                                                         @RequestParam(required = false) Instant start,
                                                         @RequestParam(required = false) UUID washerId) {
            return availability.advance(service, start, washerId, null);
        }

        @GetMapping("/api/public/availability/day")
        @Operation(summary = "Mọi máy của dịch vụ và giờ đặt được trong một ngày (giờ cửa hàng): đặt ngay, hoặc các giờ xếp "
                + "khít nhau theo giờ trống thật")
        public List<AvailabilityService.MachineDay> day(@RequestParam Order.Service service, @RequestParam LocalDate date) {
            return availability.daySchedule(service, date);
        }

        @GetMapping("/api/public/machines/{id}/timeline")
        @Operation(summary = "Giờ đặt được của một máy trong một ngày (giờ cửa hàng), hoặc vì sao không đặt được. Không có "
                + "thông tin của khách khác")
        public AvailabilityService.MachineDay machineTimeline(@PathVariable UUID id, @RequestParam LocalDate date) {
            return availability.machineDay(id, date);
        }
    }

    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Khách · Đơn đặt trước")
    public static class CustomerOrderController {
        /** Trần an toàn của danh sách đơn còn mở; khách thật chỉ có vài đơn. */
        private static final int MAX_OPEN = 100;

        private final com.laundry.payment.PaymentService payments;
        private final BookingService booking;
        private final AvailabilityService availability;
        private final OrderLegRepository legs;
        private final DryerExtensionService extensions;
        private final MachineSwitchService switcher;
        private final CheckoutService checkout;
        private final VoucherService vouchers;
        private final OrderRepository orders;
        private final OrderViews views;
        private final MachineRunService runs;
        private final FoundItemService foundItems;

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class CreateBody {
            @NotNull
            private final Order.Service service;
            /** Bỏ trống = đặt ngay: máy chủ lấy phút hiện tại. */
            private final Instant startAt;
            private final UUID washerId;
            private final UUID dryerId;
            /**
             * Tổng tiền khách đang thấy khi bấm giữ máy (UAT CUP-02). Khác tổng tính lúc giữ → PRICE_CHANGED (409),
             * không tạo đơn. Null (mobile, kiosk, bản web cũ) = không kiểm.
             */
            private final Long expectedTotalVnd;

            /** Jackson đọc JSON qua constructor này. */
            @JsonCreator
            public CreateBody(Order.Service service, Instant startAt, UUID washerId, UUID dryerId, Long expectedTotalVnd) {
                this.service = service;
                this.startAt = startAt;
                this.washerId = washerId;
                this.dryerId = dryerId;
                this.expectedTotalVnd = expectedTotalVnd;
            }

            public CreateBody(Order.Service service, Instant startAt, UUID washerId, UUID dryerId) {
                this(service, startAt, washerId, dryerId, null);
            }
        }

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class PayBody {
            @NotNull
            private final BookingService.PayOption option;
            private final boolean useWallet;

            public PayBody(BookingService.PayOption option, boolean useWallet) {
                this.option = option;
                this.useWallet = useWallet;
            }
        }

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class RescheduleBody {
            /** Bỏ trống = đổi sang ngay bây giờ. */
            private final Instant startAt;
            private final UUID washerId;
            private final UUID dryerId;

            public RescheduleBody(Instant startAt, UUID washerId, UUID dryerId) {
                this.startAt = startAt;
                this.washerId = washerId;
                this.dryerId = dryerId;
            }
        }

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class ExtensionBody {
            private final int legNo;
            @NotNull
            private final UUID packId;
            private final boolean useWallet;

            public ExtensionBody(int legNo, UUID packId, boolean useWallet) {
                this.legNo = legNo;
                this.packId = packId;
                this.useWallet = useWallet;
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

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class SwitchBody {
            @NotNull
            private final UUID machineId;
            @NotNull
            private final MachineSwitch.Reason reason;
            private final boolean useWallet;

            public SwitchBody(UUID machineId, MachineSwitch.Reason reason, boolean useWallet) {
                this.machineId = machineId;
                this.reason = reason;
                this.useWallet = useWallet;
            }
        }

        /** Kết quả đổi máy: {@code payment} có khi phải trả phần chênh (đổi sang máy lớn hơn). */
        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class SwitchView {
            private final OrderViews.OrderView order;
            private final MachineSwitch.Status status;
            private final long priceDiff;
            private final OrderViews.IntentView payment;

            public SwitchView(OrderViews.OrderView order, MachineSwitch.Status status, long priceDiff, OrderViews.IntentView payment) {
                this.order = order;
                this.status = status;
                this.priceDiff = priceDiff;
                this.payment = payment;
            }
        }

        @PostMapping("/api/orders")
        @ResponseStatus(HttpStatus.CREATED)
        @Operation(summary = "Đặt trước: giữ chỗ 5 phút để thanh toán (tối thiểu tiền giữ chỗ 20%, hoặc 100%)")
        public OrderViews.OrderView create(@Valid @RequestBody CreateBody body) {
            Order o = booking.createAdvance(Actor.userId(), body.getService(), body.getStartAt(), body.getWasherId(),
                    body.getDryerId(), body.getExpectedTotalVnd());
            return views.view(o, true);
        }

        @GetMapping("/api/orders")
        public PageResponse<OrderViews.OrderView> mine(@RequestParam(defaultValue = "0") int page,
                                                       @RequestParam(defaultValue = "20") int size) {
            Page<Order> found = orders.findByCustomerIdOrderByCreatedAtDesc(Actor.userId(),
                    PageRequest.of(page, Math.min(size, 50)));
            Function<Order, OrderViews.OrderView> toView = new Function<Order, OrderViews.OrderView>() {
                @Override
                public OrderViews.OrderView apply(Order o) {
                    return views.view(o, true);
                }
            };
            return PageResponse.of(found, toView);
        }

        @GetMapping("/api/orders/open")
        @Operation(summary = "Mọi đơn khách còn việc, không chia trang: chờ trả tiền, đã đặt, đang làm, chờ kiểm lồng, còn đồ cửa hàng giữ")
        public List<OrderViews.OrderView> stillOpen() {
            List<OrderViews.OrderView> result = new ArrayList<>();
            for (Order o : orders.stillOpen(Actor.userId(), List.of(Order.Status.HOLD, Order.Status.CONFIRMED,
                    Order.Status.IN_PROGRESS), Limit.of(MAX_OPEN))) {
                result.add(views.view(o, true));
            }
            return result;
        }

        @GetMapping("/api/orders/booking-terms")
        @Operation(summary = "Tỷ lệ giữ chỗ áp dụng cho khách này, mức làm tròn và mức thu tối thiểu")
        public BookingService.BookingTerms bookingTerms() {
            return booking.terms(Actor.userId());
        }

        @GetMapping("/api/orders/{id}")
        public OrderViews.OrderView get(@PathVariable UUID id) {
            return views.view(owned(id), true);
        }

        @PostMapping("/api/orders/{id}/payments")
        @Operation(summary = "Tạo phiếu thu: DEPOSIT / FULL lúc giữ chỗ, BALANCE trả nốt trước check-in. Ví trừ trước")
        public OrderViews.IntentView pay(@PathVariable UUID id, @Valid @RequestBody PayBody body) {
            return OrderViews.IntentView.of(booking.pay(Actor.userId(), id, body.getOption(), body.isUseWallet()));
        }

        @PostMapping("/api/orders/{id}/payments/{intentId}/gateway")
        @Operation(summary = "Đổi cổng thanh toán (payOS / SePay) của phiếu đang chờ trả")
        public OrderViews.IntentView switchGateway(@PathVariable UUID id, @PathVariable UUID intentId,
                                                   @Valid @RequestBody GatewayBody body) {
            Order o = owned(id);
            if (!o.getId().equals(payments.intent(intentId).getOrderId())) {
                throw BusinessException.notFound("phiếu thu");
            }
            return OrderViews.IntentView.of(payments.switchGateway(intentId, body.getGateway()));
        }

        @PostMapping("/api/orders/{id}/cancel")
        @Operation(summary = "Hủy đơn khi máy chưa chạy; tiền đã trả không hoàn tự động")
        public OrderViews.OrderView cancel(@PathVariable UUID id) {
            return views.view(booking.cancelByCustomer(Actor.userId(), id), true);
        }

        @GetMapping("/api/orders/{id}/reschedule-options")
        @Operation(summary = "Đổi giờ: giờ đặt được trong một ngày của chính máy trong đơn (giặt + sấy: giờ của máy giặt); priceDiffers = giờ có giá khác giá đã chốt, đổi sang sẽ bị từ chối")
        public AvailabilityService.MachineDay rescheduleOptions(@PathVariable UUID id, @RequestParam LocalDate date) {
            Order o = owned(id);
            if (o.getService() == Order.Service.LAUNDRY) throw new BusinessException(ErrorCode.RESCHEDULE_NOT_ALLOWED);
            List<OrderLeg> ls = legs.findByOrderIdOrderByLegNo(o.getId());
            UUID washer = firstMachineOfType(ls, com.laundry.machine.Machine.Type.WASHER);
            UUID dryer = firstMachineOfType(ls, com.laundry.machine.Machine.Type.DRYER);
            return booking.markPriceChanges(o, ls,
                    availability.rescheduleDay(o.getService(), date, washer != null ? washer : dryer, dryer, o.getId()));
        }

        @PostMapping("/api/orders/{id}/reschedule")
        @Operation(summary = "Đổi giờ miễn phí 1 lần, trước T−60', máy cùng giá")
        public OrderViews.OrderView reschedule(@PathVariable UUID id, @Valid @RequestBody RescheduleBody body) {
            return views.view(booking.reschedule(Actor.userId(), id, body.getStartAt(), body.getWasherId(), body.getDryerId()), true);
        }

        @PostMapping("/api/orders/{id}/extensions")
        @Operation(summary = "Mua thêm phút sấy khi máy sấy đang chạy")
        public ExtensionView extend(@PathVariable UUID id, @Valid @RequestBody ExtensionBody body) {
            DryerExtensionService.Purchase p = extensions.purchase(id, body.getLegNo() == 0 ? 1 : body.getLegNo(),
                    body.getPackId(), body.isUseWallet(), Actor.userId());
            return new ExtensionView(p.getExtension().getId(), p.getExtension().getMinutes(), p.getExtension().getPriceAmount(),
                    OrderViews.IntentView.of(p.getIntent()));
        }

        @GetMapping("/api/orders/{id}/legs/{legNo}/switch-options")
        @Operation(summary = "Máy đổi sang được cho lượt chưa chạy: BROKEN (máy hư, cùng giá hoặc rẻ hơn) / UPSIZE (máy lớn hơn)")
        public List<MachineSwitchService.Option> switchOptions(@PathVariable UUID id, @PathVariable int legNo,
                                                               @RequestParam MachineSwitch.Reason reason) {
            return switcher.options(id, legNo, reason, new MachineSwitchService.Requester(Actor.userId(), null));
        }

        @PostMapping("/api/orders/{id}/legs/{legNo}/switch")
        @Operation(summary = "Khách tự đổi máy: máy hư đổi miễn phí; máy lớn hơn trả phần chênh rồi mới chuyển")
        public SwitchView switchMachine(@PathVariable UUID id, @PathVariable int legNo, @Valid @RequestBody SwitchBody body) {
            MachineSwitchService.Result r = switcher.change(id, legNo, body.getMachineId(), body.getReason(), body.isUseWallet(),
                    new MachineSwitchService.Requester(Actor.userId(), null));
            return new SwitchView(views.view(r.getOrder(), true), r.getChange().getStatus(), r.getChange().getPriceDiff(),
                    OrderViews.IntentView.of(r.getIntent()));
        }

        @PostMapping("/api/orders/{id}/legs/{legNo}/cancel")
        @Operation(summary = "Lượt bị gián đoạn do máy hỏng: khách bỏ lượt đó thay vì chạy lại (không hoàn tiền)")
        public OrderViews.OrderView cancelInterrupted(@PathVariable UUID id, @PathVariable int legNo) {
            return views.view(switcher.cancelInterrupted(id, legNo, new MachineSwitchService.Requester(Actor.userId(), null)), true);
        }

        @PostMapping("/api/orders/{id}/legs/{legNo}/skip")
        @Operation(summary = "Giặt + sấy: khách không sấy nữa khi máy giặt đã chạy, máy sấy chưa chạy; nhả máy sấy ngay, không hoàn tiền."
                + " Đã check-out máy giặt ở kiosk thì đơn hoàn tất và trả luôn mã giảm giá")
        public SkipDryerView skipDryer(@PathVariable UUID id, @PathVariable int legNo) {
            CheckoutService.Result r = checkout.skipDryer(id, legNo, new MachineSwitchService.Requester(Actor.userId(), null));
            return new SkipDryerView(views.view(r.getOrder(), true), r.getVoucher() == null ? null : vouchers.viewOf(r.getVoucher()),
                    r.getNoRewardReason());
        }

        /** {@code voucher}: mã giảm giá vừa nhận vì đơn hoàn tất; null thì {@code noRewardReason} nói vì sao (null = chưa tới lúc nhận). */
        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class SkipDryerView {
            private final OrderViews.OrderView order;
            private final VoucherService.VoucherView voucher;
            private final String noRewardReason;

            public SkipDryerView(OrderViews.OrderView order, VoucherService.VoucherView voucher, String noRewardReason) {
                this.order = order;
                this.voucher = voucher;
                this.noRewardReason = noRewardReason;
            }
        }

        @PostMapping("/api/orders/{id}/unloaded")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        @Operation(summary = "Khách bấm \"Đã lấy hết đồ\": kết thúc phần lấy đồ sớm, máy nhường ngay cho khách sau")
        public void unloaded(@PathVariable UUID id) {
            runs.unloadedByCustomer(owned(id).getId());
        }

        @PostMapping("/api/orders/{id}/found-items/open")
        @Operation(summary = "Khách đứng trước tủ tự mở ngăn giữ đồ để quên của đơn mình, không cần kiosk. opened = false: tủ mất "
                + "kết nối, gặp nhân viên")
        public FoundItemService.CustomerOpen openFoundItem(@PathVariable UUID id) {
            return foundItems.openByOwner(owned(id).getId());
        }

        @PostMapping("/api/orders/{id}/found-items/confirm")
        @Operation(summary = "Khách bấm \"Đã lấy hết đồ\" để quên: món đã trả, ngăn nhả cho người khác")
        public OrderViews.OrderView confirmFoundItem(@PathVariable UUID id) {
            UUID orderId = owned(id).getId();
            foundItems.confirmTaken(orderId);
            return views.view(owned(orderId), true);
        }

        @GetMapping("/api/orders/{id}/history")
        public List<OrderEventLog.EventView> history(@PathVariable UUID id) {
            return views.history(owned(id).getId());
        }

        private Order owned(UUID id) {
            Optional<Order> found = orders.findById(id);
            if (!found.isPresent() || !Actor.userId().equals(found.get().getCustomerId())) {
                throw BusinessException.notFound("đơn");
            }
            return found.get();
        }

        /** Máy của chặng đầu tiên thuộc loại type; null nếu đơn không có chặng loại đó. */
        private static UUID firstMachineOfType(List<OrderLeg> ls, com.laundry.machine.Machine.Type type) {
            for (OrderLeg l : ls) {
                if (l.getMachineType() == type) {
                    return l.getMachineId();
                }
            }
            return null;
        }
    }
}
