package com.laundry.assisted;

import com.laundry.audit.AuditService;
import com.laundry.common.PageResponse;
import com.laundry.common.Reasons;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.order.Order;
import com.laundry.order.OrderEventLog;
import com.laundry.order.OrderRepository;
import com.laundry.order.OrderViews;
import com.laundry.security.Actor;
import com.laundry.store.StoreService;
import com.laundry.store.StoreSettings;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** API giặt hộ qua tủ locker cho khách, kiosk, nhân viên và chủ cửa hàng. */
public final class LaundryControllers {

    private LaundryControllers() {
    }

    // ==================================================================================
    // Khách
    // ==================================================================================

    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Khách · Giặt hộ qua tủ locker")
    public static class CustomerLaundryController {
        private final LaundryService laundry;
        private final LaundryPriceItemRepository priceItems;
        private final LockerAllocator allocator;
        private final StoreService store;
        private final OrderViews views;

        public record CreateBody(Instant dropOffAt, boolean express, boolean ironingRequested,
                                 @Size(max = 500) String note) {
        }

        public record PriceItemView(UUID id, String code, String name, LaundryPriceItem.Category category, long unitPrice,
                                    boolean active, int displayOrder) {
            static PriceItemView of(LaundryPriceItem p) {
                return new PriceItemView(p.getId(), p.getCode(), p.getName(), p.getCategory(), p.getUnitPrice(),
                        p.isActive(), p.getDisplayOrder());
            }
        }

        public record LaundryInfo(boolean enabled, BigDecimal minWeightKg, BigDecimal weightStepKg, Long pricePerKg,
                                  Long minimumAmount, int standardHours, int expressHours, int expressSurchargePercent,
                                  int dropOffWindowMinutes, int freeStorageHours, long storageFeePerDay,
                                  int freeCompartments, List<PriceItemView> items) {
        }

        @GetMapping("/api/public/laundry")
        @Operation(summary = "Bảng giá và quy định giặt hộ, số ngăn tủ còn trống")
        public LaundryInfo info() {
            StoreSettings s = store.settings();
            List<LaundryPriceItem> active = priceItems.findByActiveTrueOrderByCategoryAscDisplayOrderAscNameAsc();
            Long perKg = active.stream().filter(p -> p.getCategory() == LaundryPriceItem.Category.PER_KG)
                    .map(LaundryPriceItem::getUnitPrice).findFirst().orElse(null);
            return new LaundryInfo(s.isLaundryServiceEnabled() && perKg != null, s.getLaundryMinWeightKg(),
                    s.getLaundryWeightStepKg(), perKg,
                    perKg == null ? null : LaundryPricing.minimumAmount(s.getLaundryMinWeightKg(), perKg, 0),
                    s.getLaundryStandardHours(), s.getLaundryExpressHours(), s.getLaundryExpressSurchargePercent(),
                    s.getLaundryDropOffWindowMinutes(), s.getLaundryFreeStorageHours(), s.getLaundryStorageFeePerDay(),
                    allocator.freeCount(), active.stream().map(PriceItemView::of).toList());
        }

        @PostMapping("/api/laundry/orders")
        @ResponseStatus(HttpStatus.CREATED)
        @Operation(summary = "Đặt giặt hộ: giữ một ngăn tủ cho giờ gửi đồ (bỏ trống = ngay), giữ chỗ 5 phút để trả "
                + "tiền mức tối thiểu qua POST /api/orders/{id}/payments. Vé gửi đồ nằm ở order.laundry.tickets")
        public OrderViews.OrderView create(@Valid @RequestBody CreateBody body) {
            Order o = laundry.create(Actor.userId(), body.dropOffAt(), body.express(), body.ironingRequested(), body.note());
            return views.view(o, true);
        }
    }

    // ==================================================================================
    // Kiosk
    // ==================================================================================

    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Kiosk")
    public static class KioskLockerController {
        private final LaundryService laundry;
        private final OrderViews views;

        public record ScanBody(String ticketToken, String orderCode, String phoneLast4) {
        }

