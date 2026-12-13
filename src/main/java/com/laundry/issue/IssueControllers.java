package com.laundry.issue;

import com.laundry.audit.AuditLog;
import com.laundry.audit.AuditLogRepository;
import com.laundry.audit.AuditService;
import com.laundry.common.PageResponse;
import com.laundry.common.Phones;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.kiosk.Kiosk;
import com.laundry.kiosk.KioskRepository;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import com.laundry.order.Order;
import com.laundry.order.OrderRepository;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import com.laundry.user.User;
import com.laundry.user.UserRepository;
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
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * Ticket hỗ trợ: khách báo lỗi (tới cửa hàng hoặc Quản trị viên tùy danh mục), nhân viên / chủ cửa hàng gửi yêu cầu lên
 * Quản trị viên. Cửa hàng xử lý ticket gửi cửa hàng; Quản trị viên xem và xử lý mọi ticket.
 */
public final class IssueControllers {

    private IssueControllers() {
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class IssueView {
        private final UUID id;
        private final IssueReport.Category category;
        private final UUID machineId;
        private final String machineCode;
        private final UUID orderId;
        private final String orderCode;
        private final String description;
        private final IssueReport.Status status;
        private final String response;
        private final Instant resolvedAt;
        private final Instant createdAt;
        private final Instant updatedAt;
        private final IssueReport.ReporterRole reporterRole;
        private final IssueReport.Target target;
        private final String reporterName;
        private final String reporterContact;
        /** Mã ngắn khách được đưa khi gửi (6 ký tự đầu của id, viết hoa), để cửa hàng tìm khi khách đọc mã (UAT OWN-01). */
        private final String reference;
        /** Số tiền khách đã trả cho đơn gắn với yêu cầu; null khi không gắn đơn (UAT OWN-02). */
        private final Long orderPaidAmount;
        /** Mọi câu trả lời, cũ trước; chỉ có ở danh sách của khách ({@code GET /api/issues}), nơi khác null (UAT CU1-09). */
        private List<Reply> replies;

        public IssueView(UUID id, IssueReport.Category category, UUID machineId, String machineCode, UUID orderId, String orderCode, String description, IssueReport.Status status, String response, Instant resolvedAt, Instant createdAt, Instant updatedAt, IssueReport.ReporterRole reporterRole, IssueReport.Target target, String reporterName, String reporterContact, Long orderPaidAmount) {
            this.id = id;
            this.reference = reference(id);
            this.orderPaidAmount = orderPaidAmount;
            this.category = category;
            this.machineId = machineId;
            this.machineCode = machineCode;
            this.orderId = orderId;
            this.orderCode = orderCode;
            this.description = description;
            this.status = status;
            this.response = response;
            this.resolvedAt = resolvedAt;
            this.createdAt = createdAt;
            this.updatedAt = updatedAt;
            this.reporterRole = reporterRole;
            this.target = target;
            this.reporterName = reporterName;
            this.reporterContact = reporterContact;
        }

        IssueView withReplies(List<Reply> all) {
            this.replies = all;
            return this;
        }
    }

    /** Một lần trả lời báo lỗi. Không kèm tên người trả lời: khách chỉ cần biết nơi xử lý. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Reply {
        private final Instant at;
        private final IssueReport.Status status;
        private final String response;

        public Reply(Instant at, IssueReport.Status status, String response) {
            this.at = at;
            this.status = status;
            this.response = response;
        }
    }

    /** audit_logs.reason là varchar(500): dài hơn thì không ghi được nhật ký, tức không lưu được câu trả lời. */
    static final int REPLY_MAX = 500;

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class UpdateBody {
        @NotNull
        private final IssueReport.Status status;
        @Size(max = REPLY_MAX, message = "Câu trả lời tối đa 500 ký tự")
        private final String response;

        public UpdateBody(IssueReport.Status status, String response) {
            this.status = status;
            this.response = response;
        }
    }

    private static final List<IssueReport.Status> OPEN = List.of(IssueReport.Status.OPEN, IssueReport.Status.IN_PROGRESS);

    private static PageRequest page(int page, int size, int max) {
        return PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), max));
    }

    // ==================================================================================
    // Khách hàng
    // ==================================================================================

    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Khách · Báo lỗi")
    public static class CustomerIssueController {
        private final IssueReportRepository issues;
        private final IssueViews views;
        private final MachineRepository machines;
        private final OrderRepository orders;

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class CreateBody {
            @NotNull
            private final IssueReport.Category category;
            private final UUID machineId;
            private final UUID orderId;
            @NotBlank
            @Size(max = 1000)
            private final String description;

            public CreateBody(IssueReport.Category category, UUID machineId, UUID orderId, String description) {
                this.category = category;
                this.machineId = machineId;
                this.orderId = orderId;
                this.description = description;
            }
        }

        @PostMapping("/api/issues")
        @ResponseStatus(HttpStatus.CREATED)
        @Operation(summary = "Báo lỗi máy hoặc sự cố dịch vụ; danh mục ứng dụng / tài khoản / thiết bị tới Quản trị viên, còn lại tới cửa hàng")
        @Transactional
        public IssueView create(@Valid @RequestBody CreateBody body) {
            UUID me = Actor.userId();
            if (body.getMachineId() != null && !machines.existsById(body.getMachineId())) throw BusinessException.notFound("máy");
            if (body.getOrderId() != null) {
                Optional<Order> order = orders.findById(body.getOrderId());
                if (!order.isPresent() || !me.equals(order.get().getCustomerId())) {
                    throw BusinessException.notFound("đơn");
                }
            }
            if (body.getCategory() == IssueReport.Category.MACHINE_ERROR && body.getMachineId() == null && body.getOrderId() == null) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Chọn máy hoặc đơn bị lỗi");
            }
            IssueReport r = new IssueReport();
            r.setReporterId(me);
            r.setReporterRole(IssueReport.ReporterRole.CUSTOMER);
            r.setCategory(body.getCategory());
            r.setTarget(IssueReport.routeFor(body.getCategory(), IssueReport.ReporterRole.CUSTOMER));
            r.setMachineId(body.getMachineId());
            r.setOrderId(body.getOrderId());
            r.setDescription(body.getDescription().strip());
            issues.saveAndFlush(r);
            return views.view(r);
        }

        @GetMapping("/api/issues")
        public PageResponse<IssueView> mine(@RequestParam(defaultValue = "0") int page,
                                            @RequestParam(defaultValue = "20") int size) {
            Page<IssueReport> result = issues.findByReporterIdOrderByCreatedAtDesc(Actor.userId(), page(page, size, 50));
            Map<UUID, List<Reply>> replies = views.replies(result.getContent());
            return PageResponse.of(result, r -> views.view(r).withReplies(replies.getOrDefault(r.getId(), List.of())));
        }
    }

    // ==================================================================================
    // Kiosk: khách gửi ticket tại chỗ, không cần tài khoản
    // ==================================================================================

    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Kiosk · Báo lỗi")
    public static class KioskIssueController {
        private final IssueReportRepository issues;
        private final MachineRepository machines;
        private final OrderRepository orders;

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class CreateBody {
            @NotNull
            private final IssueReport.Category category;
            private final UUID machineId;
            @NotBlank
            @Size(max = 1000)
            private final String description;
            /** Theo quy tắc chung {@link Phones#normalize} (UAT E1), lưu dạng E.164. */
            @Size(max = 20)
            private final String phone;
            /** Mã đơn khách nhập (không bắt buộc), để gắn yêu cầu vào đơn (UAT KIO-08). */
            @Size(max = 20)
            private final String orderCode;

            public CreateBody(IssueReport.Category category, UUID machineId, String description, String phone, String orderCode) {
                this.category = category;
                this.machineId = machineId;
                this.description = description;
                this.phone = phone;
                this.orderCode = orderCode;
            }
        }

        /** Đã gửi: mã tham chiếu ngắn và nơi xử lý, để kiosk báo khách. */
        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class Created {
            private final UUID id;
            private final String reference;
            private final IssueReport.Target target;

            public Created(UUID id, String reference, IssueReport.Target target) {
                this.id = id;
                this.reference = reference;
                this.target = target;
            }
        }

        @PostMapping("/api/kiosk/issues")
        @ResponseStatus(HttpStatus.CREATED)
        @Operation(summary = "Khách báo lỗi tại kiosk (không cần tài khoản); số điện thoại không bắt buộc để được gọi lại")
        @Transactional
        public Created create(@Valid @RequestBody CreateBody body) {
            if (body.getMachineId() != null && !machines.existsById(body.getMachineId())) throw BusinessException.notFound("máy");
            // Cùng ngưỡng với màn báo lỗi của kiosk: một hai ký tự thì cửa hàng không hiểu chuyện gì (UAT E4).
            if (body.getDescription().strip().length() < 3) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Mô tả sự cố cần ít nhất 3 ký tự");
            }
            String phone = Phones.normalize(body.getPhone());
            // Hoàn tiền làm tay ngoài hệ thống (sslos-api 3e607e4): không có số điện thoại thì cửa hàng không có cách trả tiền.
            if (body.getCategory() == IssueReport.Category.REFUND && phone == null) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Để lại số điện thoại để cửa hàng liên hệ hoàn tiền");
            }
            UUID orderId = null;
            if (body.getOrderCode() != null && !body.getOrderCode().isBlank()) {
                orderId = orders.findByCode(body.getOrderCode().strip().toUpperCase()).map(Order::getId)
                        .orElseThrow(() -> BusinessException.notFound("đơn"));
            }
            IssueReport r = new IssueReport();
            r.setKioskId(Actor.kiosk().getId());
            r.setContactPhone(phone);
            r.setOrderId(orderId);
            r.setReporterRole(IssueReport.ReporterRole.CUSTOMER);
            r.setCategory(body.getCategory());
            r.setTarget(IssueReport.routeFor(body.getCategory(), IssueReport.ReporterRole.CUSTOMER));
            r.setMachineId(body.getMachineId());
            r.setDescription(body.getDescription().strip());
            issues.saveAndFlush(r);
            return new Created(r.getId(), reference(r.getId()), r.getTarget());
        }
    }

    /** Mã tham chiếu ngắn của ticket (6 ký tự đầu của id, viết hoa) để khách đọc cho nhân viên. */
    static String reference(UUID id) {
        return id.toString().substring(0, 6).toUpperCase();
    }

    // ==================================================================================
    // Cửa hàng: xử lý ticket gửi cửa hàng; gửi yêu cầu hỗ trợ lên Quản trị viên
    // ==================================================================================

    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Chủ cửa hàng · Yêu cầu của khách")
    public static class StaffIssueController {
        private final IssueReportRepository issues;
        private final IssueViews views;
        private final IssueWorkflow workflow;

        @GetMapping("/api/staff/issues")
        @Operation(summary = "Ticket gửi chủ cửa hàng (yêu cầu hoàn tiền xử lý tay, giặt hộ, dịch vụ), lọc theo trạng thái (bỏ trống = đang mở và đang xử lý)")
        public PageResponse<IssueView> list(@RequestParam(required = false) List<IssueReport.Status> status,
                                            @RequestParam(defaultValue = "0") int page,
                                            @RequestParam(defaultValue = "30") int size) {
            requireOwner();
            List<IssueReport.Status> filter = status == null || status.isEmpty() ? OPEN : status;
            return PageResponse.of(issues.findByStatusInAndTargetInAndReporterRoleInOrderByCreatedAtDesc(filter,
                    List.of(IssueReport.Target.STORE), List.of(IssueReport.ReporterRole.values()), page(page, size, 100)),
                    viewer(views));
        }

        @PutMapping("/api/staff/issues/{id}")
        @Operation(summary = "Nhận xử lý (IN_PROGRESS) hoặc đóng (RESOLVED / REJECTED, bắt buộc trả lời) ticket gửi cửa hàng")
        @Transactional
        public IssueView update(@PathVariable UUID id, @Valid @RequestBody UpdateBody body) {
            requireOwner();
            Optional<IssueReport> found = issues.findById(id);
            if (!found.isPresent() || found.get().getTarget() != IssueReport.Target.STORE) {
                throw BusinessException.notFound("báo lỗi");
            }
            IssueReport r = found.get();
            return views.view(workflow.update(r, body.getStatus(), body.getResponse()));
        }
    }

    /** Hàm đổi {@link IssueReport} thành {@link IssueView} cho {@link PageResponse#of}. */
    private static Function<IssueReport, IssueView> viewer(final IssueViews views) {
        return new Function<IssueReport, IssueView>() {
            @Override
            public IssueView apply(IssueReport r) {
                return views.view(r);
            }
        };
    }

    /** Ticket gửi cửa hàng là việc quyết định tiền / bồi thường: chỉ Chủ cửa hàng xử lý (nhân viên không thấy). */
    private static void requireOwner() {
        if (!Actor.user().has(Role.OWNER)) throw new BusinessException(ErrorCode.FORBIDDEN);
    }

    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Cửa hàng · Yêu cầu hỗ trợ")
    public static class StoreSupportController {
        private final IssueReportRepository issues;
        private final IssueViews views;
        private final MachineRepository machines;

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class CreateBody {
            @NotNull
            private final IssueReport.Category category;
            private final UUID machineId;
            @NotBlank
            @Size(max = 1000)
            private final String description;

            public CreateBody(IssueReport.Category category, UUID machineId, String description) {
                this.category = category;
                this.machineId = machineId;
                this.description = description;
            }
        }

        @PostMapping("/api/staff/support-tickets")
        @ResponseStatus(HttpStatus.CREATED)
        @Operation(summary = "Nhân viên / chủ cửa hàng gửi yêu cầu hỗ trợ lên Quản trị viên")
        @Transactional
        public IssueView create(@Valid @RequestBody CreateBody body) {
            Actor.User me = Actor.user();
            if (body.getMachineId() != null && !machines.existsById(body.getMachineId())) throw BusinessException.notFound("máy");
            IssueReport.ReporterRole role = me.has(Role.OWNER) ? IssueReport.ReporterRole.OWNER : IssueReport.ReporterRole.STAFF;
            IssueReport r = new IssueReport();
            r.setReporterId(me.getId());
            r.setReporterRole(role);
            r.setCategory(body.getCategory());
            r.setTarget(IssueReport.routeFor(body.getCategory(), role));
            r.setMachineId(body.getMachineId());
            r.setDescription(body.getDescription().strip());
            issues.saveAndFlush(r);
            return views.view(r);
        }

        @GetMapping("/api/staff/support-tickets")
        @Operation(summary = "Yêu cầu hỗ trợ mình đã gửi lên Quản trị viên, kèm trả lời")
        public PageResponse<IssueView> mine(@RequestParam(defaultValue = "0") int page,
                                            @RequestParam(defaultValue = "20") int size) {
            Page<IssueReport> result = issues.findByReporterIdOrderByCreatedAtDesc(Actor.userId(), page(page, size, 50));
            return PageResponse.of(result, viewer(views));
        }
    }

    // ==================================================================================
    // Quản trị viên: mọi ticket
    // ==================================================================================

    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Admin · Ticket hỗ trợ")
    public static class AdminTicketController {
        private final IssueReportRepository issues;
        private final IssueViews views;
        private final IssueWorkflow workflow;

        /** Số ticket đang mở: tổng, theo nơi nhận và theo người gửi. */
        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class Summary {
            private final long open;
            private final Map<IssueReport.Target, Long> byTarget;
            private final Map<IssueReport.ReporterRole, Long> byReporter;

            public Summary(long open, Map<IssueReport.Target, Long> byTarget, Map<IssueReport.ReporterRole, Long> byReporter) {
                this.open = open;
                this.byTarget = byTarget;
                this.byReporter = byReporter;
            }
        }

        @GetMapping("/api/admin/tickets")
        @Operation(summary = "Mọi ticket, lọc theo trạng thái (bỏ trống = đang mở và đang xử lý), nơi nhận, người gửi")
        public PageResponse<IssueView> list(@RequestParam(required = false) List<IssueReport.Status> status,
                                            @RequestParam(required = false) List<IssueReport.Target> target,
                                            @RequestParam(required = false) List<IssueReport.ReporterRole> reporter,
                                            @RequestParam(defaultValue = "0") int page,
                                            @RequestParam(defaultValue = "20") int size) {
            return PageResponse.of(issues.findByStatusInAndTargetInAndReporterRoleInOrderByCreatedAtDesc(
                    status == null || status.isEmpty() ? OPEN : status,
                    target == null || target.isEmpty() ? Arrays.asList(IssueReport.Target.values()) : target,
                    reporter == null || reporter.isEmpty() ? Arrays.asList(IssueReport.ReporterRole.values()) : reporter,
                    page(page, size, 100)), viewer(views));
        }

        @GetMapping("/api/admin/tickets/summary")
        @Operation(summary = "Số ticket đang mở theo nơi nhận và người gửi (cho trang tổng quan)")
        public Summary summary() {
            Map<IssueReport.Target, Long> byTarget = new EnumMap<>(IssueReport.Target.class);
            Map<IssueReport.ReporterRole, Long> byReporter = new EnumMap<>(IssueReport.ReporterRole.class);
            for (IssueReport.Target t : IssueReport.Target.values()) byTarget.put(t, 0L);
            for (IssueReport.ReporterRole r : IssueReport.ReporterRole.values()) byReporter.put(r, 0L);
            long open = 0;
            for (Object[] row : issues.countByTargetAndReporter(OPEN)) {
                long n = (Long) row[2];
                IssueReport.Target target = (IssueReport.Target) row[0];
                IssueReport.ReporterRole reporter = (IssueReport.ReporterRole) row[1];
                // Mọi khóa đã có sẵn giá trị 0 ở trên: cộng dồn
                byTarget.put(target, byTarget.get(target) + n);
                byReporter.put(reporter, byReporter.get(reporter) + n);
                open += n;
            }
            return new Summary(open, byTarget, byReporter);
        }

        @PutMapping("/api/admin/tickets/{id}")
        @Operation(summary = "Quản trị viên nhận xử lý hoặc đóng bất kỳ ticket nào (đóng phải có câu trả lời)")
        @Transactional
        public IssueView update(@PathVariable UUID id, @Valid @RequestBody UpdateBody body) {
            Optional<IssueReport> found = issues.findById(id);
            if (!found.isPresent()) {
                throw BusinessException.notFound("ticket");
            }
            IssueReport r = found.get();
            return views.view(workflow.update(r, body.getStatus(), body.getResponse()));
        }
    }

    /** Đổi trạng thái ticket (dùng chung cho cửa hàng và Quản trị viên): ghi nhật ký, báo khách qua thông báo. */
    @Component
    @RequiredArgsConstructor
    public static class IssueWorkflow {
        private final IssueReportRepository issues;
        private final NotificationService notifications;
        private final AuditService audit;
        private final Clock clock;

        /** Lý do ghi nhật ký (bắt buộc có) khi nhận xử lý mà không trả lời người gửi; không hiện như một câu trả lời. */
        static final String NO_REPLY = "Nhận xử lý, chưa trả lời";

        IssueReport update(IssueReport r, IssueReport.Status status, String rawResponse) {
            if (r.getStatus().closed()) throw new BusinessException(ErrorCode.ORDER_STATE, "Yêu cầu này đã đóng");
            if (status == IssueReport.Status.OPEN) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Chọn Đang xử lý, Đã xử lý hoặc Từ chối");
            }
            String response = rawResponse == null || rawResponse.isBlank() ? null : rawResponse.strip();
            if (status.closed() && response == null) {
                throw new BusinessException(ErrorCode.REASON_REQUIRED, "Ghi câu trả lời cho người gửi khi đóng yêu cầu");
            }
            IssueReport.Status before = r.getStatus();
            r.setStatus(status);
            if (response != null) r.setResponse(response);
            r.setHandledBy(Actor.userId());
            if (status.closed()) r.setResolvedAt(clock.instant());
            issues.saveAndFlush(r);
            audit.user("ISSUE_UPDATED", "issue_report", r.getId().toString(), response == null ? NO_REPLY : response, Map.of("status", before),
                    Map.of("status", status));
            // Khóa chống trùng kèm version: trả lời lần hai cùng trạng thái vẫn báo khách (UAT CU1-09).
            // Thông báo chỉ tới khách (app, hoặc số điện thoại để lại ở kiosk); nhân viên / chủ cửa hàng xem trả lời ở mục
            // Hỗ trợ của trang quản lý.
            if (r.getReporterRole() == IssueReport.ReporterRole.CUSTOMER) {
                String label;
                switch (status) {
                    case IN_PROGRESS:
                        label = "đang được xử lý";
                        break;
                    case RESOLVED:
                        label = "đã được xử lý";
                        break;
                    case REJECTED:
                        label = "đã bị từ chối";
                        break;
                    default:
                        label = "đã cập nhật";
                        break;
                }
                notifications.enqueue(Notification.Type.ISSUE_UPDATED, r.getOrderId(), r.getReporterId(),
                        (r.getCategory() == IssueReport.Category.REFUND ? "Yêu cầu hoàn tiền " : "Báo lỗi ") + label, response != null ? response : "Cửa hàng đã tiếp nhận báo lỗi của bạn.", null,
                        "issue:" + r.getId() + ":" + status + ":" + r.getVersion());
            }
            return r;
        }
    }

    /** Dựng {@link IssueView} kèm mã máy, mã đơn và người gửi. */
    @Component
    @RequiredArgsConstructor
    public static class IssueViews {
        private final MachineRepository machines;
        private final OrderRepository orders;
        private final UserRepository users;
        private final KioskRepository kiosks;
        private final AuditLogRepository auditLogs;
        private final ObjectMapper mapper;

        /** Các câu trả lời theo báo lỗi, cũ trước. issue_reports chỉ giữ câu cuối; nhật ký ISSUE_UPDATED giữ đủ. */
        Map<UUID, List<Reply>> replies(List<IssueReport> reports) {
            Map<UUID, List<Reply>> byIssue = new HashMap<>();
            if (reports.isEmpty()) return byIssue;
            List<String> ids = reports.stream().map(r -> r.getId().toString()).toList();
            for (AuditLog log : auditLogs.findByEntityTypeAndActionAndEntityIdInOrderById("issue_report", "ISSUE_UPDATED", ids)) {
                if (log.getReason() == null || IssueWorkflow.NO_REPLY.equals(log.getReason())) continue;
                IssueReport.Status status = IssueReport.Status.valueOf(mapper.readTree(log.getAfterData()).path("status").asString());
                byIssue.computeIfAbsent(UUID.fromString(log.getEntityId()), k -> new ArrayList<>())
                        .add(new Reply(log.getOccurredAt(), status, log.getReason()));
            }
            return byIssue;
        }

        public IssueView view(IssueReport r) {
            String machineCode = null;
            if (r.getMachineId() != null) {
                Optional<Machine> machine = machines.findById(r.getMachineId());
                if (machine.isPresent()) {
                    machineCode = machine.get().getCode();
                }
            }
            String orderCode = null;
            Long orderPaid = null;
            if (r.getOrderId() != null) {
                Optional<Order> order = orders.findById(r.getOrderId());
                if (order.isPresent()) {
                    orderCode = order.get().getCode();
                    orderPaid = order.get().getPaidAmount();
                }
            }
            User reporter = null;
            if (r.getReporterId() != null) {
                Optional<User> user = users.findById(r.getReporterId());
                if (user.isPresent()) {
                    reporter = user.get();
                }
            }
            String name;
            String contact;
            if (reporter != null) {
                name = reporter.getFullName();
                contact = reporter.getPhone() != null ? reporter.getPhone() : reporter.getEmail();
            } else {
                // Khách gửi tại kiosk: không có tài khoản.
                String kiosk = null;
                if (r.getKioskId() != null) {
                    Optional<Kiosk> found = kiosks.findById(r.getKioskId());
                    if (found.isPresent()) {
                        kiosk = found.get().getCode();
                    }
                }
                name = kiosk == null ? "Khách tại kiosk" : "Khách tại kiosk " + kiosk;
                contact = r.getContactPhone();
            }
            return new IssueView(r.getId(), r.getCategory(), r.getMachineId(), machineCode, r.getOrderId(), orderCode,
                    r.getDescription(), r.getStatus(), r.getResponse(), r.getResolvedAt(), r.getCreatedAt(),
                    r.getUpdatedAt(), r.getReporterRole(), r.getTarget(), name, contact, orderPaid);
        }
    }
}
