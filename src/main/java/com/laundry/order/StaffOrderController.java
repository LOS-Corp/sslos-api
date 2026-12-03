package com.laundry.order;

import com.laundry.common.PageResponse;
import com.laundry.common.error.BusinessException;
import com.laundry.refund.Refund;
import com.laundry.refund.RefundService;
import com.laundry.store.StoreService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/** Nhân viên / chủ cửa hàng: theo dõi đơn, xử lý sự cố, hoàn tiền. */
@RestController
@RequiredArgsConstructor
@Tag(name = "Nhân viên · Đơn và hoàn tiền")
public class StaffOrderController {

    private final OrderRepository orders;
    private final OrderViews views;
    private final BookingService booking;
    private final CheckInService checkIn;
    private final StaffOrderService staff;
    private final RefundService refunds;
    private final StoreService store;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ReasonBody {
        @NotBlank
        private final String reason;

        public ReasonBody(String reason) {
            this.reason = reason;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class CancelBody {
        private final boolean storeFault;
        @NotBlank
        private final String reason;

        public CancelBody(boolean storeFault, String reason) {
            this.storeFault = storeFault;
            this.reason = reason;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class StopBody {
        private final boolean storeFault;
        @NotBlank
        private final String reason;

        public StopBody(boolean storeFault, String reason) {
            this.storeFault = storeFault;
            this.reason = reason;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class MachineBody {
        @NotNull
        private final UUID machineId;
        @NotBlank
        private final String reason;

        public MachineBody(UUID machineId, String reason) {
            this.machineId = machineId;
            this.reason = reason;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ExceptionRefundBody {
        @NotNull
        private final UUID orderId;
        @Min(1000)
        private final long amount;
        @NotBlank
        private final String reason;

        public ExceptionRefundBody(UUID orderId, long amount, String reason) {
            this.orderId = orderId;
            this.amount = amount;
            this.reason = reason;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class CompleteRefundBody {
        private final String transferReference;
        private final UUID proofAttachmentId;

        public CompleteRefundBody(String transferReference, UUID proofAttachmentId) {
            this.transferReference = transferReference;
            this.proofAttachmentId = proofAttachmentId;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class DetailView {
        private final OrderViews.OrderView order;
        private final List<OrderEventLog.EventView> history;

        public DetailView(OrderViews.OrderView order, List<OrderEventLog.EventView> history) {
            this.order = order;
            this.history = history;
        }
    }

    @GetMapping("/api/staff/orders")
    @Operation(summary = "Đơn có giờ bắt đầu trong một ngày (giờ cửa hàng)")
    public List<OrderViews.OrderView> list(@RequestParam(required = false) LocalDate date,
                                           @RequestParam(required = false) Order.Status status) {
        LocalDate day = date != null ? date : LocalDate.now(store.settings().zone());
        Instant from = day.atStartOfDay(store.settings().zone()).toInstant();
        List<Order> found = orders.findInRange(status, from, from.plusSeconds(86_400));
        List<OrderViews.OrderView> result = new ArrayList<>();
        for (Order o : found) {
            result.add(views.view(o, false));
        }
        return result;
    }

    /**
     * Đơn có sự cố cần xử lý trong `days` ngày gần nhất: lượt bị gián đoạn (máy hỏng giữa chừng), lượt kích hoạt hết
     * hạn mà máy chưa chạy, hoặc có khoản hoàn chờ duyệt / chờ chuyển.
     */
    @GetMapping("/api/staff/orders/attention")
    @Operation(summary = "Đơn có sự cố cần xử lý: lượt gián đoạn, kích hoạt hết hạn, hoàn tiền đang chờ")
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public List<OrderViews.OrderView> attention(@RequestParam(defaultValue = "7") int days) {
        Instant since = Instant.now().minusSeconds(86_400L * Math.max(1, Math.min(days, 60)));
        String sql = "select distinct o.id from orders o\n"
                + "left join order_legs l on l.order_id = o.id\n"
                + "left join refunds r on r.order_id = o.id\n"
                + "where o.updated_at >= ? and (\n"
                + "      l.status = 'INTERRUPTED'\n"
                + "   or (l.status = 'ACTIVATED' and l.activation_expires_at < now())\n"
                + "   or r.status in ('PENDING_APPROVAL', 'APPROVED'))\n"
                + "limit 200\n";
        List<UUID> ids = jdbc.queryForList(sql, UUID.class, java.sql.Timestamp.from(since));
        List<Order> found = new ArrayList<>(orders.findAllById(ids));
        // Giờ bắt đầu muộn nhất trước.
        Collections.sort(found, new Comparator<Order>() {
            @Override
            public int compare(Order a, Order b) {
                return b.getScheduledStartAt().compareTo(a.getScheduledStartAt());
            }
        });
        List<OrderViews.OrderView> result = new ArrayList<>();
        for (Order o : found) {
            result.add(views.view(o, false));
        }
        return result;
    }

    @GetMapping("/api/staff/orders/{id}")
    public DetailView get(@PathVariable UUID id) {
        Optional<Order> found = orders.findById(id);
        if (!found.isPresent()) {
            throw BusinessException.notFound("đơn");
        }
        Order o = found.get();
        return new DetailView(views.view(o, false), views.history(id));
    }

    @GetMapping("/api/staff/orders/by-code/{code}")
    public DetailView byCode(@PathVariable String code) {
        Optional<Order> found = orders.findByCode(code.trim().toUpperCase());
        if (!found.isPresent()) {
            throw BusinessException.notFound("đơn");
        }
        Order o = found.get();
        return new DetailView(views.view(o, false), views.history(o.getId()));
    }

    @PostMapping("/api/staff/orders/{id}/activate")
    @Operation(summary = "Kích hoạt máy thủ công khi kiosk lỗi (§12), bắt buộc lý do")
    public KioskController.ScanView activate(@PathVariable UUID id, @Valid @RequestBody ReasonBody body) {
        CheckInService.Result r = checkIn.staffActivate(id, body.getReason());
        return new KioskController.ScanView(r.getOutcome(), r.getMessage(), r.getMachineCode(), r.getUntil(),
                views.view(r.getOrder(), false), OrderViews.IntentView.of(r.getPayment()), r.getAlternatives());
    }

    @PostMapping("/api/staff/orders/{id}/cancel")
    @Operation(summary = "Hủy đơn; storeFault = lỗi cửa hàng: hoàn 100%, không tính vi phạm")
    public OrderViews.OrderView cancel(@PathVariable UUID id, @Valid @RequestBody CancelBody body) {
        return views.view(booking.cancelByStaff(id, body.isStoreFault(), body.getReason()), false);
    }

    @PostMapping("/api/staff/orders/{id}/legs/{legNo}/stop")
    @Operation(summary = "Dừng máy của khách; storeFault: lượt bị gián đoạn, cho chạy lại hoặc hoàn 100%")
    public OrderViews.OrderView stop(@PathVariable UUID id, @PathVariable int legNo, @Valid @RequestBody StopBody body) {
        return views.view(staff.stop(id, legNo, body.isStoreFault(), body.getReason()), false);
    }

    @GetMapping("/api/staff/orders/{id}/legs/{legNo}/rerun-options")
    @Operation(summary = "Máy chạy lại được ngay cho lượt bị gián đoạn: cùng loại, đang bán, có kết nối, rảnh")
    public java.util.List<StaffOrderService.SwitchOption> rerunOptions(@PathVariable UUID id, @PathVariable int legNo) {
        return staff.rerunOptions(id, legNo);
    }

    @PostMapping("/api/staff/orders/{id}/legs/{legNo}/rerun")
    @Operation(summary = "Máy hỏng giữa chừng: chạy lại miễn phí trên máy khác cùng loại")
    public OrderViews.OrderView rerun(@PathVariable UUID id, @PathVariable int legNo, @Valid @RequestBody MachineBody body) {
        return views.view(staff.rerun(id, legNo, body.getMachineId(), body.getReason()), false);
    }

    @PostMapping("/api/staff/orders/{id}/legs/{legNo}/refund")
    @Operation(summary = "Hoàn 100% giá lượt bị gián đoạn do sự cố cửa hàng")
    public OrderViews.OrderView refundLeg(@PathVariable UUID id, @PathVariable int legNo, @Valid @RequestBody ReasonBody body) {
        return views.view(staff.refundLeg(id, legNo, body.getReason()), false);
    }

    @GetMapping("/api/staff/orders/{id}/legs/{legNo}/switch-options")
    @Operation(summary = "Máy đổi được cho lượt chưa chạy: cùng loại, đang bán, có kết nối, rảnh; kèm số tiền chênh sẽ hoàn")
    public java.util.List<StaffOrderService.SwitchOption> switchOptions(@PathVariable UUID id, @PathVariable int legNo) {
        return staff.switchOptions(id, legNo);
    }

    @PostMapping("/api/staff/orders/{id}/legs/{legNo}/switch-machine")
    @Operation(summary = "Đổi lượt chưa chạy sang máy khác; máy rẻ hơn thì hoàn phần chênh vào ví, đắt hơn không thu thêm")
    public OrderViews.OrderView switchMachine(@PathVariable UUID id, @PathVariable int legNo,
                                              @Valid @RequestBody MachineBody body) {
        return views.view(staff.switchMachine(id, legNo, body.getMachineId(), body.getReason()), false);
    }

    // ---- Hoàn tiền ----

    @PostMapping("/api/staff/refunds")
    @Operation(summary = "Hoàn ngoại lệ (khiếu nại...): đến hạn mức nhân viên tự duyệt, trên hạn mức chờ chủ cửa hàng")
    public OrderViews.RefundView exception(@Valid @RequestBody ExceptionRefundBody body) {
        return OrderViews.RefundView.of(refunds.exception(body.getOrderId(), body.getAmount(), body.getReason()));
    }

    @GetMapping("/api/staff/refunds")
    @Operation(summary = "Khoản hoàn chờ chuyển khoản / trả tại quầy (APPROVED) hoặc chờ duyệt")
    public PageResponse<OrderViews.RefundView> refunds(@RequestParam(defaultValue = "APPROVED") Set<Refund.Status> status,
                                                       @RequestParam(defaultValue = "0") int page,
                                                       @RequestParam(defaultValue = "50") int size) {
        return PageResponse.of(refunds.byStatus(status, page, size), refundViewMapper());
    }

    @PostMapping("/api/staff/refunds/{id}/complete")
    @Operation(summary = "Đã chuyển khoản / trả tại quầy cho khách vãng lai")
    public OrderViews.RefundView complete(@PathVariable UUID id, @RequestBody CompleteRefundBody body) {
        return OrderViews.RefundView.of(refunds.complete(id, body.getTransferReference(), body.getProofAttachmentId()));
    }

    @PostMapping("/api/owner/refunds/{id}/approve")
    public OrderViews.RefundView approve(@PathVariable UUID id) {
        return OrderViews.RefundView.of(refunds.approve(id));
    }

    @PostMapping("/api/owner/refunds/{id}/reject")
    public OrderViews.RefundView reject(@PathVariable UUID id, @Valid @RequestBody ReasonBody body) {
        return OrderViews.RefundView.of(refunds.reject(id, body.getReason()));
    }

    @GetMapping("/api/owner/refunds")
    public PageResponse<OrderViews.RefundView> pending(@RequestParam(defaultValue = "PENDING_APPROVAL") Set<Refund.Status> status,
                                                       @RequestParam(defaultValue = "0") int page,
                                                       @RequestParam(defaultValue = "50") int size) {
        return PageResponse.of(refunds.byStatus(status, page, size), refundViewMapper());
    }

    /** Chuyển khoản hoàn sang dữ liệu trả về. */
    private static Function<Refund, OrderViews.RefundView> refundViewMapper() {
        return new Function<Refund, OrderViews.RefundView>() {
            @Override
            public OrderViews.RefundView apply(Refund r) {
                return OrderViews.RefundView.of(r);
            }
        };
    }
}