        public record ConfirmBody(@NotNull UUID orderId, @NotNull LockerAssignment.Purpose purpose) {
        }

        @PostMapping("/api/kiosk/locker/confirm")
        @Operation(summary = "Khách bấm trên kiosk: đã bỏ đồ và đóng cửa (DROP_OFF) / đã lấy đồ và đóng cửa (PICK_UP), "
                + "trong 15 phút sau khi ngăn mở; không phụ thuộc cảm biến cửa của tủ")
        public OrderViews.OrderView confirm(@Valid @RequestBody ConfirmBody body) {
            laundry.confirmAtKiosk(body.orderId(), body.purpose());
            return views.view(laundry.order(body.orderId()), false);
        }

        public record BookBody(@NotBlank @Size(max = 20) String phone, boolean express, boolean ironingRequested,
                               @Size(max = 500) String note) {
        }

        /** {@code compartment}: ngăn sẽ tự mở khi tiền về. */
        public record BookingView(OrderViews.OrderView order, OrderViews.IntentView payment, String compartment) {
        }

        @PostMapping("/api/kiosk/laundry")
        @ResponseStatus(HttpStatus.CREATED)
        @Operation(summary = "Gửi giặt hộ ngay tại kiosk: SĐT bắt buộc (nhận đồ bằng mã đơn + 4 số cuối), giữ một ngăn, "
                + "QR trả mức tối thiểu trong 5 phút; tiền về thì ngăn tự mở để bỏ đồ")
        public BookingView book(@Valid @RequestBody BookBody body) {
            LaundryService.KioskBooking b = laundry.createAtKiosk(Actor.kiosk().id(), body.phone(), body.express(),
                    body.ironingRequested(), body.note());
            return new BookingView(views.view(b.order(), false), OrderViews.IntentView.of(b.intent()), b.compartment());
        }

        public record ScanView(LaundryService.LockerOutcome outcome, String message, LockerAssignment.Purpose purpose,
                               String compartment, Instant until, OrderViews.OrderView order,
                               OrderViews.IntentView payment) {
        }

        @PostMapping("/api/kiosk/locker/scan")
        @Operation(summary = "Quét vé locker (gửi / nhận đồ giặt hộ) hoặc nhập mã đơn + 4 số cuối SĐT: mở đúng ngăn tủ; "
                + "nhận đồ mà còn thiếu tiền thì trả QR, tiền về đủ thì ngăn tự mở")
        public ScanView scan(@RequestBody ScanBody body) {
            LaundryService.LockerScan r = laundry.scan(Actor.kiosk().id(), body.ticketToken(), body.orderCode(),
                    body.phoneLast4());
            return new ScanView(r.outcome(), r.message(), r.purpose(), r.compartment(), r.until(),
                    views.view(r.order(), false), OrderViews.IntentView.of(r.payment()));
        }
    }

    // ==================================================================================
    // Nhân viên
    // ==================================================================================

    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Nhân viên · Giặt hộ")
    public static class StaffLaundryController {
        private final LaundryService laundry;
        private final LaundryMachineService machineRuns;
        private final LockerAssignmentRepository assignments;
        private final LaundryJobRepository jobs;
        private final LaundryViews laundryViews;
        private final OrderRepository orders;
        private final OrderViews views;
        private final OrderEventLog events;
        private final Clock clock;

        /** Đồ đã gửi mà chưa ai lấy quá lâu thì nhắc nhân viên. */
        static final Duration COLLECT_ATTENTION = Duration.ofMinutes(60);
        /** Ngăn gửi đồ đã mở mà quá chừng này chưa ghi nhận khách bỏ đồ. */
        static final Duration OPENED_ATTENTION = Duration.ofMinutes(3);

        public record ReasonBody(@Size(max = 500) String reason) {
        }

        public record RequiredReasonBody(@NotBlank String reason) {
        }

        public record QuoteBody(@NotNull @DecimalMin("0.1") BigDecimal measuredWeightKg,
                                List<@Valid QuoteItemBody> items, List<@Size(max = 200) String> rejectedItems,
                                @Size(max = 1000) String note) {
        }

