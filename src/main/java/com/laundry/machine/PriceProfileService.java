package com.laundry.machine;

import com.laundry.audit.AuditService;
import com.laundry.common.Reasons;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Profile giá thuê (V3). Máy gắn profile thì giá một lượt, số phút một lượt và (máy sấy) các gói bán thêm thời gian của
 * máy luôn bằng profile: tạo/gắn/sửa
 * profile đều ghi thẳng vào machines.price_vnd / cycle_minutes trong cùng giao dịch, nên luồng đặt lượt không đổi và lượt
 * đã đặt giữ giá cũ (order_legs chụp giá lúc đặt). Chỉ Chủ cửa hàng sửa; Quản trị viên chỉ xem.
 */
@Service
@RequiredArgsConstructor
public class PriceProfileService {

    private final PriceProfileRepository profiles;
    private final PriceProfilePackRepository profilePacks;
    private final DryerTimePackRepository machinePacks;
    private final MachineRepository machines;
    private final AuditService audit;

    /** Giới hạn số gói bán thêm của một profile cho trang mua thêm gọn. */
    private static final int MAX_PACKS = 6;

    /** Gói bán thêm thời gian (chỉ profile máy sấy): khách đang sấy mua thêm `minutes` phút với giá `priceVnd`. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class PackView {
        private final int minutes;
        private final long priceVnd;
        private final boolean active;

        public PackView(int minutes, long priceVnd, boolean active) {
            this.minutes = minutes;
            this.priceVnd = priceVnd;
            this.active = active;
        }
    }

    /** capacityKg: profile dành cho máy công suất này (giá thuê theo công suất); null = mọi công suất. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ProfileView {
        private final UUID id;
        private final String name;
        private final String description;
        private final Machine.Type machineType;
        private final long priceVnd;
        private final int cycleMinutes;
        private final List<PackView> packs;
        private final int machineCount;
        private final List<String> machineCodes;
        private final Instant updatedAt;
        private final java.math.BigDecimal capacityKg;
        private final List<String> matchingUnassigned;

        public ProfileView(UUID id, String name, String description, Machine.Type machineType, long priceVnd, int cycleMinutes, List<PackView> packs, int machineCount, List<String> machineCodes, Instant updatedAt, java.math.BigDecimal capacityKg, List<String> matchingUnassigned) {
            this.id = id;
            this.name = name;
            this.description = description;
            this.machineType = machineType;
            this.priceVnd = priceVnd;
            this.cycleMinutes = cycleMinutes;
            this.packs = packs;
            this.machineCount = machineCount;
            this.machineCodes = machineCodes;
            this.updatedAt = updatedAt;
            this.capacityKg = capacityKg;
            this.matchingUnassigned = matchingUnassigned;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ProfileInput {
        private final String name;
        private final String description;
        private final Machine.Type machineType;
        private final long priceVnd;
        private final int cycleMinutes;
        private final List<PackView> packs;
        private final java.math.BigDecimal capacityKg;

        public ProfileInput(String name, String description, Machine.Type machineType, long priceVnd, int cycleMinutes, List<PackView> packs, java.math.BigDecimal capacityKg) {
            this.name = name;
            this.description = description;
            this.machineType = machineType;
            this.priceVnd = priceVnd;
            this.cycleMinutes = cycleMinutes;
            this.packs = packs;
            this.capacityKg = capacityKg;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ApplyResult {
        private final ProfileView profile;
        private final List<String> assigned;
        private final List<String> skipped;

        public ApplyResult(ProfileView profile, List<String> assigned, List<String> skipped) {
            this.profile = profile;
            this.assigned = assigned;
            this.skipped = skipped;
        }
    }

    @Transactional(readOnly = true)
    public List<ProfileView> list() {
        Map<UUID, List<String>> codes = new HashMap<>();
        for (Machine m : machines.listAll()) {
            if (m.getPriceProfileId() != null) codes.computeIfAbsent(m.getPriceProfileId(), k -> new ArrayList<>()).add(m.getCode());
        }
        Map<UUID, List<PriceProfilePack>> packs = profilePacks.listAll().stream()
                .collect(Collectors.groupingBy(PriceProfilePack::getProfileId));
        List<Machine> all = machines.listInService();
        return profiles.listAll().stream()
                .map(p -> view(p, packs.getOrDefault(p.getId(), List.of()), codes.getOrDefault(p.getId(), List.of()), all))
                .toList();
    }

    /**
     * Giá thuê theo công suất: gắn profile (đã đặt công suất) cho mọi máy đang phục vụ cùng loại và cùng công suất chưa
     * theo profile này. Máy đang theo profile khác cũng được chuyển sang.
     */
    @Transactional
    public ApplyResult applyByCapacity(UUID id, String rawReason) {
        String reason = Reasons.require(rawReason);
        PriceProfile p = profiles.lock(id).orElseThrow(() -> BusinessException.notFound("profile giá"));
        if (p.getCapacityKg() == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Profile chưa đặt công suất: sửa profile, chọn công suất máy trước");
        }
        List<PriceProfilePack> packs = profilePacks.findByProfileIdOrderByDisplayOrderAscMinutesAsc(id);
        List<String> assigned = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        for (Machine m : machines.listInService()) {
            if (m.getMachineType() != p.getMachineType() || m.getCapacityKg() == null
                    || m.getCapacityKg().compareTo(p.getCapacityKg()) != 0) continue;
            if (id.equals(m.getPriceProfileId())) {
                skipped.add(m.getCode());
                continue;
            }
            Machine locked = machines.lock(m.getId()).orElseThrow();
            locked.setPriceProfileId(id);
            syncFrom(locked, p, packs);
            assigned.add(m.getCode());
        }
        if (!assigned.isEmpty()) {
            audit.user("PRICE_PROFILE_APPLIED", "price_profile", id.toString(), reason, null,
                    Map.of("capacityKg", p.getCapacityKg(), "machines", assigned));
        }
        List<String> codes = machines.findByPriceProfileIdOrderByCode(id).stream().map(Machine::getCode).toList();
        return new ApplyResult(view(p, packs, codes, machines.listInService()), assigned, skipped);
    }

