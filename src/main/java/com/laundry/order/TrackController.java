package com.laundry.order;

import com.laundry.assisted.LaundryJob;
import com.laundry.assisted.LaundryJobRepository;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Trang theo dõi đơn trên điện thoại, không cần tài khoản (khách vãng lai quét QR trên kiosk sau khi trả tiền). Như tiệm
 * tự phục vụ: khách ra ngoài trong lúc máy chạy vẫn biết giờ xong, hạn lấy đồ; lấy xong bấm "Đã lấy hết đồ"; để quên đồ thì
 * thấy nhân viên đang giữ và hạn nhận. Đơn giặt hộ qua tủ: thấy đơn đang ở bước nào, hạn trả đồ. Chỉ lộ những gì cần cho
 * việc đó (không SĐT, không mã giao dịch, không vé mở tủ). Không có QR thì tra bằng mã đơn + số điện thoại ({@link TrackLookup}).
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "Công khai · Theo dõi đơn")
public class TrackController {

    private final OrderRepository orders;
    private final OrderLegRepository legs;
    private final MachineRepository machines;
    private final BookingSupport support;
    private final QrCodes qr;
    private final MachineRunService runs;
    private final FoundItemService foundItems;
    private final LaundryJobRepository laundryJobs;
    private final TrackLookup lookup;
    private final com.laundry.issue.RefundTickets refunds;
    private final VoucherService vouchers;

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class TrackLeg {
        private final int legNo;
        private final Machine.Type machineType;
        private final String machineCode;
        /** Tên khách thấy của máy; null = chưa đặt, hiện số hiệu. */
        private final String machineName;
        private final OrderLeg.Status status;
        private final int cycleMinutes;
        private final Instant activationExpiresAt;
        private final Instant startedAt;
        private final Instant expectedEndAt;
        private final Instant finishedAt;
        private final Instant unloadDeadlineAt;
        /** Đồ có thể còn trong máy: nhân viên chưa xem lồng (UAT A4). */
        private final boolean drumCheckPending;
        /** Như {@link OrderViews.LegView}: máy giặt có khách kế tiếp lúc này, đồ phải ra trước (HT5-21). */
        private final Instant nextCustomerAt;
        private final int minutesAfterEnd;
        /** Lồng máy còn đồ của khách trước, đơn đang chờ nhân viên dọn. */
        private final boolean drumBlocked;
        /** Vì sao lượt bị gián đoạn; chỉ có khi lượt đang bị gián đoạn. */
        private final String interruptionReason;
        /** Khách đã bấm "Không sấy nữa" (HT3-03). */
        private final boolean skipped;
        /** Hạn bấm START của lượt chưa chạy: máy khóa lại thì quét vé mở lại được tới giờ này (HT3-06). */
        private final Instant startDeadlineAt;
        /** Như {@link OrderViews.LegView}: lượt sấy bị hủy vì sao và tiền thế nào (L4-06). */
        private final String cancelNote;
        /** Như {@link OrderViews.LegView}: máy đã khóa lại, quét lại vé ở kiosk để mở (L5-17). */
        private final boolean relocked;
        /** Lượt đang được giữ vì máy tự báo lỗi (L4-07), như {@link OrderViews.LegView}: mốc chót chờ máy hoạt động lại và câu cho khách; null = không giữ. */
        private final Instant faultHoldUntil;
        private final String faultHoldNote;

        public TrackLeg(int legNo, Machine.Type machineType, String machineCode, String machineName, OrderLeg.Status status, int cycleMinutes, Instant activationExpiresAt, Instant startedAt, Instant expectedEndAt, Instant finishedAt, Instant unloadDeadlineAt, boolean drumCheckPending, boolean drumBlocked, String interruptionReason, Instant nextCustomerAt, int minutesAfterEnd, boolean skipped, Instant startDeadlineAt, String cancelNote, boolean relocked, Instant faultHoldUntil, String faultHoldNote) {
            this.faultHoldUntil = faultHoldUntil;
            this.faultHoldNote = faultHoldNote;
            this.relocked = relocked;
            this.cancelNote = cancelNote;
            this.startDeadlineAt = startDeadlineAt;
            this.skipped = skipped;
            this.minutesAfterEnd = minutesAfterEnd;
            this.nextCustomerAt = nextCustomerAt;
            this.interruptionReason = interruptionReason;
            this.drumBlocked = drumBlocked;
            this.drumCheckPending = drumCheckPending;
            this.legNo = legNo;
            this.machineType = machineType;
            this.machineCode = machineCode;
            this.machineName = machineName;
            this.status = status;
            this.cycleMinutes = cycleMinutes;
            this.activationExpiresAt = activationExpiresAt;
            this.startedAt = startedAt;
            this.expectedEndAt = expectedEndAt;
            this.finishedAt = finishedAt;
            this.unloadDeadlineAt = unloadDeadlineAt;
        }
    }

