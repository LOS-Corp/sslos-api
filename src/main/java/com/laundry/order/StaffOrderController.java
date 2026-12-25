package com.laundry.order;

import com.laundry.common.PageResponse;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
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
import org.springframework.data.domain.Limit;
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

/** Nhân viên / chủ cửa hàng: theo dõi đơn, xử lý sự cố. */
@RestController
@RequiredArgsConstructor
@Tag(name = "Nhân viên · Đơn hàng")
public class StaffOrderController {

    private final OrderRepository orders;
    private final OrderViews views;
    private final BookingService booking;
    private final CheckInService checkIn;
    private final StaffOrderService staff;
    private final ReassignmentService reassignment;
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
        /** Đơn giặt hộ mà ngăn đã mở: đã trả hết đồ cho khách, hoặc đã kiểm ngăn và không có đồ. */
        private final boolean itemsCleared;

        public CancelBody(boolean storeFault, String reason, boolean itemsCleared) {
            this.storeFault = storeFault;
            this.reason = reason;
            this.itemsCleared = itemsCleared;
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
        /** Chạy lại trên chính máy vừa dừng: nhân viên đã kiểm tra máy hoạt động bình thường (HT6-02). */
        private final Boolean machineChecked;

        public MachineBody(UUID machineId, String reason, Boolean machineChecked) {
            this.machineChecked = machineChecked;
            this.machineId = machineId;
            this.reason = reason;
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
        return views.staff(found);
    }

    static final int LOOKUP_LIMIT = 20;
    static final int LOOKUP_DAYS = 30;

    /**
     * Ô "Tra đơn" (HT2-16). Có chữ cái: mã đơn, lấy đúng đơn đó dù cũ. Toàn chữ số (bỏ dấu cách, chấm, gạch, +): số điện thoại
     * hoặc mấy số cuối của nó, tối đa {@link #LOOKUP_LIMIT} đơn mới nhất trong {@link #LOOKUP_DAYS} ngày; mã đơn toàn chữ số
     * (hiếm) vẫn được tìm trước.
     */
    @GetMapping("/api/staff/orders/lookup")
    @Operation(summary = "Tra đơn theo mã đơn, số điện thoại hoặc từ 4 số cuối của số điện thoại (20 đơn mới nhất trong 30 ngày)")
    public List<OrderViews.OrderView> lookup(@RequestParam String q) {
        List<Order> found = new ArrayList<>();
        orders.findByCode(q.trim().toUpperCase()).ifPresent(found::add);
        String digits = q.replaceAll("[\\s.\\-()+]", "");
        if (found.isEmpty() && digits.matches("[0-9]+")) {
            if (digits.length() < 4) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Nhập ít nhất 4 số cuối của số điện thoại");
            }
            // Số lưu dạng +84901234567: gõ đủ 0901234567 hoặc 0084901234567 thì bỏ phần đầu không có trong số lưu.
            if (digits.startsWith("00")) digits = digits.length() > 6 ? digits.substring(2) : digits;
            else if (digits.matches("0[0-9]{9,}")) digits = digits.substring(1);
            found.addAll(orders.findByPhoneEnding(digits, Instant.now().minusSeconds(86_400L * LOOKUP_DAYS), Limit.of(LOOKUP_LIMIT)));
        }
        return views.staff(found);
    }

    /**
     * Đơn còn mở có sự cố cần xử lý trong `days` ngày gần nhất: lượt bị gián đoạn (máy hỏng giữa chừng), lượt kích hoạt hết
     * hạn mà máy chưa chạy.
     */
    @GetMapping("/api/staff/machines/{id}/booked-orders")
    @Operation(summary = "Đơn còn lượt chưa chạy trên máy: khóa máy mà không có máy thay thế thì mỗi đơn mất phần nào (cả đơn / chỉ lượt sấy), bao nhiêu tiền")
    public List<ReassignmentService.LockImpact> bookedOrders(@PathVariable UUID id) {
        return reassignment.lockImpact(id);
    }

    @GetMapping("/api/staff/orders/attention")
    @Operation(summary = "Đơn có sự cố cần xử lý: lượt gián đoạn, kích hoạt hết hạn")
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public List<OrderViews.OrderView> attention(@RequestParam(defaultValue = "7") int days) {
        Instant since = Instant.now().minusSeconds(86_400L * Math.max(1, Math.min(days, 60)));
        String sql = "select distinct o.id from orders o\n"
                + "left join order_legs l on l.order_id = o.id\n"
                + "where o.status in ('CONFIRMED', 'IN_PROGRESS') and o.updated_at >= ? and (\n"
                + "      l.status = 'INTERRUPTED'\n"
                + "   or (l.status = 'ACTIVATED' and l.activation_expires_at < now()))\n"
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
        return views.staff(found);
    }

