package com.laundry.issue;

import com.laundry.audit.AuditService;
import com.laundry.common.PageResponse;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import com.laundry.order.Order;
import com.laundry.order.OrderRepository;
import com.laundry.security.Actor;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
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

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Khách báo lỗi máy / sự cố dịch vụ; nhân viên tiếp nhận và trả lời (khách nhận thông báo trong app). */
public final class IssueControllers {

    private IssueControllers() {
    }

    public record IssueView(UUID id, IssueReport.Category category, UUID machineId, String machineCode, UUID orderId,
                            String orderCode, String description, IssueReport.Status status, String response,
                            Instant resolvedAt, Instant createdAt, Instant updatedAt) {
    }

    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Khách · Báo lỗi")
    public static class CustomerIssueController {
        private final IssueReportRepository issues;
        private final IssueViews views;
        private final MachineRepository machines;
        private final OrderRepository orders;

        public record CreateBody(@NotNull IssueReport.Category category, UUID machineId, UUID orderId,
                                 @NotBlank @Size(max = 1000) String description) {
        }

        @PostMapping("/api/issues")
        @ResponseStatus(HttpStatus.CREATED)
        @Operation(summary = "Báo lỗi máy hoặc sự cố dịch vụ (kèm máy và / hoặc đơn liên quan nếu có)")
        @Transactional
        public IssueView create(@Valid @RequestBody CreateBody body) {
            UUID me = Actor.userId();
            if (body.machineId() != null && !machines.existsById(body.machineId())) throw BusinessException.notFound("máy");
            if (body.orderId() != null && orders.findById(body.orderId())
                    .filter(o -> me.equals(o.getCustomerId())).isEmpty()) throw BusinessException.notFound("đơn");
            if (body.category() == IssueReport.Category.MACHINE_ERROR && body.machineId() == null && body.orderId() == null) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Chọn máy hoặc đơn bị lỗi");
            }
            IssueReport r = new IssueReport();
            r.setReporterId(me);
            r.setCategory(body.category());
            r.setMachineId(body.machineId());
            r.setOrderId(body.orderId());
            r.setDescription(body.description().strip());
            issues.saveAndFlush(r);
            return views.view(r);
        }

        @GetMapping("/api/issues")
        public PageResponse<IssueView> mine(@RequestParam(defaultValue = "0") int page,
                                            @RequestParam(defaultValue = "20") int size) {
            return PageResponse.of(issues.findByReporterIdOrderByCreatedAtDesc(Actor.userId(),
                    PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 50))), views::view);
        }
    }

    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Nhân viên · Báo lỗi của khách")
    public static class StaffIssueController {
        private final IssueReportRepository issues;
        private final IssueViews views;
        private final NotificationService notifications;
        private final AuditService audit;
        private final Clock clock;

        public record UpdateBody(@NotNull IssueReport.Status status, @Size(max = 1000) String response) {
        }

        @GetMapping("/api/staff/issues")
        @Operation(summary = "Báo lỗi của khách, lọc theo trạng thái (bỏ trống = đang mở và đang xử lý)")
        public PageResponse<IssueView> list(@RequestParam(required = false) List<IssueReport.Status> status,
                                            @RequestParam(defaultValue = "0") int page,
                                            @RequestParam(defaultValue = "30") int size) {
            List<IssueReport.Status> filter = status == null || status.isEmpty()
                    ? List.of(IssueReport.Status.OPEN, IssueReport.Status.IN_PROGRESS) : status;
            return PageResponse.of(issues.findByStatusInOrderByCreatedAtDesc(filter,
                    PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100))), views::view);
        }

        @PutMapping("/api/staff/issues/{id}")
        @Operation(summary = "Nhận xử lý (IN_PROGRESS) hoặc đóng (RESOLVED / REJECTED, bắt buộc trả lời khách)")
        @Transactional
        public IssueView update(@PathVariable UUID id, @Valid @RequestBody UpdateBody body) {
            IssueReport r = issues.findById(id).orElseThrow(() -> BusinessException.notFound("báo lỗi"));
            if (r.getStatus().closed()) throw new BusinessException(ErrorCode.ORDER_STATE, "Báo lỗi đã đóng");
            if (body.status() == IssueReport.Status.OPEN) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Chọn IN_PROGRESS, RESOLVED hoặc REJECTED");
            }
            String response = body.response() == null || body.response().isBlank() ? null : body.response().strip();
            if (body.status().closed() && response == null) {
                throw new BusinessException(ErrorCode.REASON_REQUIRED, "Ghi câu trả lời cho khách khi đóng báo lỗi");
            }
            IssueReport.Status before = r.getStatus();
            r.setStatus(body.status());
            if (response != null) r.setResponse(response);
            r.setHandledBy(Actor.userId());
            if (body.status().closed()) r.setResolvedAt(clock.instant());
            issues.saveAndFlush(r);
            audit.user("ISSUE_UPDATED", "issue_report", id.toString(), response, Map.of("status", before),
                    Map.of("status", body.status()));
            String label = switch (body.status()) {
                case IN_PROGRESS -> "đang được xử lý";
                case RESOLVED -> "đã được xử lý";
                case REJECTED -> "đã được xem xét";
                default -> "đã cập nhật";
            };
            notifications.enqueue(Notification.Type.ISSUE_UPDATED, r.getOrderId(), r.getReporterId(), null,
                    "Báo lỗi " + label, response != null ? response : "Cửa hàng đã tiếp nhận báo lỗi của bạn.", null,
                    "issue:" + id + ":" + body.status());
            return views.view(r);
        }
    }

    /** Dựng {@link IssueView} kèm mã máy, mã đơn. */
    @org.springframework.stereotype.Component
    @RequiredArgsConstructor
    public static class IssueViews {
        private final MachineRepository machines;
        private final OrderRepository orders;

        public IssueView view(IssueReport r) {
            String machineCode = r.getMachineId() == null ? null
                    : machines.findById(r.getMachineId()).map(Machine::getCode).orElse(null);
            String orderCode = r.getOrderId() == null ? null
                    : orders.findById(r.getOrderId()).map(Order::getCode).orElse(null);
            return new IssueView(r.getId(), r.getCategory(), r.getMachineId(), machineCode, r.getOrderId(), orderCode,
                    r.getDescription(), r.getStatus(), r.getResponse(), r.getResolvedAt(), r.getCreatedAt(),
                    r.getUpdatedAt());
        }
    }
}
