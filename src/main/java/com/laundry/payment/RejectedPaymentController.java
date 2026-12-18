package com.laundry.payment;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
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
import java.util.UUID;

/**
 * Tiền về nhưng không ghi nhận (REJECTED): chủ cửa hàng và nhân viên xem; chỉ chủ cửa hàng đánh dấu đã trả lại
 * (quyền ở SecurityConfig).
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "Chủ cửa hàng · Tiền cần trả lại")
public class RejectedPaymentController {

    private final RejectedPaymentService service;

    @GetMapping("/api/owner/payments/rejected")
    @Operation(summary = "Khoản tiền về nhưng không ghi nhận cho đơn (muộn, sai số, trả trùng, không rõ phiếu); "
            + "settled = false (chưa trả lại, mặc định), true (đã trả lại), all. Chủ cửa hàng và nhân viên")
    public RejectedPaymentService.RejectedPage list(@RequestParam(defaultValue = "false") String settled,
                                                    @RequestParam(defaultValue = "0") int page,
                                                    @RequestParam(defaultValue = "20") int limit) {
        return service.list(parse(settled), page, limit);
    }

    @GetMapping("/api/owner/payments/rejected/summary")
    @Operation(summary = "Số khoản chưa trả lại và tổng tiền, cho mục Cần xử lý ở Tổng quan. Chủ cửa hàng và nhân viên")
    public RejectedPaymentService.Summary summary() {
        return service.summary();
    }

    @PostMapping("/api/owner/payments/rejected/{id}/settle")
    @Operation(summary = "Đánh dấu đã chuyển trả khoản này cho khách, ghi chú bắt buộc (ít nhất 3 ký tự). Chỉ chủ cửa hàng; "
            + "409 nếu khoản đã được ghi nhận cho đơn hoặc đã đánh dấu trả lại")
    public SettledView settle(@PathVariable UUID id, @RequestBody SettleBody body) {
        Payment p = service.settle(id, body == null ? null : body.getNote());
        return new SettledView(p.getId(), p.getSettledAt(), p.getSettledBy(), p.getSettledNote());
    }

    static RejectedPaymentService.Settled parse(String settled) {
        if ("true".equalsIgnoreCase(settled)) return RejectedPaymentService.Settled.SETTLED;
        if ("all".equalsIgnoreCase(settled)) return RejectedPaymentService.Settled.ALL;
        return RejectedPaymentService.Settled.PENDING;
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class SettleBody {
        private final String note;

        public SettleBody(String note) {
            this.note = note;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class SettledView {
        private final UUID id;
        private final Instant settledAt;
        /** Id người đánh dấu (chủ cửa hàng); danh sách GET trả kèm tên. */
        private final UUID settledBy;
        private final String settledNote;

        public SettledView(UUID id, Instant settledAt, UUID settledBy, String settledNote) {
            this.id = id;
            this.settledAt = settledAt;
            this.settledBy = settledBy;
            this.settledNote = settledNote;
        }
    }
}
