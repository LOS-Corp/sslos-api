package com.laundry.machine;

import com.laundry.audit.AuditService;
import com.laundry.common.Reasons;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.issue.IssueReportRepository;
import com.laundry.machine.MachineDtos.CreateMachine;
import com.laundry.machine.MachineDtos.MachineView;
import com.laundry.machine.MachineDtos.MaintenanceView;
import com.laundry.machine.MachineDtos.PackView;
import com.laundry.machine.MachineDtos.UpdateMachine;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class MachineService {

    private final MachineRepository machines;
    private final PriceProfileRepository profiles;
    private final DryerTimePackRepository packs;
    private final MachineReservationRepository reservations;
    private final MachineStatusResolver statusResolver;
    private final IssueReportRepository issues;
    private final AuditService audit;
    private final ApplicationEventPublisher events;
    private final JdbcTemplate jdbc;
    private final com.laundry.realtime.RealtimePublisher realtime;
    private final EquipmentUsage usage;
    private final Clock clock;
    private final NotificationService notifications;
    private final PriceProfileService pricing;

    public Machine get(UUID id) {
        Optional<Machine> found = machines.findById(id);
        if (!found.isPresent()) {
            throw BusinessException.notFound("máy");
        }
        return found.get();
    }

    @Transactional(readOnly = true)
    /** Danh sách cho khách (web khách, kiosk): bỏ máy đang lắp đặt, chưa đưa vào hoạt động (UAT B9a). */
    public List<MachineView> listPublic() {
        // Không kèm số khách báo lỗi: danh sách này cho khách (UAT N4).
        return publicOnly(list(false, false));
    }

    static List<MachineView> publicOnly(List<MachineView> all) {
        List<MachineView> out = new ArrayList<>();
        for (MachineView v : all) {
            // Lý do khóa là ghi chú nội bộ của nhân viên: khách chỉ biết máy tạm ngừng (HT6-14).
            if (MachineStatusResolver.opened(v.getDeploymentStatus())) out.add(v.withoutStaffNote());
        }
        return out;
    }

    public List<MachineView> list(boolean includeRetired) {
        return list(includeRetired, true);
    }

    private List<MachineView> list(boolean includeRetired, boolean withFaults) {
        List<Machine> all = includeRetired ? machines.listAll() : machines.listInService();
        Map<UUID, MachineStatusResolver.Live> live = statusResolver.resolve(all);
        Map<UUID, String> names = new java.util.HashMap<>();
        for (PriceProfile p : profiles.findAll()) {
            names.put(p.getId(), p.getName());
        }
        Map<UUID, IssueReportRepository.OpenMachineFaults> faults = Map.of();
        if (withFaults) {
            List<UUID> ids = new ArrayList<>();
            for (Machine m : all) ids.add(m.getId());
            faults = issues.openMachineFaults(ids);
        }
        // H7: giá đang áp lúc trả lời, một bảng giá theo giờ cho cả danh sách.
        PriceProfileService.Pricer pricer = pricing.pricer();
        Instant now = clock.instant();
        List<MachineView> result = new ArrayList<>();
        for (Machine m : all) {
            MachineStatusResolver.Live machineLive = live.get(m.getId());
            List<PackView> machinePacks = packViews(m);
            String profileName = names.get(m.getPriceProfileId());
            result.add(withFaults(MachineView.of(m, machineLive, machinePacks, profileName, pricer.quote(m, now)), faults.get(m.getId())));
        }
        return withFaults ? withStarts(result) : result;
    }

    /** Máy đang chờ bấm START: kèm mã đơn và hạn, để nhân viên biết đang chờ ai (HT3-16). */
    private List<MachineView> withStarts(List<MachineView> views) {
        boolean waiting = false;
        for (MachineView v : views) {
            if (v.getDisplayStatus() == MachineStatusResolver.DisplayStatus.AWAITING_START) waiting = true;
        }
        if (!waiting) return views;
        Map<UUID, Object[]> starts = new java.util.HashMap<>();
        jdbc.query("select l.machine_id, o.code, l.activation_expires_at from order_legs l join orders o on o.id = l.order_id\n"
                + "where l.status = 'ACTIVATED'\n"
                + "union all\n"
                + "select r.machine_id, o.code, r.authorized_until from laundry_machine_runs r join orders o on o.id = r.order_id\n"
                + "where r.status = 'AUTHORIZED'", (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
            Timestamp by = rs.getTimestamp(3);
            starts.put(rs.getObject(1, UUID.class), new Object[]{rs.getString(2), by == null ? null : by.toInstant()});
        });
        List<MachineView> out = new ArrayList<>();
        for (MachineView v : views) {
            Object[] start = v.getDisplayStatus() == MachineStatusResolver.DisplayStatus.AWAITING_START ? starts.get(v.getId()) : null;
            out.add(start == null ? v : v.withStart((String) start[0], (Instant) start[1]));
        }
        return out;
    }

    @Transactional(readOnly = true)
    public MachineView view(UUID id) {
        Machine m = get(id);
        String profileName = null;
        if (m.getPriceProfileId() != null) {
            Optional<PriceProfile> profile = profiles.findById(m.getPriceProfileId());
            if (profile.isPresent()) {
                profileName = profile.get().getName();
            }
        }
        return withFaults(MachineView.of(m, statusResolver.resolve(m), packViews(m), profileName,
                pricing.quote(m, clock.instant())),
                issues.openMachineFaults(List.of(id)).get(id));
    }

    private static MachineView withFaults(MachineView v, IssueReportRepository.OpenMachineFaults f) {
        return f == null ? v : v.withFaults(f.getCount(), f.getLastReportedAt());
    }

    // ---- Danh mục máy ----

    @Transactional
    public MachineView create(CreateMachine body) {
        Optional<Machine> sameCode = machines.findByCode(body.getCode());
        if (sameCode.isPresent()) {
            if (sameCode.get().getAdminStatus() == Machine.AdminStatus.RETIRED) {
                throw new BusinessException(ErrorCode.CONFLICT, "Mã " + sameCode.get().getCode()
                        + " thuộc máy đã ngừng dùng. Mở lại máy đó hoặc chọn mã khác.",
                        Map.of("retiredMachineCode", sameCode.get().getCode()));
            }
            throw new BusinessException(ErrorCode.CONFLICT, "Số hiệu máy đã tồn tại");
        }
        Machine m = new Machine();
        m.setCode(body.getCode());
        m.setDisplayName(cleanName(body.getDisplayName()));
        m.setMachineType(body.getType());
        m.setCapacityKg(body.getCapacityKg());
        m.setCycleMinutes(body.getCycleMinutes());
        m.setAutoDosing(body.isAutoDosing());
        m.setDisplayOrder(body.getDisplayOrder());
        machines.saveAndFlush(m);
        audit.user("MACHINE_CREATED", "machine", m.getId().toString(), "Thêm máy " + m.getCode(), null,
                Map.of("code", m.getCode(), "type", m.getMachineType(), "capacityKg", m.getCapacityKg()));
        return view(m.getId());
    }

    @Transactional
    public MachineView update(UUID id, UpdateMachine body) {
        Machine m = get(id);
        // V7: hộp mở từ bản cũ (tab khác vừa lưu) thì từ chối thay vì ghi đè im lặng.
        BusinessException.requireFresh(body.getExpectedVersion(), m.getVersion());
        Map<String, Object> before = new LinkedHashMap<>();
        Map<String, Object> after = new LinkedHashMap<>();
        if (body.getDisplayName() != null) {
            String name = cleanName(body.getDisplayName());
            if (!java.util.Objects.equals(name, m.getDisplayName())) {
                before.put("displayName", m.getDisplayName());
                after.put("displayName", name);
                m.setDisplayName(name);
            }
        }
        if (body.getCapacityKg() != null && body.getCapacityKg().compareTo(m.getCapacityKg()) != 0) {
            before.put("capacityKg", m.getCapacityKg());
            after.put("capacityKg", body.getCapacityKg());
            m.setCapacityKg(body.getCapacityKg());
            // Profile giá theo công suất chỉ áp cho đúng số kg: đổi công suất thì máy tách khỏi profile đó.
            boolean capacityBound = false;
            if (m.getPriceProfileId() != null) {
                Optional<PriceProfile> profile = profiles.findById(m.getPriceProfileId());
                if (profile.isPresent()) {
                    PriceProfile p = profile.get();
                    capacityBound = p.getCapacityKg() != null
                            && p.getCapacityKg().compareTo(body.getCapacityKg()) != 0;
                }
            }
            if (capacityBound) detachProfile(m, before, after);
        }
        if (body.getCycleMinutes() != null && body.getCycleMinutes() != m.getCycleMinutes()) {
            before.put("cycleMinutes", m.getCycleMinutes());
            after.put("cycleMinutes", body.getCycleMinutes());
            m.setCycleMinutes(body.getCycleMinutes());
            detachProfile(m, before, after);
        }
        if (body.getAutoDosing() != null) m.setAutoDosing(body.getAutoDosing());
        if (body.getDisplayOrder() != null) m.setDisplayOrder(body.getDisplayOrder());
        audit.user("MACHINE_UPDATED", "machine", id.toString(), Reasons.require(body.getReason()), before, after);
        // Đẩy thay đổi xuống để view trả version mới (client giữ làm mốc cho lần sửa sau).
        machines.flush();
        return view(id);
    }

    /** Đổi giá (§2: thao tác nhạy cảm). Đơn đã đặt giữ giá cũ (order_legs.price_amount). */
    @Transactional
    public MachineView setPrice(UUID id, Long price, String reason) {
        Machine m = get(id);
        Map<String, Object> before = mapOf("priceVnd", m.getPriceVnd());
        Map<String, Object> after = mapOf("priceVnd", price);
        m.setPriceVnd(price);
        // Đặt giá riêng là tách khỏi profile, kể cả khi giữ nguyên số tiền.
        detachProfile(m, before, after);
        audit.user("MACHINE_PRICE_CHANGED", "machine", id.toString(), Reasons.require(reason), before, after);
        return view(id);
    }

    /** Đặt giá/số phút riêng cho một máy đang gắn profile: máy tách khỏi profile, sửa profile sau này không đổi máy này. */
    private static void detachProfile(Machine m, Map<String, Object> before, Map<String, Object> after) {
        if (m.getPriceProfileId() == null) return;
        before.put("priceProfileId", m.getPriceProfileId());
        after.put("priceProfileId", null);
        m.setPriceProfileId(null);
    }

    /**
     * Nhân viên chuyển máy sang Lỗi / Bảo trì / Ngừng dùng, hoặc trả về dùng được.
     * Các đơn đã gán cho máy được xử lý ngay theo §12 (module đặt lượt nghe {@link MachineAvailabilityChanged}).
     */
    @Transactional
    public MachineView setStatus(UUID id, Machine.AdminStatus status, String rawReason) {
        String reason = Reasons.require(rawReason);
        Optional<Machine> locked = machines.lock(id);
        if (!locked.isPresent()) {
            throw BusinessException.notFound("máy");
        }
        Machine m = locked.get();
        Machine.AdminStatus before = m.getAdminStatus();
        if (before == status) return view(id);
        if (status != Machine.AdminStatus.ACTIVE) usage.requireNotRunning(id);
        m.setAdminStatus(status);
        m.setStatusReason(status == Machine.AdminStatus.ACTIVE ? null : reason);
        m.setStatusChangedAt(clock.instant());
        // Lỗi / bảo trì / ngừng dùng: muốn cho thuê lại phải self-test đạt rồi đưa vào hoạt động (mục Lắp đặt).
        if (status != Machine.AdminStatus.ACTIVE) m.requireRetest(clock.instant());
        m.setStatusChangedBy(Actor.userId());
        audit.user("MACHINE_STATUS_CHANGED", "machine", id.toString(), reason, Map.of("status", before),
                Map.of("status", status));
        // Lý do này tới khách khi đơn bị chuyển / hủy: câu cố định, ghi chú của nhân viên chỉ ở máy và nhật ký (HT6-14).
        events.publishEvent(new MachineAvailabilityChanged(id, status == Machine.AdminStatus.ACTIVE, pausedReason(m.getCode())));
        lockedByStaff(m, reason);
        return view(id);
    }

    /** Câu cho khách khi cửa hàng cho máy ngừng nhận khách. */
    public static String pausedReason(String code) {
        return "Máy " + code + " tạm ngừng để kiểm tra";
    }

    /** (7) Nhân viên (không phải chủ cửa hàng) cho máy ngừng nhận khách: chủ cửa hàng được báo kèm lý do. */
    private void lockedByStaff(Machine m, String reason) {
        if (m.getAdminStatus() == Machine.AdminStatus.ACTIVE) return;
        Actor.User me = Actor.user();
        if (!me.has(Role.STAFF) || me.has(Role.OWNER)) return;
        String state = m.getAdminStatus() == Machine.AdminStatus.MAINTENANCE ? "bảo trì"
                : m.getAdminStatus() == Machine.AdminStatus.ERROR ? "lỗi" : "ngừng dùng";
        notifications.notifyRole(Set.of(Role.OWNER), Notification.Type.MACHINE_LOCKED_BY_STAFF,
                "Nhân viên chuyển máy " + m.getCode() + " sang " + state, "Lý do: " + reason + ".",
                "/admin/machines/" + m.getCode(), NotificationService.MEDIUM,
                "machine-locked:" + m.getId() + ":" + m.getStatusChangedAt().getEpochSecond());
    }

    // ---- Gói sấy thêm ----

    @Transactional
    public PackView addPack(UUID machineId, MachineDtos.PackBody body) {
        Machine m = get(machineId);
        if (m.getMachineType() != Machine.Type.DRYER) {
            throw new BusinessException(ErrorCode.MACHINE_TYPE_MISMATCH, "Chỉ máy sấy mới có gói sấy thêm");
        }
        DryerTimePack p = new DryerTimePack();
        p.setMachineId(machineId);
        p.setMinutes(body.getMinutes());
        p.setPriceVnd(body.getPriceVnd());
        p.setActive(body.isActive());
        packs.saveAndFlush(p);
        Map<String, Object> before = new LinkedHashMap<>();
        Map<String, Object> after = new LinkedHashMap<>(Map.of("minutes", body.getMinutes(), "priceVnd", body.getPriceVnd()));
        detachProfile(m, before, after);
        audit.user("DRYER_PACK_ADDED", "machine", machineId.toString(), Reasons.require(body.getReason()), before, after);
        return PackView.of(p);
    }

    @Transactional
    public PackView updatePack(UUID machineId, UUID packId, MachineDtos.PackBody body) {
        Optional<DryerTimePack> found = packs.findById(packId);
        if (!found.isPresent() || !found.get().getMachineId().equals(machineId)) {
            throw BusinessException.notFound("gói sấy");
        }
        DryerTimePack p = found.get();
        Map<String, Object> before = new LinkedHashMap<>(Map.of("minutes", p.getMinutes(), "priceVnd", p.getPriceVnd(), "active", p.isActive()));
        Map<String, Object> after = new LinkedHashMap<>(Map.of("minutes", body.getMinutes(), "priceVnd", body.getPriceVnd(), "active", body.isActive()));
        p.setMinutes(body.getMinutes());
        p.setPriceVnd(body.getPriceVnd());
        p.setActive(body.isActive());
        detachProfile(get(machineId), before, after);
        audit.user("DRYER_PACK_CHANGED", "machine", machineId.toString(), Reasons.require(body.getReason()), before, after);
        return PackView.of(p);
    }

    // ---- Lịch bảo trì (§6.3) ----

    public List<MaintenanceView> maintenance(UUID machineId) {
        List<MachineReservation> upcoming = reservations.upcomingMaintenance(machineId, clock.instant());
        List<MaintenanceView> result = new ArrayList<>();
        for (MachineReservation r : upcoming) {
            result.add(MaintenanceView.of(r));
        }
        return result;
    }

    /** Trùng lượt đã đặt thì từ chối và liệt kê đơn bị trùng; chủ cửa hàng chuyển/hủy đơn trước (§16). */
    @Transactional
    public MaintenanceView addMaintenance(UUID machineId, Instant startsAt, Instant endsAt, String rawReason) {
        String reason = Reasons.require(rawReason);
        get(machineId);
        if (!endsAt.isAfter(startsAt)) throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Giờ kết thúc phải sau giờ bắt đầu");
        List<String> clashing = jdbc.queryForList("select distinct coalesce(o.code, 'BẢO TRÌ') from machine_reservations r\n"
                + "left join order_legs l on l.reservation_id = r.id left join laundry_machine_runs lr on lr.reservation_id = r.id\n"
                + "left join orders o on o.id = coalesce(l.order_id, lr.order_id)\n"
                + "where r.machine_id = ? and r.active and r.starts_at < ? and r.ends_at > ?\n",
                String.class, machineId, Timestamp.from(endsAt), Timestamp.from(startsAt));
        if (!clashing.isEmpty()) {
            throw new BusinessException(ErrorCode.SCHEDULE_CONFLICT,
                    "Khoảng bảo trì trùng " + clashing.size() + " lượt đã có (" + EquipmentUsage.join(clashing)
                            + "); chuyển hoặc hủy các đơn đó trước",
                    Map.of("orders", clashing));
        }
        MachineReservation r = new MachineReservation();
        r.setMachineId(machineId);
        r.setKind(MachineReservation.Kind.MAINTENANCE);
        r.setStartsAt(startsAt);
        r.setEndsAt(endsAt);
        r.setNote(reason);
        r.setCreatedBy(Actor.userId());
        reservations.saveAndFlush(r);
        realtime.machineChanged(machineId, "MAINTENANCE_SCHEDULED");
        audit.user("MACHINE_MAINTENANCE_SCHEDULED", "machine", machineId.toString(), reason, null,
                Map.of("startsAt", startsAt.toString(), "endsAt", endsAt.toString()));
        return MaintenanceView.of(r);
    }

    @Transactional
    public void cancelMaintenance(UUID machineId, UUID reservationId, String reason) {
        Optional<MachineReservation> locked = reservations.lock(reservationId);
        if (!locked.isPresent()) {
            throw BusinessException.notFound("lịch bảo trì");
        }
        MachineReservation r = locked.get();
        if (!r.getMachineId().equals(machineId) || r.getKind() != MachineReservation.Kind.MAINTENANCE) {
            throw BusinessException.notFound("lịch bảo trì");
        }
        r.setActive(false);
        realtime.machineChanged(machineId, "MAINTENANCE_CANCELLED");
        audit.user("MACHINE_MAINTENANCE_CANCELLED", "machine", machineId.toString(), Reasons.require(reason),
                Map.of("startsAt", r.getStartsAt().toString(), "endsAt", r.getEndsAt().toString()), null);
    }

    private List<PackView> packViews(Machine m) {
        if (m.getMachineType() != Machine.Type.DRYER) return List.of();
        List<DryerTimePack> machinePacks = packs.findByMachineIdOrderByDisplayOrderAscMinutesAsc(m.getId());
        List<PackView> result = new ArrayList<>();
        for (DryerTimePack pack : machinePacks) {
            result.add(PackView.of(pack));
        }
        return result;
    }

    /** Bỏ khoảng trắng thừa; chuỗi rỗng thành null (chưa đặt tên). */
    private static String cleanName(String raw) {
        if (raw == null) return null;
        String name = raw.strip().replaceAll("\\s+", " ");
        return name.isEmpty() ? null : name;
    }

    private static Map<String, Object> mapOf(String key, Object value) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put(key, value);
        return m;
    }
}