    /** Đơn giặt hộ qua tủ: bước đang làm và các mốc thời gian. Không có vé / ngăn tủ: trang này không mở được tủ. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class TrackLaundry {
        private final LaundryJob.Stage stage;
        private final LaundryJob.Step processingStep;
        private final boolean express;
        private final boolean ironingRequested;
        private final Instant dropOffDeadlineAt;
        private final Instant droppedOffAt;
        private final Instant receivedAt;
        private final Instant dueAt;
        private final Instant readyAt;
        private final Instant freeStorageUntil;
        /** Phí giữ đồ mỗi ngày đang áp dụng; 0 = không tính phí, freeStorageUntil chỉ là mốc nên lấy đồ (UAT CU1-04). */
        private final long storageFeePerDay;
        /** Phí lưu tủ quá hạn đã cộng vào số phải trả (HT4-22). */
        private final long storageFeeAmount;
        private final Instant pickedUpAt;

        public TrackLaundry(LaundryJob.Stage stage, LaundryJob.Step processingStep, boolean express, boolean ironingRequested, Instant dropOffDeadlineAt, Instant droppedOffAt, Instant receivedAt, Instant dueAt, Instant readyAt, Instant freeStorageUntil, long storageFeePerDay, long storageFeeAmount, Instant pickedUpAt) {
            this.stage = stage;
            this.processingStep = processingStep;
            this.express = express;
            this.ironingRequested = ironingRequested;
            this.dropOffDeadlineAt = dropOffDeadlineAt;
            this.droppedOffAt = droppedOffAt;
            this.receivedAt = receivedAt;
            this.dueAt = dueAt;
            this.readyAt = readyAt;
            this.freeStorageUntil = freeStorageUntil;
            this.storageFeePerDay = storageFeePerDay;
            this.storageFeeAmount = storageFeeAmount;
            this.pickedUpAt = pickedUpAt;
        }