        public record QuoteItemBody(@NotNull UUID priceItemId, @NotNull @DecimalMin("0.01") BigDecimal quantity) {
        }

        public record ProgressBody(@NotNull LaundryJob.Step step) {
        }

        public record JobView(OrderViews.OrderView order, LaundryViews.LaundryView laundry) {
        }

        public record DetailView(OrderViews.OrderView order, LaundryViews.LaundryView laundry,
                                 List<OrderEventLog.EventView> history) {
        }

        public record OpenedView(String compartment, UUID commandId, JobView job) {
        }

        public record AttentionItem(UUID orderId, String code, LaundryJob.Stage stage, String problem, Instant since) {
        }

        @GetMapping("/api/staff/laundry-jobs")
        @Operation(summary = "Đơn giặt hộ, lọc theo giai đoạn (bỏ trống = mọi đơn)")
        public PageResponse<JobView> list(@RequestParam(required = false) List<LaundryJob.Stage> stage,
                                          @RequestParam(defaultValue = "0") int page,
                                          @RequestParam(defaultValue = "30") int size) {
            PageRequest req = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100));
            var result = stage == null || stage.isEmpty() ? jobs.findAllByOrderByCreatedAtDesc(req)
                    : jobs.findByStageInOrderByCreatedAtDesc(stage, req);
            return PageResponse.of(result, j -> job(j.getOrderId()));
        }

        @GetMapping("/api/staff/laundry-jobs/attention")
        @Operation(summary = "Đơn giặt hộ cần xử lý: đồ gửi chưa lấy quá lâu, trễ hạn trả, đồ để trong tủ quá thời gian lưu")
        @Transactional(readOnly = true)
        public List<AttentionItem> attention() {
            Instant now = clock.instant();
            List<AttentionItem> out = new ArrayList<>();
            // Đã mở ngăn gửi đồ mà tủ chưa ghi nhận khách bỏ đồ (công tắc cửa lỗi, khách chưa xác nhận).
            for (LaundryJob j : jobs.findByStageIn(EnumSet.of(LaundryJob.Stage.AWAITING_DROP_OFF))) {
                assignments.findFirstByOrderIdAndPurposeAndActiveTrue(j.getOrderId(), LockerAssignment.Purpose.DROP_OFF)
                        .filter(a -> a.getOpenCount() > 0 && a.getLastOpenedAt() != null
                                && a.getLastOpenedAt().plus(OPENED_ATTENTION).isBefore(now))
                        .ifPresent(a -> out.add(new AttentionItem(j.getOrderId(),
                                orders.findById(j.getOrderId()).map(Order::getCode).orElse("?"), j.getStage(),
                                "Đã mở ngăn nhưng tủ chưa ghi nhận khách bỏ đồ: kiểm tra ngăn rồi xác nhận",
                                a.getLastOpenedAt())));
            }
            for (LaundryJob j : jobs.findByStageIn(EnumSet.of(LaundryJob.Stage.DROPPED_OFF, LaundryJob.Stage.RECEIVED,
                    LaundryJob.Stage.QUOTED, LaundryJob.Stage.PROCESSING, LaundryJob.Stage.READY))) {
                String code = orders.findById(j.getOrderId()).map(Order::getCode).orElse("?");
                if (j.getStage() == LaundryJob.Stage.DROPPED_OFF && j.getDroppedOffAt() != null
                        && j.getDroppedOffAt().plus(COLLECT_ATTENTION).isBefore(now)) {
                    out.add(new AttentionItem(j.getOrderId(), code, j.getStage(), "Đồ đã gửi vào tủ, chưa lấy đi giặt",
                            j.getDroppedOffAt()));
                } else if (j.getStage() != LaundryJob.Stage.READY && j.getDueAt() != null && j.getDueAt().isBefore(now)) {
                    out.add(new AttentionItem(j.getOrderId(), code, j.getStage(), "Trễ hạn trả đồ", j.getDueAt()));
                } else if (j.getStage() == LaundryJob.Stage.READY && j.getFreeStorageUntil() != null
                        && j.getFreeStorageUntil().isBefore(now)) {
                    out.add(new AttentionItem(j.getOrderId(), code, j.getStage(),
                            "Đồ để trong tủ quá thời gian lưu miễn phí", j.getFreeStorageUntil()));
                }
            }
            out.sort(Comparator.comparing(AttentionItem::since));
            return out;
        }

        @GetMapping("/api/staff/laundry-jobs/{orderId}")
        public DetailView get(@PathVariable UUID orderId) {
            Order o = find(orderId);
            return new DetailView(views.view(o, false), laundryViews.view(orderId, false, true), events.history(orderId));
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/collect")
        @Operation(summary = "Mở ngăn gửi đồ để lấy đồ đi giặt; đóng cửa xong đơn chuyển RECEIVED")
        public OpenedView collect(@PathVariable UUID orderId, @Valid @RequestBody(required = false) ReasonBody body) {
            LaundryService.Opened r = laundry.collect(orderId, body == null ? null : body.reason());
            return new OpenedView(r.compartment(), r.commandId(), job(orderId));
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/accept")
        @Operation(summary = "Nhân viên tiếp nhận đơn (khách đã gửi đồ vào tủ)")
        public JobView accept(@PathVariable UUID orderId) {
            laundry.accept(orderId);
            return job(orderId);
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/dropped-off")
        @Operation(summary = "Xác nhận khách đã bỏ đồ vào ngăn khi tủ không ghi nhận (công tắc cửa lỗi), bắt buộc lý do")
        public JobView droppedOff(@PathVariable UUID orderId, @Valid @RequestBody RequiredReasonBody body) {
            laundry.confirmDroppedOff(orderId, body.reason());
            return job(orderId);
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/remind")
        @Operation(summary = "Nhắc lại khách tới nhận đồ (đồ đã cất vào tủ)")
        public JobView remind(@PathVariable UUID orderId) {
            laundry.remindPickUp(orderId);
            return job(orderId);
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/receive")
        @Operation(summary = "Xác nhận đã lấy đồ khỏi tủ (dùng khi tủ không báo đóng cửa)")
        public JobView receive(@PathVariable UUID orderId) {
            laundry.receive(orderId);
            return job(orderId);
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/quote")
        @Operation(summary = "Cân đồ, thêm món đặc biệt / ủi / món không nhận giặt; báo giá cuối cho khách")
        public JobView quote(@PathVariable UUID orderId, @Valid @RequestBody QuoteBody body) {
            List<LaundryService.QuoteItem> items = body.items() == null ? List.of()
                    : body.items().stream().map(i -> new LaundryService.QuoteItem(i.priceItemId(), i.quantity())).toList();
            laundry.quote(orderId, body.measuredWeightKg(), items, body.rejectedItems(), body.note());
            return job(orderId);
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/progress")
        @Operation(summary = "Cập nhật bước: WASHING (đang giặt), DRYING (đang sấy), FOLDING (đang gấp)")
        public JobView progress(@PathVariable UUID orderId, @Valid @RequestBody ProgressBody body) {
            laundry.progress(orderId, body.step());
            return job(orderId);
        }

        public record MachineRunBody(@NotNull LaundryJob.Step step, @NotNull UUID machineId) {
        }

        @GetMapping("/api/staff/laundry-jobs/{orderId}/machines")
        @Operation(summary = "Máy chọn được cho bước giặt (máy giặt) / sấy (máy sấy) của đơn, kèm lý do máy không dùng được")
        public List<LaundryMachineService.MachineOption> machines(@PathVariable UUID orderId,
                                                                  @RequestParam LaundryJob.Step step) {
            find(orderId);
            return machineRuns.options(orderId, step);
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/machine-runs")
        @Operation(summary = "Chạy máy thật cho bước giặt / sấy: giữ máy và mở quyền chạy 10 phút; nhân viên bỏ đồ vào rồi "
                + "bấm START trên máy. Đồ nhiều hơn sức chứa thì gọi nhiều lần với các máy khác nhau (mỗi máy một mẻ)")
        public JobView startMachine(@PathVariable UUID orderId, @Valid @RequestBody MachineRunBody body) {
            machineRuns.start(orderId, body.step(), body.machineId());
            return job(orderId);
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/machine-runs/{runId}/cancel")
        @Operation(summary = "Hủy một lượt chạy máy đang mở (thu hồi quyền chạy / dừng máy), bắt buộc lý do")
        public JobView cancelMachine(@PathVariable UUID orderId, @PathVariable UUID runId,
                                     @Valid @RequestBody RequiredReasonBody body) {
            machineRuns.cancel(orderId, runId, body.reason());
            return job(orderId);
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/machine-runs/{runId}/done")
        @Operation(summary = "Hoàn thành một mẻ đang chạy: tắt máy (STOP) nếu máy còn kết nối và ghi nhận mẻ đã xong")
        public JobView machineDone(@PathVariable UUID orderId, @PathVariable UUID runId) {
            machineRuns.confirmDone(orderId, runId);
            return job(orderId);
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/return")
        @Operation(summary = "Giữ ngăn trả đồ (vé nhận đồ) và mở ngăn để cất đồ sạch; đóng cửa xong đơn READY, báo khách")
        public OpenedView stockReturn(@PathVariable UUID orderId, @Valid @RequestBody(required = false) ReasonBody body) {
            LaundryService.Opened r = laundry.stockReturn(orderId, body == null ? null : body.reason());
            return new OpenedView(r.compartment(), r.commandId(), job(orderId));
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/ready")
        @Operation(summary = "Xác nhận đã cất đồ vào ngăn trả đồ (dùng khi tủ không báo đóng cửa)")
        public JobView ready(@PathVariable UUID orderId) {
            laundry.confirmReady(orderId);
            return job(orderId);
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/picked-up")
        @Operation(summary = "Xác nhận khách đã nhận đồ (dùng khi tủ không báo đóng cửa), bắt buộc lý do")
        public JobView pickedUp(@PathVariable UUID orderId, @Valid @RequestBody RequiredReasonBody body) {
            laundry.confirmPickedUp(orderId, body.reason());
            return job(orderId);
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/open")
        @Operation(summary = "Kiosk lỗi: mở ngăn giúp khách gửi / nhận đồ, bắt buộc lý do")
        public OpenedView open(@PathVariable UUID orderId, @Valid @RequestBody RequiredReasonBody body) {
            LaundryService.Opened r = laundry.openForCustomer(orderId, body.reason());
            return new OpenedView(r.compartment(), r.commandId(), job(orderId));
        }

        private JobView job(UUID orderId) {
            return new JobView(views.view(find(orderId), false), laundryViews.view(orderId, false, true));
        }

        private Order find(UUID orderId) {
            return orders.findById(orderId).filter(o -> o.getService() == Order.Service.LAUNDRY)
                    .orElseThrow(() -> BusinessException.notFound("đơn giặt hộ"));
        }
    }

    // ==================================================================================
    // Bảng tủ đồ: mở một ngăn (Nhân viên, Chủ cửa hàng, Quản trị viên)
    // ==================================================================================

    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Quản lý tủ locker")
    public static class LockerCompartmentController {
        private final LaundryService laundry;

        public record OpenBody(@NotNull LaundryService.CompartmentAction action, @Size(max = 500) String reason) {
        }

        public record OpenedView(String compartment, UUID commandId) {
        }

        @PostMapping({"/api/staff/lockers/{lockerId}/compartments/{no}/open", "/api/admin/lockers/{lockerId}/compartments/{no}/open"})
        @Operation(summary = "Mở một ngăn: COLLECT (lấy đồ khách gửi), RETURN (cất đồ vào ngăn trả đồ), INSPECT (kiểm tra, "
                + "bắt buộc lý do). Gửi lệnh OPEN xuống tủ; đơn chỉ chuyển bước khi tủ báo đã mở rồi đóng cửa")
        public OpenedView open(@PathVariable UUID lockerId, @PathVariable int no, @Valid @RequestBody OpenBody body) {
            LaundryService.Opened r = laundry.openCompartment(lockerId, no, body.action(), body.reason());
            return new OpenedView(r.compartment(), r.commandId());
        }
    }

    // ==================================================================================
    // Chủ cửa hàng: bảng giá giặt hộ
    // ==================================================================================

    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Chủ cửa hàng · Bảng giá giặt hộ")
    public static class OwnerLaundryPriceController {
        private final LaundryPriceItemRepository priceItems;
        private final AuditService audit;

        public record CreateBody(@NotBlank @Pattern(regexp = "^[A-Z0-9_-]{1,30}$") String code,
                                 @NotBlank @Size(max = 120) String name, @NotNull LaundryPriceItem.Category category,
                                 @Min(1000) long unitPrice, @Min(0) @Max(999) int displayOrder,
                                 @NotBlank String reason) {
        }

        public record UpdateBody(@Size(max = 120) String name, @Min(1000) Long unitPrice, Boolean active,
                                 @Min(0) @Max(999) Integer displayOrder, @NotBlank String reason) {
        }

        @GetMapping("/api/owner/laundry/price-items")
        public List<CustomerLaundryController.PriceItemView> list() {
            return priceItems.findAllByOrderByCategoryAscDisplayOrderAscNameAsc().stream()
                    .map(CustomerLaundryController.PriceItemView::of).toList();
        }

        @PostMapping("/api/owner/laundry/price-items")
        @ResponseStatus(HttpStatus.CREATED)
        @Operation(summary = "Thêm mục giá: PER_KG (giá theo kg, chỉ một mục đang dùng: mục cũ tự ngừng), SPECIAL_ITEM, IRONING")
        @Transactional
        public CustomerLaundryController.PriceItemView create(@Valid @RequestBody CreateBody body) {
            String reason = Reasons.require(body.reason());
            if (priceItems.existsByCode(body.code())) throw new BusinessException(ErrorCode.CONFLICT, "Mã đã tồn tại");
            if (body.category() == LaundryPriceItem.Category.PER_KG) deactivateOtherPerKg(null);
            LaundryPriceItem p = new LaundryPriceItem();
            p.setCode(body.code());
            p.setName(body.name().strip());
            p.setCategory(body.category());
            p.setUnitPrice(body.unitPrice());
            p.setDisplayOrder(body.displayOrder());
            priceItems.saveAndFlush(p);
            audit.user("LAUNDRY_PRICE_CREATED", "laundry_price_item", p.getId().toString(), reason, null,
                    Map.of("code", p.getCode(), "category", p.getCategory(), "unitPrice", p.getUnitPrice()));
            return CustomerLaundryController.PriceItemView.of(p);
        }

        @PutMapping("/api/owner/laundry/price-items/{id}")
        @Operation(summary = "Sửa tên / giá / thứ tự, bật hoặc ngừng. Đơn đã đặt giữ giá lúc đặt")
        @Transactional
        public CustomerLaundryController.PriceItemView update(@PathVariable UUID id, @Valid @RequestBody UpdateBody body) {
            String reason = Reasons.require(body.reason());
            LaundryPriceItem p = priceItems.findById(id).orElseThrow(() -> BusinessException.notFound("mục bảng giá"));
            Map<String, Object> before = Map.of("name", p.getName(), "unitPrice", p.getUnitPrice(), "active", p.isActive());
            if (Boolean.TRUE.equals(body.active()) && !p.isActive() && p.getCategory() == LaundryPriceItem.Category.PER_KG) {
                deactivateOtherPerKg(p.getId());
            }
            if (body.name() != null && !body.name().isBlank()) p.setName(body.name().strip());
            if (body.unitPrice() != null) p.setUnitPrice(body.unitPrice());
            if (body.active() != null) p.setActive(body.active());
            if (body.displayOrder() != null) p.setDisplayOrder(body.displayOrder());
            priceItems.saveAndFlush(p);
            audit.user("LAUNDRY_PRICE_CHANGED", "laundry_price_item", id.toString(), reason, before,
                    Map.of("name", p.getName(), "unitPrice", p.getUnitPrice(), "active", p.isActive()));
            return CustomerLaundryController.PriceItemView.of(p);
        }

        private void deactivateOtherPerKg(UUID keep) {
            priceItems.findAllByOrderByCategoryAscDisplayOrderAscNameAsc().stream()
                    .filter(x -> x.getCategory() == LaundryPriceItem.Category.PER_KG && x.isActive()
                            && !x.getId().equals(keep))
                    .forEach(x -> {
                        x.setActive(false);
                        priceItems.saveAndFlush(x);
                    });
        }
    }

    // ==================================================================================
    // Ảnh và tình trạng đồ
    // ==================================================================================

    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Giặt hộ · Ảnh và tình trạng đồ")
    public static class LaundryPhotoController {
        private final LaundryPhotoService photos;
        private final com.laundry.attachment.AttachmentService attachments;
        private final LaundryViews laundryViews;

        public record ConditionBody(@Size(max = 1000) String conditionNote) {
        }

        @PostMapping(value = "/api/staff/laundry-jobs/{orderId}/photos",
                consumes = org.springframework.http.MediaType.MULTIPART_FORM_DATA_VALUE)
        @ResponseStatus(HttpStatus.CREATED)
        @Operation(summary = "Chụp ảnh đồ (≤ 10 MB, JPEG/PNG/WebP): INTAKE_PHOTO lúc nhận, DAMAGE_PHOTO hư hỏng / vết bẩn "
                + "có sẵn, ITEM_PHOTO món đặc biệt, RETURN_PHOTO đồ sạch lúc cất trả; kèm chú thích tùy chọn")
        public LaundryViews.PhotoView upload(@PathVariable UUID orderId, @RequestParam String purpose,
                                             @RequestParam(required = false) String note,
                                             @RequestParam org.springframework.web.multipart.MultipartFile file) {
            var a = photos.addPhoto(orderId, purpose, note, file);
            return new LaundryViews.PhotoView(a.getId(), a.getPurpose(), a.getNote(), a.getContentType(),
                    a.getCreatedAt(), attachments.directUrl(a));
        }

        @GetMapping("/api/staff/laundry-jobs/{orderId}/photos/{photoId}")
        @Operation(summary = "Nội dung ảnh (đĩa hoặc R2)")
        public org.springframework.http.ResponseEntity<org.springframework.core.io.Resource> staffPhoto(
                @PathVariable UUID orderId, @PathVariable UUID photoId) {
            return com.laundry.attachment.AttachmentController.stream(attachments,
                    photos.photoFor(orderId, photoId, null));
        }

        @org.springframework.web.bind.annotation.DeleteMapping("/api/staff/laundry-jobs/{orderId}/photos/{photoId}")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        @Operation(summary = "Xóa ảnh chụp nhầm: người chụp hoặc Chủ cửa hàng / Quản trị viên, bắt buộc lý do (ghi audit)")
        public void delete(@PathVariable UUID orderId, @PathVariable UUID photoId, @RequestParam String reason) {
            photos.deletePhoto(orderId, photoId, reason);
        }

        @PutMapping("/api/staff/laundry-jobs/{orderId}/condition")
        @Operation(summary = "Ghi tình trạng đồ lúc nhận (khách xem được và được báo); bỏ trống để xóa")
        public LaundryViews.LaundryView condition(@PathVariable UUID orderId, @Valid @RequestBody ConditionBody body) {
            photos.setCondition(orderId, body.conditionNote());
            return laundryViews.view(orderId, false, true);
        }

        @GetMapping("/api/laundry/orders/{orderId}/photos/{photoId}")
        @Operation(summary = "Khách xem ảnh đồ của đơn mình")
        public org.springframework.http.ResponseEntity<org.springframework.core.io.Resource> customerPhoto(
                @PathVariable UUID orderId, @PathVariable UUID photoId) {
            return com.laundry.attachment.AttachmentController.stream(attachments,
                    photos.photoFor(orderId, photoId, Actor.userId()));
        }
    }
}