    @GetMapping("/api/staff/orders/{id}")
    public DetailView get(@PathVariable UUID id) {
        Optional<Order> found = orders.findById(id);
        if (!found.isPresent()) {
            throw BusinessException.notFound("đơn");
        }
        Order o = found.get();
        return new DetailView(views.staff(o), views.staffHistory(id));
    }

    @GetMapping("/api/staff/orders/by-code/{code}")
    public DetailView byCode(@PathVariable String code) {
        Optional<Order> found = orders.findByCode(code.trim().toUpperCase());
        if (!found.isPresent()) {
            throw BusinessException.notFound("đơn");
        }
        Order o = found.get();
        return new DetailView(views.staff(o), views.staffHistory(o.getId()));
    }

    @PostMapping("/api/staff/orders/{id}/activate")
    @Operation(summary = "Kích hoạt máy thủ công khi kiosk lỗi (§12), bắt buộc lý do")
    public KioskController.ScanView activate(@PathVariable UUID id, @Valid @RequestBody ReasonBody body) {
        CheckInService.Result r = checkIn.staffActivate(id, body.getReason());
        return new KioskController.ScanView(r.getOutcome(), r.getMessage(), r.getMachineCode(), r.getUntil(),
                views.staff(r.getOrder()), OrderViews.IntentView.of(r.getPayment()), r.getAlternatives());
    }

    @PostMapping("/api/staff/orders/{id}/cancel")
    @Operation(summary = "Hủy đơn; storeFault = lỗi cửa hàng: không tính vi phạm (không hoàn tiền)")
    public OrderViews.OrderView cancel(@PathVariable UUID id, @Valid @RequestBody CancelBody body) {
        return views.staff(booking.cancelByStaff(id, body.isStoreFault(), body.getReason(), body.isItemsCleared()));
    }

    @PostMapping("/api/staff/orders/{id}/legs/{legNo}/stop")
    @Operation(summary = "Dừng máy của khách; storeFault: lượt bị gián đoạn, cho chạy lại hoặc bỏ lượt")
    public OrderViews.OrderView stop(@PathVariable UUID id, @PathVariable int legNo, @Valid @RequestBody StopBody body) {
        return views.staff(staff.stop(id, legNo, body.isStoreFault(), body.getReason()));
    }

    @GetMapping("/api/staff/orders/{id}/legs/{legNo}/rerun-options")
    @Operation(summary = "Máy chạy lại được ngay cho lượt bị gián đoạn: cùng loại, đang bán, có kết nối, rảnh")
    public java.util.List<StaffOrderService.SwitchOption> rerunOptions(@PathVariable UUID id, @PathVariable int legNo) {
        return staff.rerunOptions(id, legNo);
    }

    @PostMapping("/api/staff/orders/{id}/legs/{legNo}/rerun")
    @Operation(summary = "Máy hỏng giữa chừng: chạy lại miễn phí trên máy khác cùng loại")
    public OrderViews.OrderView rerun(@PathVariable UUID id, @PathVariable int legNo, @Valid @RequestBody MachineBody body) {
        return views.staff(staff.rerun(id, legNo, body.getMachineId(), Boolean.TRUE.equals(body.getMachineChecked()), body.getReason()));
    }

    @PostMapping("/api/staff/orders/{id}/legs/{legNo}/cancel")
    @Operation(summary = "Hủy một lượt bị gián đoạn hoặc chưa chạy (sự cố cửa hàng); không hoàn tiền")
    public OrderViews.OrderView cancelLeg(@PathVariable UUID id, @PathVariable int legNo, @Valid @RequestBody ReasonBody body) {
        return views.staff(staff.cancelLeg(id, legNo, body.getReason()));
    }

    @GetMapping("/api/staff/orders/{id}/legs/{legNo}/switch-options")
    @Operation(summary = "Máy đổi được cho lượt chưa chạy: cùng loại, đang bán, có kết nối, rảnh")
    public java.util.List<StaffOrderService.SwitchOption> switchOptions(@PathVariable UUID id, @PathVariable int legNo) {
        return staff.switchOptions(id, legNo);
    }

    @PostMapping("/api/staff/orders/{id}/legs/{legNo}/switch-machine")
    @Operation(summary = "Đổi lượt chưa chạy sang máy khác; giá lượt giữ nguyên (không hoàn, không thu thêm)")
    public OrderViews.OrderView switchMachine(@PathVariable UUID id, @PathVariable int legNo,
                                              @Valid @RequestBody MachineBody body) {
        return views.staff(staff.switchMachine(id, legNo, body.getMachineId(), body.getReason()));
    }
}