        static TrackLaundry of(LaundryJob j, long storageFeePerDay) {
            return new TrackLaundry(j.getStage(), j.getProcessingStep(), j.isExpress(), j.isIroningRequested(),
                    j.getDropOffDeadlineAt(), j.getDroppedOffAt(), j.getReceivedAt(), j.getDueAt(), j.getReadyAt(),
                    j.getFreeStorageUntil(), storageFeePerDay, j.getStorageFeeAmount(), j.getPickedUpAt());
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class TrackView {
        private final String code;
        private final Order.Service service;
        private final Order.Status status;
        private final Instant scheduledStartAt;
        private final Instant checkinDeadlineAt;
        private final List<TrackLeg> legs;
        private final List<FoundItemService.CustomerView> foundItems;
        /** Chỉ đơn giặt hộ; đơn tự giặt: null. */
        private final TrackLaundry laundry;
        /** Đơn giặt hộ: báo giá (null = chưa cân) và số còn phải trả, để khách không có tài khoản xem được (UAT G35, G37). */
        private final Long quotedAmount;
        private final Long remainingAmount;
        /** Đã trả, đã hoàn, yêu cầu hoàn tiền; null khi đơn chưa thu đồng nào (HT6-10). */
        private final com.laundry.issue.RefundTickets.RefundView refund;
        /** Vì sao cửa hàng hủy đơn, kèm gợi ý cho khách ({@link CancellationRules#closeHint}); không có thì null. */
        private final String closeHint;
        /** Đơn không gắn tài khoản (đặt ở kiosk): không nhận được thông báo, cửa hàng gọi số điện thoại đã để lại (HT5-10, HT5-13). */
        private final boolean guest;
        /** Check-out ở kiosk thì đơn này còn được mã giảm không ({@link VoucherService#rewardable}): trang chỉ hứa khi còn (L4-03). */
        private final boolean checkoutRewardable;

        public TrackView(String code, Order.Service service, Order.Status status, Instant scheduledStartAt, Instant checkinDeadlineAt, List<TrackLeg> legs, List<FoundItemService.CustomerView> foundItems, TrackLaundry laundry, Long quotedAmount, Long remainingAmount, com.laundry.issue.RefundTickets.RefundView refund, String closeHint, boolean guest, boolean checkoutRewardable) {
            this.checkoutRewardable = checkoutRewardable;
            this.guest = guest;
            this.refund = refund;
            this.closeHint = closeHint;
            this.code = code;
            this.service = service;
            this.status = status;
            this.scheduledStartAt = scheduledStartAt;
            this.checkinDeadlineAt = checkinDeadlineAt;
            this.legs = legs;
            this.foundItems = foundItems;
            this.laundry = laundry;
            this.quotedAmount = quotedAmount;
            this.remainingAmount = remainingAmount;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class LookupRequest {
        @NotBlank
        @Size(max = 32)
        private final String code;
        @NotBlank
        @Size(max = 32)
        private final String phone;

        public LookupRequest(String code, String phone) {
            this.code = code;
            this.phone = phone;
        }
    }

    @PostMapping("/api/public/track/lookup")
    @Operation(summary = "Tra cứu đơn bằng mã đơn + số điện thoại (không có QR): trả id và mã trang theo dõi")
    public TrackLookup.Link lookup(@Valid @RequestBody LookupRequest body, HttpServletRequest http) {
        return lookup.find(body.getCode(), body.getPhone(), http.getRemoteAddr());
    }

    @GetMapping("/api/public/track/{id}/{token}")
    @Operation(summary = "Theo dõi đơn bằng mã trên kiosk: máy, giờ xong, hạn lấy đồ, đồ bỏ quên đang được giữ")
    @Transactional(readOnly = true)
    public TrackView get(@PathVariable UUID id, @PathVariable String token) {
        return view(order(id, token));
    }

    @PostMapping("/api/public/track/{id}/{token}/unloaded")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Khách bấm \"Đã lấy hết đồ\": máy nhường ngay cho khách sau")
    public void unloaded(@PathVariable UUID id, @PathVariable String token) {
        Order o = order(id, token);
        if (o.getService() == Order.Service.LAUNDRY) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Đơn giặt hộ không dùng máy của khách");
        }
        runs.unloadedByCustomer(o.getId());
    }

    /** Tài khoản nhận tiền hoàn, cùng quy tắc với lệnh rút ví; {@code phone}: số điện thoại của đơn, để chắc đúng chủ đơn. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class RefundAccountBody {
        @NotBlank(message = "Nhập số điện thoại của đơn")
        @Size(max = 32)
        private final String phone;
        @NotBlank(message = "Chọn ngân hàng")
        @Size(max = 10)
        private final String bankBin;
        @Size(max = 120)
        private final String bankName;
        @NotBlank(message = "Nhập số tài khoản")
        @Size(max = 30)
        private final String accountNumber;
        @NotBlank(message = "Nhập tên chủ tài khoản")
        @Size(max = 120)
        private final String accountName;

        public RefundAccountBody(String phone, String bankBin, String bankName, String accountNumber, String accountName) {
            this.phone = phone;
            this.bankBin = bankBin;
            this.bankName = bankName;
            this.accountNumber = accountNumber;
            this.accountName = accountName;
        }
    }

    @PutMapping("/api/public/track/{id}/{token}/refund-account")
    @Operation(summary = "Khách kiosk điền / sửa tài khoản nhận tiền cho yêu cầu hoàn tiền hệ thống tự tạo, tới khi cửa hàng ghi"
            + " khoản hoàn; phải nhập đúng số điện thoại của đơn")
    @Transactional
    public TrackView refundAccount(@PathVariable UUID id, @PathVariable String token, @Valid @RequestBody RefundAccountBody body,
                                   HttpServletRequest http) {
        Order o = order(id, token);
        lookup.requirePhone(o, body.getPhone(), http.getRemoteAddr());
        refunds.savePayout(o.getId(), body.getBankBin(), body.getBankName(), body.getAccountNumber(), body.getAccountName());
        return view(o);
    }

    private Order order(UUID id, String token) {
        if (!qr.validTrackToken(id, token)) {
            throw BusinessException.notFound("đơn");
        }
        Optional<Order> found = orders.findById(id);
        if (!found.isPresent()) {
            throw BusinessException.notFound("đơn");
        }
        return found.get();
    }

    private TrackView view(Order o) {
        List<OrderLeg> ls = legs.findByOrderIdOrderByLegNo(o.getId());
        List<UUID> machineIds = new ArrayList<>();
        for (OrderLeg l : ls) {
            machineIds.add(l.getMachineId());
        }
        Map<UUID, String> codes = new HashMap<>();
        Map<UUID, String> names = new HashMap<>();
        java.util.Set<UUID> blocked = new java.util.HashSet<>();
        for (Machine m : machines.findAllById(machineIds)) {
            if (m.drumBlocked()) blocked.add(m.getId());
            codes.put(m.getId(), m.getCode());
            names.put(m.getId(), m.getDisplayName());
        }
        List<TrackLeg> trackLegs = new ArrayList<>();
        for (OrderLeg l : ls) {
            trackLegs.add(new TrackLeg(l.getLegNo(), l.getMachineType(), codes.get(l.getMachineId()), names.get(l.getMachineId()), l.getStatus(),
                    l.getCycleMinutes() + l.getExtraMinutes(), l.getActivationExpiresAt(), l.getStartedAt(),
                    l.getExpectedEndAt(), l.getFinishedAt(), support.unloadDeadline(o, l, ls), OrderViews.drumCheckPending(l),
                    l.notStarted() && blocked.contains(l.getMachineId()),
                    l.getStatus() == OrderLeg.Status.INTERRUPTED ? com.laundry.device.BoardErrors.reason(l.getInterruptionReason()) : null,
                    support.nextCustomerAt(o, l, ls), support.minutesAfterEnd(o, l, ls), l.skipped(),
                    l.notStarted() ? l.getStartDeadlineAt() : null,
                    CancellationRules.dryerNote(o, l, codes.get(l.getMachineId())), l.relocked(o.getService()),
                    support.faultHoldUntil(l), support.faultHoldNote(o, l, codes.get(l.getMachineId()))));
        }
        TrackLaundry laundry = null;
        Long quoted = null;
        if (o.getService() == Order.Service.LAUNDRY) {
            Optional<LaundryJob> job = laundryJobs.findById(o.getId());
            if (job.isPresent()) {
                laundry = TrackLaundry.of(job.get(), job.get().getStorageFeePerDay());
                quoted = job.get().getQuotedAmount();
            }
        }
        return new TrackView(o.getCode(), o.getService(), o.getStatus(), o.getScheduledStartAt(),
                o.getCheckinDeadlineAt(), trackLegs, foundItems.ofOrder(o.getId()), laundry,
                quoted, laundry == null ? null : o.isOpen() ? o.remainingAmount() : 0L,
                refunds.view(o.getId()), CancellationRules.closeHint(o), o.getCustomerId() == null,
                vouchers.rewardable(o));
    }
}
