package com.laundry.locker;

import com.laundry.audit.AuditService;
import com.laundry.common.Reasons;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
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
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@RestController
@RequiredArgsConstructor
@Tag(name = "Quản lý tủ locker")
public class LockerAdminController {

    private final LockerRepository lockers;
    private final LockerCompartmentRepository compartments;
    private final AuditService audit;
    private final com.laundry.device.DeviceCommandService devices;
    private final com.laundry.assisted.LockerAssignmentRepository assignments;
    private final com.laundry.order.BookingSupport support;
    private final com.laundry.realtime.RealtimePublisher realtime;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class CreateLocker {
        @NotBlank
        @Pattern(regexp = "^[A-Z0-9-]{1,10}$")
        private final String code;
        @Size(max = 120)
        private final String name;
        @Min(1)
        @Max(24)
        private final int compartments;

        public CreateLocker(String code, String name, int compartments) {
            this.code = code;
            this.name = name;
            this.compartments = compartments;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class SyncCompartments {
        @Min(1)
        @Max(24)
        private final int count;
        @Size(max = 255)
        private final String reason;

        public SyncCompartments(int count, String reason) {
            this.count = count;
            this.reason = reason;
        }
    }

    /** Trạng thái do người đặt, lý do bắt buộc. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class CompartmentStatusBody {
        @NotNull
        @Pattern(regexp = "^(ACTIVE|OUT_OF_SERVICE)$", message = "Trạng thái ngăn không hợp lệ")
        private final String status;
        private final String reason;

        public CompartmentStatusBody(String status, String reason) {
            this.status = status;
            this.reason = reason;
        }
    }

    /** Như {@link CompartmentStatusBody} cho cả tủ. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class LockerStatusBody {
        @NotNull
        @Pattern(regexp = "^(ACTIVE|MAINTENANCE|RETIRED)$", message = "Trạng thái tủ không hợp lệ")
        private final String status;
        private final String reason;

        public LockerStatusBody(String status, String reason) {
            this.status = status;
            this.reason = reason;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class CompartmentView {
        private final UUID id;
        private final int no;
        private final String adminStatus;
        private final Boolean doorClosed;
        private final Boolean unlocked;
        private final Instant stateUpdatedAt;
        /** Đơn đang giữ ngăn (HT4-09); null khi ngăn trống. */
        private final HoldingView holding;

        public CompartmentView(UUID id, int no, String adminStatus, Boolean doorClosed, Boolean unlocked, Instant stateUpdatedAt,
                               HoldingView holding) {
            this.holding = holding;
            this.id = id;
            this.no = no;
            this.adminStatus = adminStatus;
            this.doorClosed = doorClosed;
            this.unlocked = unlocked;
            this.stateUpdatedAt = stateUpdatedAt;
        }
    }

    /** Đồ của ai đang ở ngăn: để nhân viên không mở nhầm ngăn khi kiểm tra. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class HoldingView {
        private final String orderCode;
        /** DROP_OFF: ngăn gửi đồ; PICK_UP: ngăn trả đồ; FOUND_ITEM: đồ bỏ quên. */
        private final com.laundry.assisted.LockerAssignment.Purpose purpose;
        /** Giai đoạn đơn giặt hộ; null với đồ bỏ quên. */
        private final com.laundry.assisted.LaundryJob.Stage stage;
        /** Ngăn đã từng mở ở lần giữ này nên có thể đang có đồ; false: mới giữ chỗ, chờ khách gửi hoặc chờ nhân viên cất. */
        private final boolean hasItems;

        public HoldingView(String orderCode, com.laundry.assisted.LockerAssignment.Purpose purpose,
                           com.laundry.assisted.LaundryJob.Stage stage, boolean hasItems) {
            this.orderCode = orderCode;
            this.purpose = purpose;
            this.stage = stage;
            this.hasItems = hasItems;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class LockerView {
        private final UUID id;
        private final String code;
        private final String name;
        private final String adminStatus;
        /** Bo của tủ đã gắn và đang kết nối; false thì trạng thái cửa/khóa của ngăn là số cũ (UAT A1b). */
        private final boolean online;
        private final List<CompartmentView> compartments;

        public LockerView(UUID id, String code, String name, String adminStatus, boolean online, List<CompartmentView> compartments) {
            this.id = id;
            this.code = code;
            this.name = name;
            this.adminStatus = adminStatus;
            this.online = online;
            this.compartments = compartments;
        }
    }

    @GetMapping({"/api/admin/lockers", "/api/owner/lockers", "/api/staff/lockers"})
    @Transactional(readOnly = true)
    public List<LockerView> list() {
        List<LockerView> result = new ArrayList<>();
        for (Locker l : lockers.findAll()) {
            result.add(view(l));
        }
        return result;
    }

    @PostMapping("/api/owner/lockers")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public LockerView create(@Valid @RequestBody CreateLocker body) {
        if (lockers.existsByCode(body.getCode())) throw new BusinessException(ErrorCode.CONFLICT, "Mã tủ đã tồn tại");
        Locker l = new Locker();
        l.setCode(body.getCode());
        l.setName(body.getName());
        lockers.saveAndFlush(l);
        List<LockerCompartment> created = new ArrayList<>();
        for (int no = 1; no <= body.getCompartments(); no++) {
            LockerCompartment c = new LockerCompartment();
            c.setLockerId(l.getId());
            c.setCompartmentNo(no);
            created.add(c);
        }
        compartments.saveAll(created);
        audit.user("LOCKER_CREATED", "locker", l.getId().toString(), "Thêm tủ " + l.getCode(), null,
                Map.of("compartments", body.getCompartments()));
        return view(l);
    }

    /**
     * Tạo các ngăn còn thiếu từ 1 tới {@code count} (khớp số cửa thật của tủ); không bao giờ xóa ngăn đã có.
     * Chỉ chủ cửa hàng (setup tủ); Nhân viên chỉ xem và mở ngăn; Quản trị viên không đụng vào tủ.
     */
    @PostMapping("/api/staff/lockers/{id}/compartments")
    @Transactional
    public LockerView syncCompartments(@PathVariable UUID id, @Valid @RequestBody SyncCompartments body) {
        Actor.User user = Actor.user();
        if (!user.has(Role.OWNER)) throw new BusinessException(ErrorCode.FORBIDDEN);
        Optional<Locker> found = lockers.findById(id);
        if (!found.isPresent()) {
            throw BusinessException.notFound("tủ locker");
        }
        Locker l = found.get();
        Set<Integer> existing = new HashSet<>();
        for (LockerCompartment c : compartments.findByLockerIdOrderByCompartmentNo(id)) {
            existing.add(c.getCompartmentNo());
        }
        // Các số ngăn từ 1 tới count chưa có trong tủ
        List<Integer> added = new ArrayList<>();
        for (int no = 1; no <= body.getCount(); no++) {
            if (!existing.contains(no)) {
                added.add(no);
            }
        }
        if (!added.isEmpty()) {
            List<LockerCompartment> created = new ArrayList<>();
            for (Integer no : added) {
                LockerCompartment c = new LockerCompartment();
                c.setLockerId(id);
                c.setCompartmentNo(no);
                created.add(c);
            }
            compartments.saveAll(created);
            compartments.flush();
            audit.user("LOCKER_COMPARTMENTS_ADDED", "locker", id.toString(),
                    body.getReason() == null || body.getReason().isBlank() ? "Thêm ngăn cho tủ " + l.getCode() : body.getReason().strip(),
                    Map.of("compartments", existing.size()), Map.of("added", added));
        }
        return view(l);
    }

    /**
     * Nhân viên ngừng dùng / dùng lại một ngăn (KT-11). Ngăn đang giữ đồ vẫn đánh dấu được: đồ trong ngăn lấy ra như thường,
     * chỉ không cấp ngăn cho đơn mới; vé gửi đồ chưa mở ngăn thì tự đổi ngăn khi khách quét.
     */
    @PatchMapping("/api/staff/lockers/{id}/compartments/{no}/status")
    @Transactional
    public LockerView compartmentStatus(@PathVariable UUID id, @PathVariable int no,
                                        @Valid @RequestBody CompartmentStatusBody body) {
        String reason = Reasons.require(body.getReason());
        Locker l = lockers.findById(id).orElseThrow(() -> BusinessException.notFound("tủ locker"));
        LockerCompartment c = compartments.findByLockerIdAndCompartmentNo(id, no)
                .orElseThrow(() -> BusinessException.notFound("ngăn tủ"));
        String before = c.getAdminStatus();
        if (before.equals(body.getStatus())) return view(l);
        c.setAdminStatus(body.getStatus());
        audit.user("LOCKER_COMPARTMENT_STATUS_CHANGED", "locker", id.toString(), reason,
                Map.of("compartment", no, "status", before), Map.of("compartment", no, "status", body.getStatus()));
        realtime.lockerChanged(id, "COMPARTMENT_STATUS");
        return view(l);
    }

    /** Chủ cửa hàng đổi trạng thái cả tủ (KT-11). Ngừng dùng hẳn thì mọi ngăn phải trống; bảo trì thì chỉ ngừng cấp ngăn mới. */
    @PatchMapping("/api/owner/lockers/{id}/status")
    @Transactional
    public LockerView lockerStatus(@PathVariable UUID id, @Valid @RequestBody LockerStatusBody body) {
        String reason = Reasons.require(body.getReason());
        // Cùng khóa với nơi cấp ngăn: không để một đơn vừa được cấp ngăn trong lúc tủ ngừng dùng.
        support.lockSchedule();
        Locker l = lockers.findById(id).orElseThrow(() -> BusinessException.notFound("tủ locker"));
        String before = l.getAdminStatus();
        if (before.equals(body.getStatus())) return view(l);
        if ("RETIRED".equals(body.getStatus())) {
            List<Integer> held = new ArrayList<>();
            for (LockerCompartment c : compartments.findByLockerIdOrderByCompartmentNo(id)) {
                if (assignments.findFirstByCompartmentIdAndActiveTrue(c.getId()).isPresent()) held.add(c.getCompartmentNo());
            }
            if (!held.isEmpty()) {
                throw new BusinessException(ErrorCode.CONFLICT, "Tủ " + l.getCode() + " còn ngăn đang giữ cho khách (ngăn "
                        + held.stream().map(String::valueOf).collect(Collectors.joining(", "))
                        + "). Trả hết đồ rồi đổi lại, hoặc chọn Bảo trì để ngừng cấp ngăn mới.");
            }
        }
        l.setAdminStatus(body.getStatus());
        audit.user("LOCKER_STATUS_CHANGED", "locker", id.toString(), reason, Map.of("status", before),
                Map.of("status", body.getStatus()));
        realtime.lockerChanged(id, "LOCKER_STATUS");
        return view(l);
    }

    private HoldingView holding(UUID compartmentId) {
        String sql = "select o.code, a.purpose, j.stage, a.open_count > 0 or coalesce(j.stage in ('DROPPED_OFF', 'READY'), false)\n"
                + "from locker_assignments a join orders o on o.id = a.order_id\n"
                + "left join laundry_jobs j on j.order_id = a.order_id and a.purpose <> 'FOUND_ITEM'\n"
                + "where a.compartment_id = ? and a.active limit 1\n";
        List<HoldingView> held = jdbc.query(sql, (rs, n) -> new HoldingView(rs.getString(1),
                com.laundry.assisted.LockerAssignment.Purpose.valueOf(rs.getString(2)),
                rs.getString(3) == null ? null : com.laundry.assisted.LaundryJob.Stage.valueOf(rs.getString(3)), rs.getBoolean(4)), compartmentId);
        return held.isEmpty() ? null : held.get(0);
    }

    private LockerView view(Locker l) {
        List<CompartmentView> compartmentViews = new ArrayList<>();
        for (LockerCompartment c : compartments.findByLockerIdOrderByCompartmentNo(l.getId())) {
            compartmentViews.add(new CompartmentView(c.getId(), c.getCompartmentNo(), c.getAdminStatus(),
                    c.getDoorClosed(), c.getUnlocked(), c.getStateUpdatedAt(), holding(c.getId())));
        }
        return new LockerView(l.getId(), l.getCode(), l.getName(), l.getAdminStatus(), devices.isLockerOnline(l.getId()),
                compartmentViews);
    }
}