    @Transactional
    public ProfileView create(ProfileInput in) {
        requireUniqueName(in.getName(), null);
        PriceProfile p = new PriceProfile();
        apply(p, in);
        p.setMachineType(in.getMachineType());
        List<PackView> packs = validPacks(p.getMachineType(), in.getPacks());
        profiles.saveAndFlush(p);
        List<PriceProfilePack> saved = replacePacks(p.getId(), packs);
        audit.user("PRICE_PROFILE_CREATED", "price_profile", p.getId().toString(), "Thêm profile " + p.getName(), null,
                snapshot(p, saved));
        return view(p, saved, List.of(), machines.listInService());
    }

    /** Sửa profile: mọi máy gắn profile đổi giá/số phút theo ngay. Lượt đã đặt giữ giá cũ. */
    @Transactional
    public ProfileView update(UUID id, ProfileInput in, String rawReason) {
        String reason = Reasons.require(rawReason);
        PriceProfile p = profiles.lock(id).orElseThrow(() -> BusinessException.notFound("profile giá"));
        if (in.getMachineType() != null && in.getMachineType() != p.getMachineType()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Không đổi được loại máy của profile; tạo profile mới");
        }
        requireUniqueName(in.getName(), id);
        List<PackView> packs = validPacks(p.getMachineType(), in.getPacks());
        Map<String, Object> before = snapshot(p, profilePacks.findByProfileIdOrderByDisplayOrderAscMinutesAsc(id));
        List<Machine> attached = machines.findByPriceProfileIdOrderByCode(id);
        if (in.getCapacityKg() != null) {
            List<String> mismatched = attached.stream().filter(m -> m.getCapacityKg() == null
                    || m.getCapacityKg().compareTo(in.getCapacityKg()) != 0).map(Machine::getCode).toList();
            if (!mismatched.isEmpty()) {
                throw new BusinessException(ErrorCode.CONFLICT, "Máy " + String.join(", ", mismatched)
                        + " đang theo profile nhưng khác công suất " + in.getCapacityKg().stripTrailingZeros().toPlainString()
                        + " kg; gỡ các máy đó hoặc để trống công suất");
            }
        }
        apply(p, in);
        List<PriceProfilePack> saved = replacePacks(id, packs);
        for (Machine m : attached) syncFrom(m, p, saved);
        Map<String, Object> after = snapshot(p, saved);
        after.put("machines", attached.stream().map(Machine::getCode).toList());
        audit.user("PRICE_PROFILE_CHANGED", "price_profile", id.toString(), reason, before, after);
        return view(p, saved, attached.stream().map(Machine::getCode).toList(), machines.listInService());
    }

