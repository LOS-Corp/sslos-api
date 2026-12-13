package com.laundry.order;

import com.laundry.common.PageResponse;
import com.laundry.common.error.BusinessException;
import com.laundry.security.Actor;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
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
        @Operation(summary = "Máy còn đặt trước được cho giờ bắt đầu T (đã tính khoảng giữ máy, giờ mở cửa, hạn mức 70%)")
        public AvailabilityService.AdvanceResult advance(@RequestParam Order.Service service, @RequestParam Instant start,
                                                         @RequestParam(required = false) UUID washerId) {
            return availability.advance(service, start, washerId, null);
        }

        @GetMapping("/api/public/availability/machines")
        @Operation(summary = "Khách chọn khoảng giờ có thể đến: mọi máy của dịch vụ kèm giờ sớm nhất nó còn trống (khách tự chọn máy)")
        public List<AvailabilityService.MachineSlot> machineWindow(@RequestParam Order.Service service,
                                                                  @RequestParam Instant from, @RequestParam Instant to) {
            return availability.machineWindow(service, from, to);
        }

        @GetMapping("/api/public/availability/suggest")
        @Operation(summary = "Khách chọn khoảng giờ có thể đến; trả giờ sớm nhất còn máy (kèm máy đề xuất) và vài giờ dự phòng")
        public AvailabilityService.SuggestResult suggest(@RequestParam Order.Service service, @RequestParam Instant from,
                                                         @RequestParam Instant to,
                                                         @RequestParam(defaultValue = "4") int limit) {
            return availability.suggest(service, from, to, limit);
        }

        @GetMapping("/api/public/availability/slots")
        @Operation(summary = "Các khung 15 phút của một ngày (giờ cửa hàng) và số máy còn trống")
        public List<AvailabilityService.Slot> slots(@RequestParam Order.Service service, @RequestParam LocalDate date) {
            return availability.slots(service, date);
        }

        @GetMapping("/api/public/machines/{id}/timeline")
        @Operation(summary = "Lịch một ngày (giờ cửa hàng) của một máy theo mốc 15 phút: đặt được, hoặc vì sao không. Không "
                + "có thông tin của khách khác")
        public AvailabilityService.MachineTimeline machineTimeline(@PathVariable UUID id, @RequestParam LocalDate date) {
            return availability.machineTimeline(id, date);
        }
    }

    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Khách · Đơn đặt trước")
    public static class CustomerOrderController {
        private final com.laundry.payment.PaymentService payments;
        private final BookingService booking;
        private final AvailabilityService availability;
        private final OrderLegRepository legs;
        private final DryerExtensionService extensions;
        private final MachineSwitchService switcher;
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
            @NotNull
            private final Instant startAt;
            private final UUID washerId;
            private final UUID dryerId;

            public CreateBody(Order.Service service, Instant startAt, UUID washerId, UUID dryerId) {
                this.service = service;
                this.startAt = startAt;
                this.washerId = washerId;
                this.dryerId = dryerId;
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
            @NotNull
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
            Order o = booking.createAdvance(Actor.userId(), body.getService(), body.getStartAt(), body.getWasherId(), body.getDryerId());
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
        @Operation(summary = "Đổi giờ: khách chọn khoảng giờ có thể đến; trả giờ sớm nhất mà chính máy của đơn còn trống")
        public AvailabilityService.SuggestResult rescheduleOptions(@PathVariable UUID id, @RequestParam Instant from,
                                                                   @RequestParam Instant to) {
            Order o = owned(id);
            List<OrderLeg> ls = legs.findByOrderIdOrderByLegNo(o.getId());
            UUID washer = firstMachineOfType(ls, com.laundry.machine.Machine.Type.WASHER);
            UUID dryer = firstMachineOfType(ls, com.laundry.machine.Machine.Type.DRYER);
            return availability.suggest(o.getService(), from, to, 4, washer, dryer, o.getId());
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
