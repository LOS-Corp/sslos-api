package com.laundry.assisted;

import com.laundry.attachment.Attachment;
import com.laundry.audit.AuditService;
import com.laundry.common.Money;
import com.laundry.common.PageResponse;
import com.laundry.common.Reasons;
import com.laundry.common.Search;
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
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.data.domain.Page;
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
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class CreateBody {
            /** Chỉ còn để từ chối app / web bản cũ gửi giờ hẹn; bản mới bỏ trống. */
            private final Instant dropOffAt;
            private final boolean express;
            private final boolean ironingRequested;
            @Size(max = 500)
            private final String note;

            public CreateBody(Instant dropOffAt, boolean express, boolean ironingRequested, String note) {
                this.dropOffAt = dropOffAt;
                this.express = express;
                this.ironingRequested = ironingRequested;
                this.note = note;
            }
        }

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class PriceItemView {
            private final UUID id;
            private final String code;
            private final String name;
            private final LaundryPriceItem.Category category;
            private final long unitPrice;
            private final boolean active;
            private final int displayOrder;
            /** Giá cơ bản: tính khoản trả trước lúc đặt. */
            private final boolean base;

            public PriceItemView(UUID id, String code, String name, LaundryPriceItem.Category category, long unitPrice, boolean active, int displayOrder, boolean base) {
                this.id = id;
                this.code = code;
                this.name = name;
                this.category = category;
                this.unitPrice = unitPrice;
                this.active = active;
                this.displayOrder = displayOrder;
                this.base = base;
            }

            static PriceItemView of(LaundryPriceItem p) {
                return new PriceItemView(p.getId(), p.getCode(), p.getName(), p.getCategory(), p.getUnitPrice(),
                        p.isActive(), p.getDisplayOrder(), p.isBase());
            }
        }

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class LaundryInfo {
            private final boolean enabled;
            private final BigDecimal minWeightKg;
            private final BigDecimal weightStepKg;
            private final Long pricePerKg;
            private final Long minimumAmount;
            private final int standardHours;
            private final int expressHours;
            /** Phụ phí giặt nhanh cố định mỗi đơn (đ). */
            private final long expressFeeVnd;
            private final int dropOffWindowMinutes;
            private final int freeStorageHours;
            private final long storageFeePerDay;
            /** Số ngăn đặt được ngay: ngăn trống ở tủ đang kết nối. */
            private final int freeCompartments;
            /** Có tủ đang kết nối. False: mọi tủ mất kết nối, {@code freeCompartments} = 0. */
            private final boolean lockerOnline;
            private final List<PriceItemView> items;
            /** Làm hỏng / mất đồ: đền tối đa bấy nhiêu lần tiền giặt (cùng mức trần của phiếu bồi thường). */
            private final int compensationMultiplier;
            /** Khách khiếu nại được trong bấy nhiêu giờ sau khi nhận đồ; 0 = cửa hàng không đặt hạn. */
            private final int complaintWindowHours;

            public LaundryInfo(boolean enabled, BigDecimal minWeightKg, BigDecimal weightStepKg, Long pricePerKg, Long minimumAmount, int standardHours, int expressHours, long expressFeeVnd, int dropOffWindowMinutes, int freeStorageHours, long storageFeePerDay, int freeCompartments, boolean lockerOnline, List<PriceItemView> items, int compensationMultiplier, int complaintWindowHours) {
                this.compensationMultiplier = compensationMultiplier;
                this.complaintWindowHours = complaintWindowHours;
                this.enabled = enabled;
                this.minWeightKg = minWeightKg;
                this.weightStepKg = weightStepKg;
                this.pricePerKg = pricePerKg;
                this.minimumAmount = minimumAmount;
                this.standardHours = standardHours;
                this.expressHours = expressHours;
                this.expressFeeVnd = expressFeeVnd;
                this.dropOffWindowMinutes = dropOffWindowMinutes;
                this.freeStorageHours = freeStorageHours;
                this.storageFeePerDay = storageFeePerDay;
                this.freeCompartments = freeCompartments;
                this.lockerOnline = lockerOnline;
                this.items = items;
            }
        }

        @GetMapping("/api/public/laundry")
        @Operation(summary = "Bảng giá và quy định giặt hộ, số ngăn tủ còn trống")
        public LaundryInfo info() {
            StoreSettings s = store.settings();
            List<LaundryPriceItem> active = priceItems.findByActiveTrueOrderByCategoryAscDisplayOrderAscNameAsc();
            // Giá theo kg hiển thị và khoản trả trước: giá cơ bản.
            LaundryPriceItem base = laundry.basePrice();
            Long perKg = base == null ? null : base.getUnitPrice();
            List<PriceItemView> itemViews = new ArrayList<>();
            for (LaundryPriceItem p : active) {
                itemViews.add(PriceItemView.of(p));
            }
            return new LaundryInfo(s.isLaundryServiceEnabled() && perKg != null, s.getLaundryMinWeightKg(),
                    s.getLaundryWeightStepKg(), perKg,
                    perKg == null ? null : LaundryPricing.minimumAmount(s.getLaundryMinWeightKg(), perKg, 0),
                    s.getLaundryStandardHours(), s.getLaundryExpressHours(), s.getLaundryExpressFeeVnd(),
                    s.getLaundryDropOffWindowMinutes(), s.getLaundryFreeStorageHours(), s.getLaundryStorageFeePerDay(),
                    allocator.freeCount(), allocator.anyLockerOnline(), itemViews,
                    Math.max(1, s.getLaundryCompensationMultiplier()), s.getLaundryComplaintWindowHours());
        }

        @PostMapping("/api/laundry/orders")
        @ResponseStatus(HttpStatus.CREATED)
        @Operation(summary = "Đặt giặt hộ gửi ngay: giữ một ngăn ở tủ đang kết nối (không nhận hẹn giờ), giữ chỗ 5 phút để trả "
                + "tiền mức tối thiểu qua POST /api/orders/{id}/payments. Vé gửi đồ nằm ở order.laundry.tickets")
        public OrderViews.OrderView create(@Valid @RequestBody CreateBody body) {
            laundry.requireDropOffNow(body.getDropOffAt());
            Order o = laundry.create(Actor.userId(), body.isExpress(), body.isIroningRequested(), body.getNote());
            return views.view(o, true);
        }

        /** Kết quả khách tự mở ngăn. {@code compartment} có thể khác ngăn lúc đặt: ngăn cũ không dùng được thì đổi ngăn. */
        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class LockerOpenView {
            private final LaundryService.LockerOutcome outcome;
            private final String message;
            private final LockerAssignment.Purpose purpose;
            private final String compartment;
            private final OrderViews.OrderView order;

            public LockerOpenView(LaundryService.LockerOutcome outcome, String message, LockerAssignment.Purpose purpose,
                                  String compartment, OrderViews.OrderView order) {
                this.outcome = outcome;
                this.message = message;
                this.purpose = purpose;
                this.compartment = compartment;
                this.order = order;
            }
        }

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class LockerConfirmBody {
            @NotNull
            private final LockerAssignment.Purpose purpose;

            public LockerConfirmBody(LockerAssignment.Purpose purpose) {
                this.purpose = purpose;
            }
        }

        @PostMapping("/api/laundry/orders/{id}/locker/open")
        @Operation(summary = "Khách đứng trước tủ tự mở ngăn gửi / nhận đồ của đơn mình, không cần kiosk. Chỉ mở khi outcome = "
                + "OPENED; gọi lại để mở lại (cách ít nhất 5 giây)")
        public LockerOpenView openLocker(@PathVariable UUID id) {
            LaundryService.LockerScan r = laundry.openByCustomer(Actor.userId(), id);
            return new LockerOpenView(r.getOutcome(), r.getMessage(), r.getPurpose(), r.getCompartment(),
                    views.view(r.getOrder(), true));
        }

        @PostMapping("/api/laundry/orders/{id}/locker/confirm")
        @Operation(summary = "Khách bấm đã bỏ đồ (DROP_OFF) / đã lấy hết đồ (PICK_UP) và đóng cửa, trong 15 phút sau khi ngăn mở")
        public OrderViews.OrderView confirmLocker(@PathVariable UUID id, @Valid @RequestBody LockerConfirmBody body) {
            return views.view(laundry.confirmByCustomer(Actor.userId(), id, body.getPurpose()), true);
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

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class ScanBody {
            private final String ticketToken;
            private final String orderCode;
            private final String phoneLast4;
            /** Mã mở tủ 6 số của vé (nhập tay khi không quét được QR). */
            private final String otp;

            public ScanBody(String ticketToken, String orderCode, String phoneLast4, String otp) {
                this.ticketToken = ticketToken;
                this.orderCode = orderCode;
                this.phoneLast4 = phoneLast4;
                this.otp = otp;
            }
        }

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class ConfirmBody {
            @NotNull
            private final UUID orderId;
            @NotNull
            private final LockerAssignment.Purpose purpose;

            public ConfirmBody(UUID orderId, LockerAssignment.Purpose purpose) {
                this.orderId = orderId;
                this.purpose = purpose;
            }
        }

        @PostMapping("/api/kiosk/locker/confirm")
        @Operation(summary = "Khách bấm trên kiosk: đã bỏ đồ và đóng cửa (DROP_OFF) / đã lấy đồ và đóng cửa (PICK_UP), "
                + "trong 15 phút sau khi ngăn mở. Tủ đang kết nối và công tắc cửa ngăn đã từng báo đóng thì đối chiếu trạng "
                + "thái ngăn: còn mở khóa chưa kéo cửa, cửa còn mở, hoặc đã khóa lại mà không thấy cửa được kéo ra → ORDER_STATE")
        public OrderViews.OrderView confirm(@Valid @RequestBody ConfirmBody body) {
            laundry.confirmAtKiosk(body.getOrderId(), body.getPurpose());
            // Kèm mã trang theo dõi: kiosk hiện QR để khách theo dõi đơn trên điện thoại.
            return views.kiosk(laundry.order(body.getOrderId()));
        }

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class BookBody {
            @NotBlank
            @Size(max = 20)
            private final String phone;
            private final boolean express;
            private final boolean ironingRequested;
            @Size(max = 500)
            private final String note;

            public BookBody(String phone, boolean express, boolean ironingRequested, String note) {
                this.phone = phone;
                this.express = express;
                this.ironingRequested = ironingRequested;
                this.note = note;
            }
        }

        /** {@code compartment}: ngăn sẽ tự mở khi tiền về. */
        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class BookingView {
            private final OrderViews.OrderView order;
            private final OrderViews.IntentView payment;
            private final String compartment;

            public BookingView(OrderViews.OrderView order, OrderViews.IntentView payment, String compartment) {
                this.order = order;
                this.payment = payment;
                this.compartment = compartment;
            }
        }

        @PostMapping("/api/kiosk/laundry")
        @ResponseStatus(HttpStatus.CREATED)
        @Operation(summary = "Gửi giặt hộ ngay tại kiosk: SĐT bắt buộc (nhận đồ bằng mã đơn + 4 số cuối), giữ một ngăn, "
                + "QR trả mức tối thiểu trong 5 phút; tiền về thì ngăn tự mở để bỏ đồ")
        public BookingView book(@Valid @RequestBody BookBody body) {
            LaundryService.KioskBooking b = laundry.createAtKiosk(Actor.kiosk().getId(), body.getPhone(), body.isExpress(),
                    body.isIroningRequested(), body.getNote());
            return new BookingView(views.kiosk(b.getOrder()), OrderViews.IntentView.of(b.getIntent()), b.getCompartment());
        }

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class ScanView {
            private final LaundryService.LockerOutcome outcome;
            private final String message;
            private final LockerAssignment.Purpose purpose;
            private final String compartment;
            private final Instant until;
            private final OrderViews.OrderView order;
            private final OrderViews.IntentView payment;

            public ScanView(LaundryService.LockerOutcome outcome, String message, LockerAssignment.Purpose purpose, String compartment, Instant until, OrderViews.OrderView order, OrderViews.IntentView payment) {
                this.outcome = outcome;
                this.message = message;
                this.purpose = purpose;
                this.compartment = compartment;
                this.until = until;
                this.order = order;
                this.payment = payment;
            }
        }

        @PostMapping("/api/kiosk/payments/{intentId}/leave")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        @Operation(summary = "Khách rời màn trả nốt giặt hộ (Để sau, hết giờ chờ): hủy phiếu thu kiosk đang chờ, tiền về sau đó "
                + "không mở ngăn; gọi lại hoặc phiếu đã trả thì không làm gì")
        public void leavePayment(@PathVariable UUID intentId) {
            laundry.leftPayScreen(Actor.kiosk().getId(), intentId);
        }

        @PostMapping("/api/kiosk/locker/scan")
        @Operation(summary = "Quét vé locker (gửi / nhận đồ giặt hộ), nhập mã mở tủ 6 số (otp) hoặc mã đơn + 4 số cuối SĐT: "
                + "mở đúng ngăn tủ; nhận đồ mà còn thiếu tiền thì trả QR, tiền về đủ thì ngăn tự mở. Mã mở tủ sai 5 lần "
                + "trong 10 phút ở một kiosk thì kiosk đó bị khóa nhập mã mở tủ 10 phút; mã đơn sai 5 lần thì chỉ mã đơn đó bị "
                + "khóa 10 phút (TOO_MANY_REQUESTS); quét QR không bị chặn")
        public ScanView scan(@RequestBody ScanBody body) {
            LaundryService.LockerScan r = laundry.scan(Actor.kiosk().getId(), body.getTicketToken(), body.getOrderCode(),
                    body.getPhoneLast4(), body.getOtp());
            // Đơn chưa xong: kèm mã trang theo dõi, khách vãng lai quét QR xem tiếp trên điện thoại (HT4-02).
            boolean unfinished = r.getOutcome() == LaundryService.LockerOutcome.NOT_READY;
            return new ScanView(r.getOutcome(), r.getMessage(), r.getPurpose(), r.getCompartment(), r.getUntil(),
                    unfinished ? views.kiosk(r.getOrder()) : views.view(r.getOrder(), false), OrderViews.IntentView.of(r.getPayment()));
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

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class ReasonBody {
            @Size(max = 500)
            private final String reason;

            public ReasonBody(String reason) {
                this.reason = reason;
            }
        }

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class RequiredReasonBody {
            @NotBlank
            private final String reason;

            public RequiredReasonBody(String reason) {
                this.reason = reason;
            }
        }

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class QuoteBody {
            /** Tổng khối lượng cân được (ghi nhận); bỏ trống thì lấy tổng các nhóm theo kg. */
            @DecimalMin("0.1")
            private final BigDecimal measuredWeightKg;
            private final List<@Valid QuoteItemBody> items;
            private final List<@Size(max = 200) String> rejectedItems;
            @Size(max = 1000)
            private final String note;
            /** Phiên bản đơn lúc mở form (LaundryView.version); đơn đã đổi thì 409 (UAT A7a). Bỏ trống: không kiểm. */
            private final Long expectedVersion;

            public QuoteBody(BigDecimal measuredWeightKg, List<@Valid QuoteItemBody> items, List<@Size(max = 200) String> rejectedItems, String note, Long expectedVersion) {
                this.expectedVersion = expectedVersion;
                this.measuredWeightKg = measuredWeightKg;
                this.items = items;
                this.rejectedItems = rejectedItems;
                this.note = note;
            }
        }

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class QuoteItemBody {
            @NotNull
            private final UUID priceItemId;
            @NotNull
            @DecimalMin("0.01")
            private final BigDecimal quantity;

            public QuoteItemBody(UUID priceItemId, BigDecimal quantity) {
                this.priceItemId = priceItemId;
                this.quantity = quantity;
            }
        }

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class ProgressBody {
            @NotNull
            private final LaundryJob.Step step;

            public ProgressBody(LaundryJob.Step step) {
                this.step = step;
            }
        }

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class JobView {
            private final OrderViews.OrderView order;
            private final LaundryViews.LaundryView laundry;

            public JobView(OrderViews.OrderView order, LaundryViews.LaundryView laundry) {
                this.order = order;
                this.laundry = laundry;
            }
        }

        /** Phần đơn của một dòng danh sách: cùng tên và giá trị với {@link OrderViews.OrderView}. */
        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class OrderRow {
            private final UUID id;
            private final String code;
            private final Order.Status status;
            private final OrderViews.CustomerView customer;
            private final long paidAmount;
            private final long totalAmount;

            public OrderRow(UUID id, String code, Order.Status status, OrderViews.CustomerView customer, long paidAmount, long totalAmount) {
                this.id = id;
                this.code = code;
                this.status = status;
                this.customer = customer;
                this.paidAmount = paidAmount;
                this.totalAmount = totalAmount;
            }
        }

        /** Một dòng danh sách, chỉ các trường danh sách hiện; đủ dữ liệu của đơn thì đọc GET /api/staff/laundry-jobs/{orderId}. */
        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class JobRow {
            private final OrderRow order;
            private final LaundryViews.LaundryRow laundry;

            public JobRow(OrderRow order, LaundryViews.LaundryRow laundry) {
                this.order = order;
                this.laundry = laundry;
            }
        }

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class DetailView {
            private final OrderViews.OrderView order;
            private final LaundryViews.LaundryView laundry;
            private final List<OrderEventLog.EventView> history;

            public DetailView(OrderViews.OrderView order, LaundryViews.LaundryView laundry, List<OrderEventLog.EventView> history) {
                this.order = order;
                this.laundry = laundry;
                this.history = history;
            }
        }

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class OpenedView {
            private final String compartment;
            private final UUID commandId;
            private final JobView job;

            public OpenedView(String compartment, UUID commandId, JobView job) {
                this.compartment = compartment;
                this.commandId = commandId;
                this.job = job;
            }
        }

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class AttentionItem {
            private final UUID orderId;
            private final String code;
            private final LaundryJob.Stage stage;
            private final String problem;
            private final Instant since;
            private final OrderViews.CustomerView customer;

            public AttentionItem(UUID orderId, String code, LaundryJob.Stage stage, String problem, Instant since, OrderViews.CustomerView customer) {
                this.customer = customer;
                this.orderId = orderId;
                this.code = code;
                this.stage = stage;
                this.problem = problem;
                this.since = since;
            }
        }

        @GetMapping("/api/staff/laundry-jobs")
        @Operation(summary = "Đơn giặt hộ, lọc theo giai đoạn (bỏ trống = mọi đơn); q = mã đơn hoặc số điện thoại khách, đúng 4 chữ số là 4 số cuối. "
                + "Mỗi dòng chỉ có các trường danh sách hiện")
        @Transactional(readOnly = true)
        public PageResponse<JobRow> list(@RequestParam(required = false) List<LaundryJob.Stage> stage,
                                          @RequestParam(required = false) String q,
                                          @RequestParam(defaultValue = "0") int page,
                                          @RequestParam(defaultValue = "30") int size) {
            PageRequest req = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100));
            boolean everyStage = stage == null || stage.isEmpty();
            Page<LaundryJob> result = q != null && !q.isBlank()
                    ? jobs.search(everyStage ? EnumSet.allOf(LaundryJob.Stage.class) : stage, Search.code(q), Search.phoneLike(q), req)
                    : everyStage ? jobs.findAllByOrderByCreatedAtDesc(req) : jobs.findByStageInOrderByCreatedAtDesc(stage, req);
            Map<UUID, LaundryViews.LaundryRow> laundryRows = laundryViews.rows(result.getContent());
            List<Order> found = orders.findAllById(laundryRows.keySet());
            Map<UUID, OrderViews.CustomerView> customers = views.customers(found);
            Map<UUID, OrderRow> orderRows = new HashMap<>();
            for (Order o : found) {
                orderRows.put(o.getId(), new OrderRow(o.getId(), o.getCode(), o.getStatus(), customers.get(o.getId()),
                        o.getPaidAmount(), o.getTotalAmount()));
            }
            return PageResponse.of(result, j -> new JobRow(orderRows.get(j.getOrderId()), laundryRows.get(j.getOrderId())));
        }

        @GetMapping("/api/staff/laundry-jobs/attention")
        @Operation(summary = "Đơn giặt hộ cần xử lý: đồ gửi chưa lấy quá lâu, trễ hạn trả, đồ để trong tủ quá thời gian lưu")
        @Transactional(readOnly = true)
        public List<AttentionItem> attention() {
            Instant now = clock.instant();
            List<AttentionItem> out = new ArrayList<>();
            // Đã mở ngăn gửi đồ mà tủ chưa ghi nhận khách bỏ đồ (công tắc cửa lỗi, khách chưa xác nhận).
            for (LaundryJob j : jobs.findByStageIn(EnumSet.of(LaundryJob.Stage.AWAITING_DROP_OFF))) {
                Optional<LockerAssignment> found = assignments.findFirstByOrderIdAndPurposeAndActiveTrue(j.getOrderId(),
                        LockerAssignment.Purpose.DROP_OFF);
                if (!found.isPresent()) {
                    continue;
                }
                LockerAssignment a = found.get();
                boolean openedLongAgo = a.getOpenCount() > 0 && a.getLastOpenedAt() != null
                        && a.getLastOpenedAt().plus(OPENED_ATTENTION).isBefore(now);
                if (openedLongAgo) {
                    out.add(attentionItem(j, "Đã mở ngăn nhưng tủ chưa ghi nhận khách bỏ đồ: kiểm tra ngăn rồi xác nhận",
                            a.getLastOpenedAt()));
                    continue;
                }
                Instant fault = laundry.lockerFaultAt(j.getOrderId());
                if (fault != null) {
                    out.add(attentionItem(j, "Khách tới gửi đồ nhưng tủ không mở được: liên hệ khách để nhận đồ tại quầy hoặc hủy đơn", fault));
                }
            }
            for (LaundryJob j : jobs.findByStageIn(EnumSet.of(LaundryJob.Stage.DROPPED_OFF, LaundryJob.Stage.RECEIVED,
                    LaundryJob.Stage.QUOTED, LaundryJob.Stage.PROCESSING, LaundryJob.Stage.READY))) {
                if (j.getStage() == LaundryJob.Stage.DROPPED_OFF && j.getDroppedOffAt() != null
                        && j.getDroppedOffAt().plus(COLLECT_ATTENTION).isBefore(now)) {
                    out.add(attentionItem(j, "Đồ đã gửi vào tủ, chưa lấy đi giặt",
                            j.getDroppedOffAt()));
                } else if (j.getStage() != LaundryJob.Stage.READY && j.getDueAt() != null && j.getDueAt().isBefore(now)) {
                    out.add(attentionItem(j, "Trễ hạn trả đồ", j.getDueAt()));
                } else if (j.getStage() == LaundryJob.Stage.READY && j.getFreeStorageUntil() != null
                        && j.getFreeStorageUntil().isBefore(now)) {
                    out.add(attentionItem(j, "Đồ để trong tủ quá thời gian lưu miễn phí", j.getFreeStorageUntil()));
                }
            }
            Collections.sort(out, new Comparator<AttentionItem>() {
                @Override
                public int compare(AttentionItem x, AttentionItem y) {
                    return x.getSince().compareTo(y.getSince());
                }
            });
            return out;
        }

        /** Một việc cần xử lý kèm mã đơn (không tìm thấy thì "?") và khách của đơn. */
        private AttentionItem attentionItem(LaundryJob j, String problem, Instant since) {
            Order o = orders.findById(j.getOrderId()).orElse(null);
            return new AttentionItem(j.getOrderId(), o == null || o.getCode() == null ? "?" : o.getCode(), j.getStage(), problem, since,
                    o == null ? null : views.customer(o));
        }

        @GetMapping("/api/staff/laundry-jobs/{orderId}")
        public DetailView get(@PathVariable UUID orderId) {
            Order o = find(orderId);
            return new DetailView(views.staff(o), laundryViews.view(orderId, false, true), events.history(orderId, true));
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/collect")
        @Operation(summary = "Mở ngăn gửi đồ để lấy đồ đi giặt; đóng cửa xong đơn chuyển RECEIVED")
        public OpenedView collect(@PathVariable UUID orderId, @Valid @RequestBody(required = false) ReasonBody body) {
            LaundryService.Opened r = laundry.collect(orderId, body == null ? null : body.getReason());
            laundry.noteStandIn(orderId);
            return new OpenedView(r.getCompartment(), r.getCommandId(), job(orderId));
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
            laundry.confirmDroppedOff(orderId, body.getReason());
            laundry.noteStandIn(orderId);
            return job(orderId);
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/remind")
        @Operation(summary = "Nhắc lại khách tới nhận đồ (đồ đã cất vào tủ)")
        public JobView remind(@PathVariable UUID orderId) {
            laundry.remindPickUp(orderId);
            laundry.noteStandIn(orderId);
            return job(orderId);
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/receive")
        @Operation(summary = "Xác nhận đã lấy đồ khỏi tủ (dùng khi tủ không báo đóng cửa)")
        public JobView receive(@PathVariable UUID orderId) {
            laundry.receive(orderId);
            laundry.noteStandIn(orderId);
            return job(orderId);
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/quote")
        @Operation(summary = "Phân loại và cân từng nhóm (theo kg / chiếc / bộ), ủi, món không nhận giặt; báo giá cuối cho khách")
        public JobView quote(@PathVariable UUID orderId, @Valid @RequestBody QuoteBody body) {
            List<LaundryService.QuoteItem> items;
            if (body.getItems() == null) {
                items = List.of();
            } else {
                items = new ArrayList<>();
                for (QuoteItemBody i : body.getItems()) {
                    items.add(new LaundryService.QuoteItem(i.getPriceItemId(), i.getQuantity()));
                }
            }
            laundry.quote(orderId, body.getMeasuredWeightKg(), items, body.getRejectedItems(), body.getNote(), body.getExpectedVersion());
            laundry.noteStandIn(orderId);
            return job(orderId);
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/progress")
        @Operation(summary = "Cập nhật bước: WASHING (đang giặt), DRYING (đang sấy), FOLDING (đang gấp)")
        public JobView progress(@PathVariable UUID orderId, @Valid @RequestBody ProgressBody body) {
            laundry.progress(orderId, body.getStep());
            laundry.noteStandIn(orderId);
            return job(orderId);
        }

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class MachineRunBody {
            @NotNull
            private final LaundryJob.Step step;
            @NotNull
            private final UUID machineId;

            public MachineRunBody(LaundryJob.Step step, UUID machineId) {
                this.step = step;
                this.machineId = machineId;
            }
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
            machineRuns.start(orderId, body.getStep(), body.getMachineId());
            laundry.noteStandIn(orderId);
            return job(orderId);
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/machine-runs/{runId}/cancel")
        @Operation(summary = "Hủy một lượt chạy máy đang mở (thu hồi quyền chạy / dừng máy), bắt buộc lý do")
        public JobView cancelMachine(@PathVariable UUID orderId, @PathVariable UUID runId,
                                     @Valid @RequestBody RequiredReasonBody body) {
            machineRuns.cancel(orderId, runId, body.getReason());
            laundry.noteStandIn(orderId);
            return job(orderId);
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/machine-runs/{runId}/done")
        @Operation(summary = "Hoàn thành một mẻ đang chạy: tắt máy (STOP) nếu máy còn kết nối và ghi nhận mẻ đã xong")
        public JobView machineDone(@PathVariable UUID orderId, @PathVariable UUID runId) {
            machineRuns.confirmDone(orderId, runId);
            laundry.noteStandIn(orderId);
            return job(orderId);
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/return")
        @Operation(summary = "Giữ ngăn trả đồ (vé nhận đồ) và mở ngăn để cất đồ sạch; đóng cửa xong đơn READY, báo khách")
        public OpenedView stockReturn(@PathVariable UUID orderId, @Valid @RequestBody(required = false) ReasonBody body) {
            LaundryService.Opened r = laundry.stockReturn(orderId, body == null ? null : body.getReason());
            laundry.noteStandIn(orderId);
            return new OpenedView(r.getCompartment(), r.getCommandId(), job(orderId));
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/ready")
        @Operation(summary = "Xác nhận đã cất đồ vào ngăn trả đồ (dùng khi tủ không báo đóng cửa)")
        public JobView ready(@PathVariable UUID orderId) {
            laundry.confirmReady(orderId);
            laundry.noteStandIn(orderId);
            return job(orderId);
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/picked-up")
        @Operation(summary = "Xác nhận khách đã nhận đồ (dùng khi tủ không báo đóng cửa), bắt buộc lý do")
        public JobView pickedUp(@PathVariable UUID orderId, @Valid @RequestBody RequiredReasonBody body) {
            laundry.confirmPickedUp(orderId, body.getReason());
            laundry.noteStandIn(orderId);
            return job(orderId);
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/unclaimed")
        @Operation(summary = "Quá hạn lưu miễn phí: đã chuyển đồ ra kho, bắt buộc lý do. Nhả ngăn, dừng phí; khách nhận đồ từ nhân viên")
        public JobView unclaimed(@PathVariable UUID orderId, @Valid @RequestBody RequiredReasonBody body) {
            laundry.markUnclaimed(orderId, body.getReason());
            laundry.noteStandIn(orderId);
            return job(orderId);
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/open-for-storage")
        @Operation(summary = "Quá hạn lưu miễn phí: mở ngăn để lấy đồ ra trước khi chuyển kho. Không đổi bước của đơn")
        public OpenedView openForStorage(@PathVariable UUID orderId) {
            LaundryService.Opened r = laundry.openForStorage(orderId);
            laundry.noteStandIn(orderId);
            return new OpenedView(r.getCompartment(), r.getCommandId(), job(orderId));
        }

        @GetMapping("/api/staff/laundry-jobs/{orderId}/price-items")
        @Operation(summary = "Bảng giá đơn giữ từ lúc đặt, dùng để báo giá")
        public List<CustomerLaundryController.PriceItemView> priceItems(@PathVariable UUID orderId) {
            find(orderId);
            List<CustomerLaundryController.PriceItemView> result = new ArrayList<>();
            for (LaundryPriceItem p : laundry.pricesOf(orderId)) {
                result.add(CustomerLaundryController.PriceItemView.of(p));
            }
            return result;
        }

        @PostMapping("/api/staff/laundry-jobs/{orderId}/open")
        @Operation(summary = "Kiosk lỗi: mở ngăn giúp khách gửi / nhận đồ, bắt buộc lý do")
        public OpenedView open(@PathVariable UUID orderId, @Valid @RequestBody RequiredReasonBody body) {
            LaundryService.Opened r = laundry.openForCustomer(orderId, body.getReason());
            laundry.noteStandIn(orderId);
            return new OpenedView(r.getCompartment(), r.getCommandId(), job(orderId));
        }

        /** UAT OWN-06: kèm tên / số điện thoại khách như màn Đơn hàng. */
        private JobView job(UUID orderId) {
            return new JobView(views.staff(find(orderId)), laundryViews.view(orderId, false, true));
        }

        private Order find(UUID orderId) {
            Optional<Order> found = orders.findById(orderId);
            if (!found.isPresent() || found.get().getService() != Order.Service.LAUNDRY) {
                throw BusinessException.notFound("đơn giặt hộ");
            }
            return found.get();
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

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class OpenBody {
            @NotNull
            private final LaundryService.CompartmentAction action;
            @Size(max = 500)
            private final String reason;

            public OpenBody(LaundryService.CompartmentAction action, String reason) {
                this.action = action;
                this.reason = reason;
            }
        }

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class OpenedView {
            private final String compartment;
            private final UUID commandId;

            public OpenedView(String compartment, UUID commandId) {
                this.compartment = compartment;
                this.commandId = commandId;
            }
        }

        @PostMapping("/api/staff/lockers/{lockerId}/compartments/{no}/open")
        @Operation(summary = "Mở một ngăn: COLLECT (lấy đồ khách gửi), RETURN (cất đồ vào ngăn trả đồ), INSPECT (kiểm tra, "
                + "bắt buộc lý do). Gửi lệnh OPEN xuống tủ; đơn chỉ chuyển bước khi tủ báo đã mở rồi đóng cửa")
        public OpenedView open(@PathVariable UUID lockerId, @PathVariable int no, @Valid @RequestBody OpenBody body) {
            LaundryService.Opened r = laundry.openCompartment(lockerId, no, body.getAction(), body.getReason());
            return new OpenedView(r.getCompartment(), r.getCommandId());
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

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class CreateBody {
            @NotBlank
            @Pattern(regexp = "^[A-Z0-9_-]{1,30}$")
            private final String code;
            @NotBlank
            @Size(max = 120)
            private final String name;
            @NotNull
            private final LaundryPriceItem.Category category;
            @Min(1000)
            @Max(value = Money.MAX_UNIT_PRICE_VND, message = Money.MAX_UNIT_PRICE_MESSAGE)
            private final long unitPrice;
            @Min(0)
            @Max(999)
            private final int displayOrder;
            /** Đặt làm giá cơ bản (chỉ nhóm theo kg); mục cơ bản cũ tự bỏ đánh dấu. */
            private final boolean base;
            @NotBlank
            private final String reason;

            public CreateBody(String code, String name, LaundryPriceItem.Category category, long unitPrice, int displayOrder, boolean base, String reason) {
                this.code = code;
                this.name = name;
                this.category = category;
                this.unitPrice = unitPrice;
                this.displayOrder = displayOrder;
                this.base = base;
                this.reason = reason;
            }
        }

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class UpdateBody {
            @Size(max = 120)
            private final String name;
            @Min(1000)
            @Max(value = Money.MAX_UNIT_PRICE_VND, message = Money.MAX_UNIT_PRICE_MESSAGE)
            private final Long unitPrice;
            private final Boolean active;
            @Min(0)
            @Max(999)
            private final Integer displayOrder;
            /** true: đặt làm giá cơ bản (chỉ nhóm theo kg). */
            private final Boolean base;
            @NotBlank
            private final String reason;

            public UpdateBody(String name, Long unitPrice, Boolean active, Integer displayOrder, Boolean base, String reason) {
                this.name = name;
                this.unitPrice = unitPrice;
                this.active = active;
                this.displayOrder = displayOrder;
                this.base = base;
                this.reason = reason;
            }
        }

        @GetMapping("/api/owner/laundry/price-items")
        public List<CustomerLaundryController.PriceItemView> list() {
            List<LaundryPriceItem> all = priceItems.findAllByOrderByCategoryAscDisplayOrderAscNameAsc();
            List<CustomerLaundryController.PriceItemView> result = new ArrayList<>();
            for (LaundryPriceItem p : all) {
                result.add(CustomerLaundryController.PriceItemView.of(p));
            }
            return result;
        }

        @PostMapping("/api/owner/laundry/price-items")
        @ResponseStatus(HttpStatus.CREATED)
        @Operation(summary = "Thêm mục giá: PER_KG (theo kg), SPECIAL_ITEM (theo chiếc), PER_SET (theo bộ), IRONING (ủi)")
        @Transactional
        public CustomerLaundryController.PriceItemView create(@Valid @RequestBody CreateBody body) {
            String reason = Reasons.require(body.getReason());
            if (priceItems.existsByCode(body.getCode())) throw new BusinessException(ErrorCode.CONFLICT, "Mã đã tồn tại");
            if (body.isBase() && body.getCategory() != LaundryPriceItem.Category.PER_KG) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Chỉ nhóm tính theo kg mới làm giá cơ bản được");
            }
            if (body.isBase()) clearBase(null);
            LaundryPriceItem p = new LaundryPriceItem();
            p.setCode(body.getCode());
            p.setName(body.getName().strip());
            p.setCategory(body.getCategory());
            p.setUnitPrice(body.getUnitPrice());
            p.setDisplayOrder(body.getDisplayOrder());
            p.setBase(body.isBase());
            priceItems.saveAndFlush(p);
            audit.user("LAUNDRY_PRICE_CREATED", "laundry_price_item", p.getId().toString(), reason, null,
                    Map.of("code", p.getCode(), "category", p.getCategory(), "unitPrice", p.getUnitPrice()));
            return CustomerLaundryController.PriceItemView.of(p);
        }

        @PutMapping("/api/owner/laundry/price-items/{id}")
        @Operation(summary = "Sửa tên / giá / thứ tự, bật hoặc ngừng. Đơn đã đặt giữ giá lúc đặt")
        @Transactional
        public CustomerLaundryController.PriceItemView update(@PathVariable UUID id, @Valid @RequestBody UpdateBody body) {
            String reason = Reasons.require(body.getReason());
            Optional<LaundryPriceItem> found = priceItems.findById(id);
            if (!found.isPresent()) {
                throw BusinessException.notFound("mục bảng giá");
            }
            LaundryPriceItem p = found.get();
            Map<String, Object> before = Map.of("name", p.getName(), "unitPrice", p.getUnitPrice(), "active", p.isActive(),
                    "base", p.isBase());
            boolean makeBase = Boolean.TRUE.equals(body.getBase()) && !p.isBase();
            if (makeBase && p.getCategory() != LaundryPriceItem.Category.PER_KG) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Chỉ nhóm tính theo kg mới làm giá cơ bản được");
            }
            if (makeBase) clearBase(p.getId());
            if (body.getName() != null && !body.getName().isBlank()) p.setName(body.getName().strip());
            if (body.getUnitPrice() != null) p.setUnitPrice(body.getUnitPrice());
            if (body.getActive() != null) p.setActive(body.getActive());
            if (body.getDisplayOrder() != null) p.setDisplayOrder(body.getDisplayOrder());
            if (makeBase) p.setBase(true);
            priceItems.saveAndFlush(p);
            audit.user("LAUNDRY_PRICE_CHANGED", "laundry_price_item", id.toString(), reason, before,
                    Map.of("name", p.getName(), "unitPrice", p.getUnitPrice(), "active", p.isActive(), "base", p.isBase()));
            return CustomerLaundryController.PriceItemView.of(p);
        }

        /** Bỏ đánh dấu giá cơ bản của mục khác {@code keep} (chỉ một giá cơ bản). */
        private void clearBase(UUID keep) {
            List<LaundryPriceItem> bases = priceItems.findByBaseTrue();
            for (LaundryPriceItem x : bases) {
                if (!x.getId().equals(keep)) {
                    x.setBase(false);
                    priceItems.saveAndFlush(x);
                }
            }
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

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class ConditionBody {
            @Size(max = 1000)
            private final String conditionNote;
            /** Phiên bản đơn lúc mở ô ghi tình trạng; đơn đã đổi thì 409 (UAT A7a). */
            private final Long expectedVersion;

            public ConditionBody(String conditionNote, Long expectedVersion) {
                this.expectedVersion = expectedVersion;
                this.conditionNote = conditionNote;
            }
        }

        @PostMapping(value = "/api/staff/laundry-jobs/{orderId}/photos",
                consumes = org.springframework.http.MediaType.MULTIPART_FORM_DATA_VALUE)
        @ResponseStatus(HttpStatus.CREATED)
        @Operation(summary = "Chụp ảnh đồ (≤ 10 MB, JPEG/PNG/WebP): INTAKE_PHOTO lúc nhận, DAMAGE_PHOTO hư hỏng / vết bẩn "
                + "có sẵn, ITEM_PHOTO món đặc biệt, RETURN_PHOTO đồ sạch lúc cất trả; kèm chú thích tùy chọn")
        public LaundryViews.PhotoView upload(@PathVariable UUID orderId, @RequestParam String purpose,
                                             @RequestParam(required = false) String note,
                                             @RequestParam org.springframework.web.multipart.MultipartFile file) {
            Attachment a = photos.addPhoto(orderId, purpose, note, file);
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
            photos.setCondition(orderId, body.getConditionNote(), body.getExpectedVersion());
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
