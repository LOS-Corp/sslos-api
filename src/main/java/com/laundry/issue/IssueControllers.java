package com.laundry.issue;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.laundry.assisted.LockerCodeThrottle;
import com.laundry.audit.AuditLog;
import com.laundry.audit.AuditLogRepository;
import com.laundry.audit.AuditService;
import com.laundry.common.PageResponse;
import com.laundry.common.Phones;
import com.laundry.common.Reasons;
import com.laundry.common.Search;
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
import java.util.Collection;
import java.util.Set;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * Ticket hỗ trợ: khách báo lỗi (tới cửa hàng hoặc Quản trị viên tùy danh mục), nhân viên / chủ cửa hàng gửi yêu cầu lên
 * Quản trị viên. Chủ cửa hàng xử lý ticket gửi cửa hàng, nhân viên nhận việc và ghi chú ở ticket máy / tủ / kiosk; Quản trị
 * viên xem và xử lý mọi ticket.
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
        /** Người gửi có tài khoản (false: khách gửi tại kiosk): chỉ khi có mới cộng ví hoàn / bồi thường được. */
        private final boolean reporterHasAccount;
        /** Mã ngắn khách được đưa khi gửi (6 ký tự đầu của id, viết hoa), để cửa hàng tìm khi khách đọc mã (UAT OWN-01). */
        private final String reference;
        /** Số tiền khách đã trả cho đơn gắn với yêu cầu; null khi không gắn đơn (UAT OWN-02). */
        private final Long orderPaidAmount;
        /** Mọi câu trả lời, cũ trước; chỉ có ở danh sách của khách ({@code GET /api/issues}), nơi khác null (UAT CU1-09). */
        private List<Reply> replies;
        /** Nhận việc, trả lời và ghi chú nội bộ, cũ trước; chỉ có ở màn của cửa hàng ({@code /api/staff/issues}), không bao giờ ra khách (DX 11, 14). */
        private List<HistoryEntry> history;
        /** Người đang giữ việc; cùng phạm vi với {@link #history}. */
        private String handledByName;
        /** Khoản hoàn tiền / bồi thường cửa hàng đã ghi (V51); null khi chưa có. */
        private CompensationView compensation;
        /** Số tiền đề nghị hoàn của phiếu hệ thống tự tạo (V55); null khi phiếu do khách gửi. */
        private Long suggestedAmount;
        /** Tài khoản nhận tiền khách kiosk đã điền; chỉ có ở màn của cửa hàng. */
        private PayoutAccount payoutAccount;
        /** Đơn đã hoàn bao nhiêu qua các phiếu khác, còn hoàn được bao nhiêu; chỉ có ở màn của cửa hàng, khi phiếu gắn đơn (HT6-04). */
        private Long orderRefundedElsewhere;
        private Long orderRefundable;
        /** Đơn còn lượt bị gián đoạn khách chạy lại được; chỉ có ở màn của cửa hàng. */
        private boolean orderInterrupted;

        public IssueView(UUID id, IssueReport.Category category, UUID machineId, String machineCode, UUID orderId, String orderCode, String description, IssueReport.Status status, String response, Instant resolvedAt, Instant createdAt, Instant updatedAt, IssueReport.ReporterRole reporterRole, IssueReport.Target target, String reporterName, String reporterContact, Long orderPaidAmount, boolean reporterHasAccount) {
            this.id = id;
            this.reporterHasAccount = reporterHasAccount;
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

        IssueView withCompensation(CompensationView c) {
            this.compensation = c;
            return this;
        }

        IssueView withSuggestion(Long amount) {
            this.suggestedAmount = amount;
            return this;
        }

        IssueView withRefundContext(PayoutAccount payout, Long refundedElsewhere, Long refundable, boolean interrupted) {
            this.payoutAccount = payout;
            this.orderRefundedElsewhere = refundedElsewhere;
            this.orderRefundable = refundable;
            this.orderInterrupted = interrupted;
            return this;
        }

        IssueView withHistory(List<HistoryEntry> all, String handler) {
            this.history = all;
            this.handledByName = handler;
            return this;
        }
    }

    /** Tài khoản nhận tiền khách kiosk tự điền, đủ số để chủ cửa hàng chuyển khoản. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class PayoutAccount {
        private final String bankBin;
        private final String bankName;
        private final String accountNumber;
        private final String accountName;
        private final Instant updatedAt;

        public PayoutAccount(String bankBin, String bankName, String accountNumber, String accountName, Instant updatedAt) {
            this.bankBin = bankBin;
            this.bankName = bankName;
            this.accountNumber = accountNumber;
            this.accountName = accountName;
            this.updatedAt = updatedAt;
        }

        static PayoutAccount of(IssueReport r) {
            return r.getPayoutAccountNumber() == null ? null : new PayoutAccount(r.getPayoutBankBin(), r.getPayoutBankName(),
                    r.getPayoutAccountNumber(), r.getPayoutAccountName(), r.getPayoutUpdatedAt());
        }
    }

    /**
     * Khoản hoàn tiền / bồi thường của một phiếu. Người quyết và chứng từ chỉ có ở màn của cửa hàng; khách thấy số tiền, cách
     * trả, mã giao dịch và ghi chú (cùng nội dung thông báo đã gửi khách).
     */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class CompensationView {
        private final long amount;
        private final IssueCompensation.Method method;
        private final String note;
        private final String transferReference;
        private final Instant decidedAt;
        private final String decidedByName;
        private final UUID proofAttachmentId;
        /** Người nhận tiền mặt; null với cách trả khác. */
        private final String recipientName;

        public CompensationView(long amount, IssueCompensation.Method method, String note, String transferReference, Instant decidedAt, String decidedByName, UUID proofAttachmentId, String recipientName) {
            this.recipientName = recipientName;
            this.amount = amount;
            this.method = method;
            this.note = note;
            this.transferReference = transferReference;
            this.decidedAt = decidedAt;
            this.decidedByName = decidedByName;
            this.proofAttachmentId = proofAttachmentId;
        }

        static CompensationView forCustomer(IssueCompensation c) {
            return new CompensationView(c.getAmount(), c.getMethod(), c.getNote(), c.getTransferReference(), c.getDecidedAt(), null, null, c.getRecipientName());
        }

        static CompensationView forStore(IssueCompensation c, String decidedByName) {
            return new CompensationView(c.getAmount(), c.getMethod(), c.getNote(), c.getTransferReference(), c.getDecidedAt(),
                    decidedByName, c.getProofAttachmentId(), c.getRecipientName());
        }
    }

    /** Một việc đã làm với ticket, cho người của cửa hàng xem. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class HistoryEntry {
        private final Instant at;
        private final String by;
        /** true: ghi chú nội bộ, khách không thấy. */
        private final boolean note;
        /** Trạng thái sau thao tác; null với ghi chú. */
        private final IssueReport.Status status;
        /** Câu trả lời cho khách hoặc nội dung ghi chú; null khi chỉ nhận việc. */
        private final String text;

        public HistoryEntry(Instant at, String by, boolean note, IssueReport.Status status, String text) {
            this.at = at;
            this.by = by;
            this.note = note;
            this.status = status;
            this.text = text;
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

    /** Chuyển ticket sang nơi nhận khác: ghi chú bắt buộc (lý do chuyển), lưu ở nhật ký, khách không thấy. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ForwardBody {
        private final String note;

        @JsonCreator
        public ForwardBody(@JsonProperty("note") String note) {
            this.note = note;
        }
    }

    private static final List<IssueReport.Status> OPEN = List.of(IssueReport.Status.OPEN, IssueReport.Status.IN_PROGRESS);

    /** Danh sách ticket theo bộ lọc; có {@code q} thì tìm theo mã yêu cầu, mã đơn hoặc số điện thoại (ít nhất 4 số). */
    private static Page<IssueReport> find(IssueReportRepository issues, String q, List<IssueReport.Status> statuses,
                                          Collection<IssueReport.Target> targets, Collection<IssueReport.ReporterRole> reporters,
                                          Collection<IssueReport.Category> categories, PageRequest page) {
        boolean searching = q != null && !q.isBlank();
        // Khách đọc mã thì không biết yêu cầu đã đóng hay chưa: tìm ở mọi trạng thái nếu không chọn trạng thái.
        Collection<IssueReport.Status> filter = statuses != null && !statuses.isEmpty() ? statuses
                : searching ? Arrays.asList(IssueReport.Status.values()) : OPEN;
        if (!searching) {
            return issues.findByStatusInAndTargetInAndReporterRoleInAndCategoryInOrderByCreatedAtDesc(filter, targets, reporters, categories, page);
        }
        return issues.search(filter, targets, reporters, categories, Search.code(q), Search.phoneLike(q), page);
    }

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
        private final IssueWorkflow workflow;
        private final RefundTickets refunds;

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
        @Operation(summary = "Báo lỗi máy hoặc sự cố dịch vụ; danh mục ứng dụng / tài khoản tới Quản trị viên, còn lại tới cửa hàng."
                + " REFUND cho đơn đã có yêu cầu hoàn tiền đang mở: 409 CONFLICT kèm issueId, reference")
        @Transactional
        public IssueView create(@Valid @RequestBody CreateBody body) {
            UUID me = Actor.userId();
            if (body.getMachineId() != null && !machines.existsById(body.getMachineId())) throw BusinessException.notFound("máy");
            if (body.getOrderId() != null) {
                boolean refund = body.getCategory() == IssueReport.Category.REFUND;
                // Khóa đơn khi xin hoàn tiền: đơn đang bị đóng vì lỗi cửa hàng cùng lúc thì không thành hai yêu cầu.
                Optional<Order> order = refund ? orders.lock(body.getOrderId()) : orders.findById(body.getOrderId());
                if (!order.isPresent() || !me.equals(order.get().getCustomerId())) {
                    throw BusinessException.notFound("đơn");
                }
                if (refund) refunds.requireNoOpenRequest(body.getOrderId());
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
            workflow.announce(r);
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
        private final IssueWorkflow workflow;
        private final RefundTickets refunds;
        private final UserRepository users;
        private final LockerCodeThrottle codeThrottle;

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
        @Operation(summary = "Khách báo lỗi tại kiosk (không cần tài khoản). Số điện thoại bắt buộc với REFUND, PAYMENT;"
                + " REFUND có mã đơn thì phải đúng số đã đặt đơn, sai nhiều lần thì khóa tạm mã đơn đó (429)")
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
            if (body.getCategory() == IssueReport.Category.PAYMENT && phone == null) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Để lại số điện thoại để cửa hàng liên hệ về khoản thanh toán");
            }
            UUID orderId = null;
            if (body.getOrderCode() != null && !body.getOrderCode().isBlank()) {
                Order order = orders.findByCode(body.getOrderCode().strip().toUpperCase())
                        .orElseThrow(() -> BusinessException.notFound("đơn"));
                orderId = order.getId();
                if (body.getCategory() == IssueReport.Category.REFUND) {
                    requireOrderPhone(order, phone);
                    orders.lock(orderId);
                    refunds.requireNoOpenRequest(orderId);
                }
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
            workflow.announce(r);
            return new Created(r.getId(), reference(r.getId()), r.getTarget());
        }

        /**
         * Xin hoàn tiền cho một đơn phải đúng số đã đặt đơn (số khách vãng lai hoặc số của tài khoản), để người nhặt được mã đơn
         * không xin hoàn thay (VO-01). Đơn không có số nào thì không có gì để so.
         */
        private void requireOrderPhone(Order o, String phone) {
            String account = o.getCustomerId() == null ? null : users.findById(o.getCustomerId()).map(User::getPhone).orElse(null);
            if (o.getGuestPhone() == null && account == null) return;
            codeThrottle.checkOrderPhone(o.getCode());
            if (phone.equals(o.getGuestPhone()) || phone.equals(account)) {
                codeThrottle.orderSucceeded(null, o.getCode());
                return;
            }
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    LockerCodeThrottle.wrongOrderPhone(o.getCode(), codeThrottle.failedOrderPhone(o.getCode())));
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
    @Tag(name = "Cửa hàng · Yêu cầu của khách")
    public static class StaffIssueController {
        private final IssueReportRepository issues;
        private final IssueViews views;
        private final IssueWorkflow workflow;

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class NoteBody {
            @NotBlank(message = "Nhập nội dung ghi chú")
            @Size(max = REPLY_MAX, message = "Ghi chú tối đa 500 ký tự")
            private final String note;

            public NoteBody(String note) {
                this.note = note;
            }
        }

        @GetMapping("/api/staff/issues")
        @Operation(summary = "Ticket gửi cửa hàng, kèm lịch sử xử lý và ghi chú nội bộ. Chủ cửa hàng thấy mọi danh mục; nhân viên chỉ thấy"
                + " máy, tủ, kiosk. Bỏ trống trạng thái = đang mở và đang xử lý; q = mã yêu cầu, mã đơn hoặc số điện thoại (mọi trạng thái); category = lọc theo loại trong phần được thấy")
        @Transactional(readOnly = true)
        public PageResponse<IssueView> list(@RequestParam(required = false) List<IssueReport.Status> status,
                                            @RequestParam(required = false) List<IssueReport.Category> category,
                                            @RequestParam(required = false) String q,
                                            @RequestParam(defaultValue = "0") int page,
                                            @RequestParam(defaultValue = "30") int size) {
            List<IssueReport.Category> categories = new ArrayList<>(visibleCategories());
            if (category != null && !category.isEmpty()) categories.retainAll(category);
            Page<IssueReport> result = find(issues, q, status, List.of(IssueReport.Target.STORE),
                    List.of(IssueReport.ReporterRole.values()), categories, page(page, size, 100));
            Map<UUID, IssueView> byId = new HashMap<>();
            for (IssueView v : views.storeViews(result.getContent())) byId.put(v.getId(), v);
            return PageResponse.of(result, r -> byId.get(r.getId()));
        }

        @PostMapping("/api/staff/issues/{id}/take")
        @Operation(summary = "Nhận việc (OPEN -> IN_PROGRESS): nhân viên với ticket máy / tủ / kiosk, chủ cửa hàng với mọi ticket; đã có"
                + " người nhận thì báo tên người đó")
        @Transactional
        public IssueView take(@PathVariable UUID id) {
            IssueReport r = visible(issues.lock(id));
            if (r.getStatus() == IssueReport.Status.IN_PROGRESS) {
                String name = views.name(r.getHandledBy());
                throw new BusinessException(ErrorCode.ORDER_STATE, (name == null ? "Người khác" : name) + " đã nhận yêu cầu này");
            }
            return storeView(workflow.update(r, IssueReport.Status.IN_PROGRESS, null));
        }

        @PostMapping("/api/staff/issues/{id}/notes")
        @Operation(summary = "Ghi chú nội bộ cho ticket đang mở; khách không thấy, không sửa hay xóa được sau khi lưu")
        @Transactional
        public IssueView note(@PathVariable UUID id, @Valid @RequestBody NoteBody body) {
            IssueReport r = visible(issues.lock(id));
            workflow.note(r, body.getNote());
            return storeView(r);
        }

        /** Ticket gửi cửa hàng trong phần việc của người gọi; ngoài phạm vi thì như không có, để nhân viên không dò được. */
        private static IssueReport visible(Optional<IssueReport> found) {
            return found.filter(r -> r.getTarget() == IssueReport.Target.STORE && visibleCategories().contains(r.getCategory()))
                    .orElseThrow(() -> BusinessException.notFound("báo lỗi"));
        }

        private static Collection<IssueReport.Category> visibleCategories() {
            return Actor.user().has(Role.OWNER) ? Arrays.asList(IssueReport.Category.values()) : IssueReport.STAFF_CATEGORIES;
        }

        private IssueView storeView(IssueReport r) {
            return views.storeViews(List.of(r)).get(0);
        }

        @PutMapping("/api/staff/issues/{id}")
        @Operation(summary = "Chủ cửa hàng trả lời khách (IN_PROGRESS) hoặc đóng (RESOLVED / REJECTED, bắt buộc trả lời) ticket gửi cửa hàng")
        @Transactional
        public IssueView update(@PathVariable UUID id, @Valid @RequestBody UpdateBody body) {
            requireOwner();
            Optional<IssueReport> found = issues.findById(id);
            if (!found.isPresent() || found.get().getTarget() != IssueReport.Target.STORE) {
                throw BusinessException.notFound("báo lỗi");
            }
            IssueReport r = found.get();
            return storeView(workflow.update(r, body.getStatus(), body.getResponse()));
        }

        @PostMapping("/api/staff/issues/{id}/forward")
        @Operation(summary = "Chủ cửa hàng chuyển ticket đang mở lên Quản trị viên (ghi chú bắt buộc); ticket về trạng thái mở, bỏ người nhận"
                + " việc, người gửi được báo")
        @Transactional
        public IssueView forward(@PathVariable UUID id, @RequestBody ForwardBody body) {
            requireOwner();
            IssueReport r = issues.lock(id).filter(found -> found.getTarget() == IssueReport.Target.STORE)
                    .orElseThrow(() -> BusinessException.notFound("báo lỗi"));
            return views.view(workflow.forward(r, IssueReport.Target.ADMIN, body.getNote()));
        }
    }

    // ==================================================================================
    // Chủ cửa hàng: hoàn tiền / bồi thường trên phiếu
    // ==================================================================================

    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Chủ cửa hàng · Hoàn tiền / bồi thường")
    public static class OwnerIssueCompensationController {
        private final IssueCompensationService service;
        private final IssueViews views;

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class CompensationBody {
            @NotNull(message = "Nhập số tiền")
            private final Long amount;
            @NotNull(message = "Chọn cách trả")
            private final IssueCompensation.Method method;
            private final String note;
            private final String transferReference;
            private final UUID proofAttachmentId;
            /** Bắt buộc với CASH. */
            private final String recipientName;
            /** true: bỏ luôn lượt đang bị gián đoạn của đơn; bỏ trống như false (bản web cũ). */
            private final Boolean closeInterrupted;

            public CompensationBody(Long amount, IssueCompensation.Method method, String note, String transferReference, UUID proofAttachmentId, String recipientName, Boolean closeInterrupted) {
                this.recipientName = recipientName;
                this.closeInterrupted = closeInterrupted;
                this.amount = amount;
                this.method = method;
                this.note = note;
                this.transferReference = transferReference;
                this.proofAttachmentId = proofAttachmentId;
            }
        }

        @PostMapping("/api/owner/issues/{id}/compensation")
        @Operation(summary = "Chủ cửa hàng ghi MỘT khoản hoàn tiền / bồi thường cho phiếu gửi cửa hàng (chưa từ chối): cộng ví (phiếu có"
                + " tài khoản người gửi), chuyển khoản tay (mã giao dịch bắt buộc, chứng từ ownerType ISSUE_COMPENSATION tùy chọn) hoặc"
                + " tiền mặt (recipientName bắt buộc). closeInterrupted: bỏ luôn lượt đang bị gián đoạn của đơn."
                + " Ghi chú bắt buộc; phiếu gắn đơn thì không quá tiền đã trả của đơn (giặt hộ nhân hệ số bồi thường). Phiếu chuyển"
                + " Đã xử lý; lần hai trả 409")
        @Transactional
        public IssueView compensate(@PathVariable UUID id, @Valid @RequestBody CompensationBody body) {
            IssueReport r = service.compensate(id, new IssueCompensationService.Request(body.getAmount(), body.getMethod(),
                    body.getNote(), body.getTransferReference(), body.getProofAttachmentId(), body.getRecipientName(),
                    Boolean.TRUE.equals(body.getCloseInterrupted())));
            return views.storeViews(List.of(r)).get(0);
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

    /** Trả lời khách và đóng ticket là lời hứa của cửa hàng (tiền, bồi thường): chỉ Chủ cửa hàng. */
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
        @Operation(summary = "Mọi ticket, lọc theo trạng thái (bỏ trống = đang mở và đang xử lý), nơi nhận, người gửi; q = mã yêu cầu, mã đơn"
                + " hoặc số điện thoại (bỏ trống trạng thái = mọi trạng thái)")
        public PageResponse<IssueView> list(@RequestParam(required = false) List<IssueReport.Status> status,
                                            @RequestParam(required = false) List<IssueReport.Target> target,
                                            @RequestParam(required = false) List<IssueReport.ReporterRole> reporter,
                                            @RequestParam(required = false) String q,
                                            @RequestParam(defaultValue = "0") int page,
                                            @RequestParam(defaultValue = "20") int size) {
            return PageResponse.of(find(issues, q, status,
                    target == null || target.isEmpty() ? Arrays.asList(IssueReport.Target.values()) : target,
                    reporter == null || reporter.isEmpty() ? Arrays.asList(IssueReport.ReporterRole.values()) : reporter,
                    Arrays.asList(IssueReport.Category.values()), page(page, size, 100)), viewer(views));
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

        @PostMapping("/api/admin/tickets/{id}/forward")
        @Operation(summary = "Quản trị viên chuyển ticket đang mở về cửa hàng (ghi chú bắt buộc); ticket về trạng thái mở, bỏ người nhận việc,"
                + " người gửi được báo")
        @Transactional
        public IssueView forward(@PathVariable UUID id, @RequestBody ForwardBody body) {
            IssueReport r = issues.lock(id).orElseThrow(() -> BusinessException.notFound("ticket"));
            return views.view(workflow.forward(r, IssueReport.Target.STORE, body.getNote()));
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

        /**
         * Ghi chú nội bộ. Action riêng, không phải ISSUE_UPDATED: mọi ISSUE_UPDATED có lý do đều hiện cho khách như một câu
         * trả lời ({@link IssueViews#replies}).
         */
        static final String NOTED = "ISSUE_NOTED";

        /**
         * Chuyển ticket giữa cửa hàng và Quản trị viên. Action riêng, không phải ISSUE_UPDATED: ghi chú là lời giữa hai nơi
         * xử lý, không phải câu trả lời cho khách ({@link IssueViews#replies}).
         */
        static final String FORWARDED = "ISSUE_FORWARDED";

        /**
         * Đổi nơi nhận (UAT ADM-14). Nơi mới nhận lại từ đầu: trạng thái OPEN, bỏ người nhận việc. Người gửi là khách thì được
         * báo nơi xử lý mới; ghi chú chỉ ở nhật ký và lịch sử của cửa hàng.
         */
        IssueReport forward(IssueReport r, IssueReport.Target target, String rawNote) {
            if (r.getStatus().closed()) throw new BusinessException(ErrorCode.ORDER_STATE, "Yêu cầu này đã đóng");
            if (r.getTarget() == target) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, target == IssueReport.Target.STORE
                        ? "Yêu cầu này đã ở cửa hàng" : "Yêu cầu này đã ở quản trị hệ thống");
            }
            String note = Reasons.require(rawNote);
            IssueReport.Target before = r.getTarget();
            r.setTarget(target);
            r.setStatus(IssueReport.Status.OPEN);
            r.setHandledBy(null);
            issues.saveAndFlush(r);
            audit.user(FORWARDED, "issue_report", r.getId().toString(), note, Map.of("target", before), Map.of("target", target));
            if (r.getReporterRole() == IssueReport.ReporterRole.CUSTOMER) {
                String where = target == IssueReport.Target.STORE ? "cửa hàng" : "quản trị hệ thống";
                notifications.enqueue(Notification.Type.ISSUE_UPDATED, r.getOrderId(), r.getReporterId(),
                        (r.getCategory() == IssueReport.Category.REFUND ? "Yêu cầu hoàn tiền " : "Báo lỗi ") + "được chuyển nơi xử lý",
                        "Yêu cầu của bạn được chuyển tới " + where + " để xử lý.", null,
                        "issue:" + r.getId() + ":FORWARDED:" + target + ":" + r.getVersion());
            }
            forwarded(r, note);
            return r;
        }

        /**
         * (3) Khách vừa gửi yêu cầu tới cửa hàng (app hoặc kiosk): lỗi máy / tủ / thiết bị thì nhân viên và chủ cửa hàng,
         * loại khác chỉ chủ cửa hàng xem được nên chỉ chủ được báo. Yêu cầu tới Quản trị viên (ứng dụng, tài khoản) không
         * báo: Quản trị viên chỉ nhận ticket được chuyển tới.
         */
        void announce(IssueReport r) {
            if (r.getTarget() != IssueReport.Target.STORE) return;
            Set<Role> roles = IssueReport.STAFF_CATEGORIES.contains(r.getCategory())
                    ? Set.of(Role.STAFF, Role.OWNER) : Set.of(Role.OWNER);
            notifications.notifyRole(roles, Notification.Type.CUSTOMER_ISSUE_NEW,
                    "Yêu cầu mới: " + categoryLabel(r.getCategory()), "Mã " + reference(r.getId()) + ": "
                            + shorten(r.getDescription()),
                    customerIssueLink(r), NotificationService.MEDIUM, "issue-new:" + r.getId());
        }

        /**
         * (9) Ticket vừa chuyển: lên Quản trị viên thì mọi Quản trị viên được báo; về cửa hàng thì chủ cửa hàng (yêu cầu của
         * khách mở ở màn Yêu cầu của khách, yêu cầu hỗ trợ của cửa hàng mở ở màn Hỗ trợ).
         */
        private void forwarded(IssueReport r, String note) {
            boolean toAdmin = r.getTarget() == IssueReport.Target.ADMIN;
            String link = toAdmin ? "/admin/support"
                    : r.getReporterRole() == IssueReport.ReporterRole.CUSTOMER ? customerIssueLink(r) : "/support";
            notifications.notifyRole(Set.of(toAdmin ? Role.ADMIN : Role.OWNER), Notification.Type.TICKET_FORWARDED,
                    (toAdmin ? "Ticket chuyển lên quản trị: " : "Ticket chuyển về cửa hàng: ") + categoryLabel(r.getCategory()),
                    "Mã " + reference(r.getId()) + ". Ghi chú: " + shorten(note), link, NotificationService.MEDIUM,
                    "ticket-forward:" + r.getId() + ":" + r.getVersion());
        }

        /** Mở đúng yêu cầu ở màn Yêu cầu của khách, dù đang ở trạng thái nào (VC-05). */
        private static String customerIssueLink(IssueReport r) {
            return "/customer-issues?q=" + reference(r.getId());
        }

        /** Nhãn loại yêu cầu ngắn cho tiêu đề tin; cùng câu chữ với web quản lý. */
        static String categoryLabel(IssueReport.Category c) {
            switch (c) {
                case MACHINE_ERROR: return "lỗi máy";
                case PAYMENT: return "thanh toán";
                case LOCKER: return "tủ đồ";
                case LAUNDRY: return "giặt hộ";
                case SERVICE: return "dịch vụ";
                case APP: return "ứng dụng";
                case ACCOUNT: return "tài khoản";
                case DEVICE: return "thiết bị";
                case REFUND: return "hoàn tiền";
                default: return "khác";
            }
        }

        private static String shorten(String text) {
            String t = text == null ? "" : text.strip().replaceAll("\\s+", " ");
            return t.length() > 120 ? t.substring(0, 117) + "..." : t;
        }

        void note(IssueReport r, String text) {
            if (r.getStatus().closed()) throw new BusinessException(ErrorCode.ORDER_STATE, "Yêu cầu này đã đóng");
            audit.user(NOTED, "issue_report", r.getId().toString(), text.strip(), null, null);
        }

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
            // Trả lời thêm trong lúc đang xử lý không đổi người đã nhận việc.
            if (before != status || r.getHandledBy() == null) r.setHandledBy(Actor.userId());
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
        private final IssueCompensationRepository compensations;
        private final ObjectMapper mapper;
        private final IssueCompensationService refunds;
        private final com.laundry.order.OrderLegRepository legs;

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

        /** Ticket kèm lịch sử xử lý và ghi chú nội bộ: chỉ cho màn của cửa hàng, không dùng cho API của khách. */
        List<IssueView> storeViews(List<IssueReport> reports) {
            if (reports.isEmpty()) return List.of();
            List<String> ids = reports.stream().map(r -> r.getId().toString()).toList();
            List<AuditLog> logs = auditLogs.findByEntityTypeAndActionInAndEntityIdInOrderById("issue_report",
                    List.of("ISSUE_UPDATED", IssueWorkflow.NOTED, IssueWorkflow.FORWARDED), ids);
            List<UUID> people = new ArrayList<>();
            for (AuditLog log : logs) people.add(log.getActorUserId());
            for (IssueReport r : reports) people.add(r.getHandledBy());
            Map<UUID, String> names = new HashMap<>();
            Map<UUID, IssueCompensation> paid = new HashMap<>();
            for (IssueCompensation c : compensations.findByIssueIdIn(reports.stream().map(IssueReport::getId).toList())) {
                paid.put(c.getIssueId(), c);
                people.add(c.getDecidedBy());
            }
            for (User u : users.findAllById(people.stream().filter(Objects::nonNull).distinct().toList())) names.put(u.getId(), u.getFullName());
            Map<UUID, List<HistoryEntry>> byIssue = new HashMap<>();
            for (AuditLog log : logs) {
                boolean forwarded = IssueWorkflow.FORWARDED.equals(log.getAction());
                // Chuyển nơi nhận hiện như ghi chú nội bộ, kèm nơi chuyển tới.
                boolean note = forwarded || IssueWorkflow.NOTED.equals(log.getAction());
                IssueReport.Status status = note ? null
                        : IssueReport.Status.valueOf(mapper.readTree(log.getAfterData()).path("status").asString());
                String text = IssueWorkflow.NO_REPLY.equals(log.getReason()) ? null : log.getReason();
                if (forwarded) {
                    boolean toStore = "STORE".equals(mapper.readTree(log.getAfterData()).path("target").asString());
                    text = (toStore ? "Chuyển về cửa hàng: " : "Chuyển lên quản trị hệ thống: ") + text;
                }
                byIssue.computeIfAbsent(UUID.fromString(log.getEntityId()), k -> new ArrayList<>())
                        .add(new HistoryEntry(log.getOccurredAt(), names.get(log.getActorUserId()), note, status, text));
            }
            return reports.stream().map(r -> {
                IssueCompensation c = paid.get(r.getId());
                IssueCompensationService.Allowance a = refunds.allowance(r);
                return base(r).withCompensation(c == null ? null : CompensationView.forStore(c, names.get(c.getDecidedBy())))
                        .withRefundContext(PayoutAccount.of(r), a == null ? null : a.getRefunded() - (c == null ? 0 : c.getAmount()),
                                a == null ? null : a.getRefundable(), interrupted(r))
                        .withHistory(byIssue.getOrDefault(r.getId(), List.of()), names.get(r.getHandledBy()));
            }).toList();
        }

        /** Họ tên tài khoản; null khi không có. */
        String name(UUID userId) {
            return userId == null ? null : users.findById(userId).map(User::getFullName).orElse(null);
        }

        /** Ticket kèm khoản hoàn / bồi thường ở dạng khách được xem (không tên người quyết, không chứng từ). */
        public IssueView view(IssueReport r) {
            return base(r).withCompensation(compensations.findByIssueId(r.getId()).map(CompensationView::forCustomer).orElse(null));
        }

        private boolean interrupted(IssueReport r) {
            if (r.getOrderId() == null) return false;
            return orders.findById(r.getOrderId()).filter(Order::isOpen).isPresent()
                    && legs.findByOrderIdOrderByLegNo(r.getOrderId()).stream()
                    .anyMatch(l -> l.getStatus() == com.laundry.order.OrderLeg.Status.INTERRUPTED);
        }

        private IssueView base(IssueReport r) {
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
                    r.getUpdatedAt(), r.getReporterRole(), r.getTarget(), name, contact, orderPaid,
                    r.getReporterId() != null && (reporter == null || !reporter.isDeleted()))
                    .withSuggestion(r.getSuggestedAmount());
        }
    }
}
