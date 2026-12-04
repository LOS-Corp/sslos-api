package com.laundry.order;

import com.laundry.common.error.BusinessException;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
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
 * thấy nhân viên đang giữ và hạn nhận. Chỉ lộ những gì cần cho việc đó (không SĐT, không thanh toán).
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

        public TrackLeg(int legNo, Machine.Type machineType, String machineCode, String machineName, OrderLeg.Status status, int cycleMinutes, Instant activationExpiresAt, Instant startedAt, Instant expectedEndAt, Instant finishedAt, Instant unloadDeadlineAt) {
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

        public TrackView(String code, Order.Service service, Order.Status status, Instant scheduledStartAt, Instant checkinDeadlineAt, List<TrackLeg> legs, List<FoundItemService.CustomerView> foundItems) {
            this.code = code;
            this.service = service;
            this.status = status;
            this.scheduledStartAt = scheduledStartAt;
            this.checkinDeadlineAt = checkinDeadlineAt;
            this.legs = legs;
            this.foundItems = foundItems;
        }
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
        runs.unloadedByCustomer(order(id, token).getId());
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
        for (Machine m : machines.findAllById(machineIds)) {
            codes.put(m.getId(), m.getCode());
            names.put(m.getId(), m.getDisplayName());
        }
        int unloadMinutes = support.policy(o).getUnloadMinutes();
        List<TrackLeg> trackLegs = new ArrayList<>();
        for (OrderLeg l : ls) {
            trackLegs.add(new TrackLeg(l.getLegNo(), l.getMachineType(), codes.get(l.getMachineId()), names.get(l.getMachineId()), l.getStatus(),
                    l.getCycleMinutes() + l.getExtraMinutes(), l.getActivationExpiresAt(), l.getStartedAt(),
                    l.getExpectedEndAt(), l.getFinishedAt(), OrderViews.unloadDeadline(l, unloadMinutes)));
        }
        return new TrackView(o.getCode(), o.getService(), o.getStatus(), o.getScheduledStartAt(),
                o.getCheckinDeadlineAt(), trackLegs, foundItems.ofOrder(o.getId()));
    }
}