    @Transactional
    public void delete(UUID id, String rawReason) {
        String reason = Reasons.require(rawReason);
        PriceProfile p = profiles.lock(id).orElseThrow(() -> BusinessException.notFound("profile giá"));
        List<Machine> attached = machines.findByPriceProfileIdOrderByCode(id);
        if (!attached.isEmpty()) {
            throw new BusinessException(ErrorCode.CONFLICT, "Profile đang có " + attached.size() + " máy dùng ("
                    + String.join(", ", attached.stream().map(Machine::getCode).toList()) + "); gán các máy sang profile khác trước");
        }
        audit.user("PRICE_PROFILE_DELETED", "price_profile", id.toString(), reason,
                snapshot(p, profilePacks.findByProfileIdOrderByDisplayOrderAscMinutesAsc(id)), null);
        profiles.delete(p);
    }

    /**
     * Gắn máy vào profile (giá và số phút của máy lấy theo profile), hoặc gỡ ra (profileId = null: máy giữ giá hiện tại
     * làm giá riêng). Profile phải cùng loại máy.
     */
    @Transactional
    public void assign(UUID machineId, UUID profileId, String rawReason) {
        String reason = Reasons.require(rawReason);
        Machine m = machines.lock(machineId).orElseThrow(() -> BusinessException.notFound("máy"));
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("priceProfileId", m.getPriceProfileId());
        before.put("priceVnd", m.getPriceVnd());
        before.put("cycleMinutes", m.getCycleMinutes());
        if (profileId == null) {
            m.setPriceProfileId(null);
        } else {
            PriceProfile p = profiles.findById(profileId).orElseThrow(() -> BusinessException.notFound("profile giá"));
            if (p.getMachineType() != m.getMachineType()) {
                throw new BusinessException(ErrorCode.MACHINE_TYPE_MISMATCH, "Profile " + p.getName() + " dành cho "
                        + (p.getMachineType() == Machine.Type.DRYER ? "máy sấy" : "máy giặt"));
            }
            if (p.getCapacityKg() != null && (m.getCapacityKg() == null || m.getCapacityKg().compareTo(p.getCapacityKg()) != 0)) {
                throw new BusinessException(ErrorCode.MACHINE_TYPE_MISMATCH, "Profile " + p.getName() + " dành cho máy "
                        + p.getCapacityKg().stripTrailingZeros().toPlainString() + " kg; máy " + m.getCode() + " là "
                        + (m.getCapacityKg() == null ? "?" : m.getCapacityKg().stripTrailingZeros().toPlainString()) + " kg");
            }
            m.setPriceProfileId(p.getId());
            syncFrom(m, p, profilePacks.findByProfileIdOrderByDisplayOrderAscMinutesAsc(p.getId()));
        }
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("priceProfileId", m.getPriceProfileId());
        after.put("priceVnd", m.getPriceVnd());
        after.put("cycleMinutes", m.getCycleMinutes());
        audit.user("MACHINE_PRICE_PROFILE_SET", "machine", machineId.toString(), reason, before, after);
    }

    /**
     * Máy theo profile: giá, số phút và (máy sấy) gói bán thêm. Gói của máy khớp theo số phút: trùng thì cập nhật giá và
     * bật/tắt, thiếu thì thêm, gói máy không còn trong profile thì tắt (không xóa: dryer_extensions đã bán còn trỏ tới).
     */
    private void syncFrom(Machine m, PriceProfile p, List<PriceProfilePack> packs) {
        m.setPriceVnd(p.getPriceVnd());
        m.setCycleMinutes(p.getCycleMinutes());
        if (m.getMachineType() != Machine.Type.DRYER) return;
        Map<Integer, DryerTimePack> current = machinePacks.findByMachineIdOrderByDisplayOrderAscMinutesAsc(m.getId()).stream()
                .collect(Collectors.toMap(DryerTimePack::getMinutes, Function.identity()));
        Set<Integer> wanted = new HashSet<>();
        for (PriceProfilePack pp : packs) {
            wanted.add(pp.getMinutes());
            DryerTimePack mp = current.get(pp.getMinutes());
            if (mp == null) {
                mp = new DryerTimePack();
                mp.setMachineId(m.getId());
                mp.setMinutes(pp.getMinutes());
            }
            mp.setPriceVnd(pp.getPriceVnd());
            mp.setActive(pp.isActive());
            mp.setDisplayOrder(pp.getDisplayOrder());
            machinePacks.save(mp);
        }
        current.values().stream().filter(mp -> !wanted.contains(mp.getMinutes())).forEach(mp -> mp.setActive(false));
    }

