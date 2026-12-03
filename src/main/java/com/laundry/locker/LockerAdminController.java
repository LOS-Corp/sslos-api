package com.laundry.locker;

import com.laundry.audit.AuditService;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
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
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.UUID;
import java.util.stream.IntStream;

@RestController
@RequiredArgsConstructor
@Tag(name = "Quản lý tủ locker")
public class LockerAdminController {

    private final LockerRepository lockers;
    private final LockerCompartmentRepository compartments;
    private final AuditService audit;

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
        @Size(max = 500)
        private final String reason;

        public SyncCompartments(int count, String reason) {
            this.count = count;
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

        public CompartmentView(UUID id, int no, String adminStatus, Boolean doorClosed, Boolean unlocked, Instant stateUpdatedAt) {
            this.id = id;
            this.no = no;
            this.adminStatus = adminStatus;
            this.doorClosed = doorClosed;
            this.unlocked = unlocked;
            this.stateUpdatedAt = stateUpdatedAt;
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
        private final List<CompartmentView> compartments;

        public LockerView(UUID id, String code, String name, String adminStatus, List<CompartmentView> compartments) {
            this.id = id;
            this.code = code;
            this.name = name;
            this.adminStatus = adminStatus;
            this.compartments = compartments;
        }
    }

    @GetMapping({"/api/admin/lockers", "/api/owner/lockers", "/api/staff/lockers"})
    @Transactional(readOnly = true)
    public List<LockerView> list() {
        return lockers.findAll().stream().map(this::view).toList();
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
        compartments.saveAll(IntStream.rangeClosed(1, body.getCompartments()).mapToObj(no -> {
            LockerCompartment c = new LockerCompartment();
            c.setLockerId(l.getId());
            c.setCompartmentNo(no);
            return c;
        }).toList());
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
        Locker l = lockers.findById(id).orElseThrow(() -> BusinessException.notFound("tủ locker"));
        Set<Integer> existing = compartments.findByLockerIdOrderByCompartmentNo(id).stream()
                .map(LockerCompartment::getCompartmentNo).collect(Collectors.toSet());
        List<Integer> added = IntStream.rangeClosed(1, body.getCount()).filter(no -> !existing.contains(no)).boxed().toList();
        if (!added.isEmpty()) {
            compartments.saveAll(added.stream().map(no -> {
                LockerCompartment c = new LockerCompartment();
                c.setLockerId(id);
                c.setCompartmentNo(no);
                return c;
            }).toList());
            compartments.flush();
            audit.user("LOCKER_COMPARTMENTS_ADDED", "locker", id.toString(),
                    body.getReason() == null || body.getReason().isBlank() ? "Thêm ngăn cho tủ " + l.getCode() : body.getReason().strip(),
                    Map.of("compartments", existing.size()), Map.of("added", added));
        }
        return view(l);
    }

    private LockerView view(Locker l) {
        return new LockerView(l.getId(), l.getCode(), l.getName(), l.getAdminStatus(),
                compartments.findByLockerIdOrderByCompartmentNo(l.getId()).stream()
                        .map(c -> new CompartmentView(c.getId(), c.getCompartmentNo(), c.getAdminStatus(),
                                c.getDoorClosed(), c.getUnlocked(), c.getStateUpdatedAt())).toList());
    }
}