    /** Gói của profile khớp theo số phút: cập nhật gói trùng, thêm gói mới, xóa gói không còn. */
    private List<PriceProfilePack> replacePacks(UUID profileId, List<PackView> packs) {
        Map<Integer, PriceProfilePack> current = profilePacks.findByProfileIdOrderByDisplayOrderAscMinutesAsc(profileId).stream()
                .collect(Collectors.toMap(PriceProfilePack::getMinutes, Function.identity()));
        List<PriceProfilePack> out = new ArrayList<>();
        int order = 0;
        for (PackView in : packs) {
            PriceProfilePack pp = current.remove(in.getMinutes());
            if (pp == null) {
                pp = new PriceProfilePack();
                pp.setProfileId(profileId);
                pp.setMinutes(in.getMinutes());
            }
            pp.setPriceVnd(in.getPriceVnd());
            pp.setActive(in.isActive());
            pp.setDisplayOrder(order++);
            out.add(profilePacks.save(pp));
        }
        profilePacks.deleteAll(current.values());
        profilePacks.flush();
        return out;
    }

    private static List<PackView> validPacks(Machine.Type type, List<PackView> packs) {
        List<PackView> list = packs == null ? List.of() : packs;
        if (list.isEmpty()) return list;
        if (type != Machine.Type.DRYER) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Chỉ profile máy sấy mới bán thêm thời gian");
        }
        if (list.size() > MAX_PACKS) throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Tối đa " + MAX_PACKS + " gói bán thêm");
        Set<Integer> seen = new HashSet<>();
        for (PackView p : list) {
            if (p.getMinutes() < 1 || p.getMinutes() > 120) throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Gói thêm từ 1 đến 120 phút");
            if (p.getPriceVnd() < 1000) throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Giá gói thêm tối thiểu 1.000đ");
            if (!seen.add(p.getMinutes())) throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Hai gói thêm trùng " + p.getMinutes() + " phút");
        }
        return list.stream().sorted(Comparator.comparingInt(PackView::getMinutes)).toList();
    }

    private static void apply(PriceProfile p, ProfileInput in) {
        p.setName(in.getName().trim());
        p.setDescription(in.getDescription() == null || in.getDescription().isBlank() ? null : in.getDescription().trim());
        p.setPriceVnd(in.getPriceVnd());
        p.setCycleMinutes(in.getCycleMinutes());
        p.setCapacityKg(in.getCapacityKg());
    }

    private void requireUniqueName(String name, UUID except) {
        String key = name.trim().toLowerCase();
        boolean taken = profiles.findAll().stream()
                .anyMatch(p -> p.getName().trim().toLowerCase().equals(key) && !p.getId().equals(except));
        if (taken) throw new BusinessException(ErrorCode.CONFLICT, "Đã có profile tên " + name.trim());
    }

    private static Map<String, Object> snapshot(PriceProfile p, List<PriceProfilePack> packs) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", p.getName());
        m.put("machineType", p.getMachineType());
        m.put("priceVnd", p.getPriceVnd());
        m.put("cycleMinutes", p.getCycleMinutes());
        m.put("capacityKg", p.getCapacityKg());
        if (p.getMachineType() == Machine.Type.DRYER) {
            m.put("packs", packs.stream().map(x -> x.getMinutes() + " phút " + x.getPriceVnd() + (x.isActive() ? "" : " (tắt)")).toList());
        }
        return m;
    }

    private static ProfileView view(PriceProfile p, List<PriceProfilePack> packs, List<String> codes, List<Machine> inService) {
        List<String> matching = p.getCapacityKg() == null ? List.of() : inService.stream()
                .filter(m -> m.getMachineType() == p.getMachineType() && m.getCapacityKg() != null
                        && m.getCapacityKg().compareTo(p.getCapacityKg()) == 0 && !p.getId().equals(m.getPriceProfileId()))
                .map(Machine::getCode).sorted().toList();
        return new ProfileView(p.getId(), p.getName(), p.getDescription(), p.getMachineType(), p.getPriceVnd(),
                p.getCycleMinutes(), packs.stream().map(x -> new PackView(x.getMinutes(), x.getPriceVnd(), x.isActive())).toList(),
                codes.size(), codes, p.getUpdatedAt(), p.getCapacityKg(), matching);
    }
}
