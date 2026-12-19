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
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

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
    private final PriceProfileSlotRepository profileSlots;
    private final com.laundry.store.StoreService store;

    /** Giới hạn số gói bán thêm của một profile cho trang mua thêm gọn. */
    private static final int MAX_PACKS = 6;
    /** Giới hạn số khung giờ của một profile. */
    private static final int MAX_SLOTS = 20;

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

    /**
     * P4: khung giờ của profile. dayOfWeek ISO 1 = thứ Hai … 7 = Chủ nhật, null = mọi ngày; startsAt/endsAt "HH:mm"
     * (endsAt "24:00" = hết ngày); percent 50–200 nhân vào giá profile; label nhãn ngắn khách thấy (vd. "Thấp điểm").
     */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class SlotView {
        private final Integer dayOfWeek;
        private final String startsAt;
        private final String endsAt;
        private final int percent;
        private final String label;

        public SlotView(Integer dayOfWeek, String startsAt, String endsAt, int percent, String label) {
            this.dayOfWeek = dayOfWeek;
            this.startsAt = startsAt;
            this.endsAt = endsAt;
            this.percent = percent;
            this.label = label;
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
        /** Gửi lại ở {@code expectedVersion} khi sửa. */
        private final long version;
        /** P4: khung giờ đổi giá; rỗng = một giá mọi giờ. */
        private final List<SlotView> slots;

        public ProfileView(UUID id, String name, String description, Machine.Type machineType, long priceVnd, int cycleMinutes, List<PackView> packs, int machineCount, List<String> machineCodes, Instant updatedAt, java.math.BigDecimal capacityKg, List<String> matchingUnassigned, long version, List<SlotView> slots) {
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
            this.version = version;
            this.slots = slots;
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
        /** P4: ghi đè toàn bộ khung giờ; null = không khung nào. */
        private final List<SlotView> slots;

        public ProfileInput(String name, String description, Machine.Type machineType, long priceVnd, int cycleMinutes, List<PackView> packs, java.math.BigDecimal capacityKg) {
            this(name, description, machineType, priceVnd, cycleMinutes, packs, capacityKg, List.of());
        }

        public ProfileInput(String name, String description, Machine.Type machineType, long priceVnd, int cycleMinutes, List<PackView> packs, java.math.BigDecimal capacityKg, List<SlotView> slots) {
            this.name = name;
            this.description = description;
            this.machineType = machineType;
            this.priceVnd = priceVnd;
            this.cycleMinutes = cycleMinutes;
            this.packs = packs;
            this.capacityKg = capacityKg;
            this.slots = slots;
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
            if (m.getPriceProfileId() != null) {
                List<String> profileCodes = codes.get(m.getPriceProfileId());
                if (profileCodes == null) {
                    profileCodes = new ArrayList<>();
                    codes.put(m.getPriceProfileId(), profileCodes);
                }
                profileCodes.add(m.getCode());
            }
        }
        // Nhóm gói theo profile (giữ thứ tự gói như danh sách gốc).
        Map<UUID, List<PriceProfilePack>> packs = new HashMap<>();
        for (PriceProfilePack pack : profilePacks.listAll()) {
            UUID profileId = Objects.requireNonNull(pack.getProfileId(), "element cannot be mapped to a null key");
            List<PriceProfilePack> group = packs.get(profileId);
            if (group == null) {
                group = new ArrayList<>();
                packs.put(profileId, group);
            }
            group.add(pack);
        }
        Map<UUID, List<PriceProfileSlot>> slots = slotsByProfile();
        List<Machine> all = machines.listInService();
        List<ProfileView> result = new ArrayList<>();
        for (PriceProfile p : profiles.listAll()) {
            List<PriceProfilePack> profilePackList = packs.getOrDefault(p.getId(), List.<PriceProfilePack>of());
            List<String> profileCodes = codes.getOrDefault(p.getId(), List.<String>of());
            result.add(view(p, profilePackList, profileCodes, all, slots.getOrDefault(p.getId(), List.of())));
        }
        return result;
    }

    /**
     * Giá thuê theo công suất: gắn profile (đã đặt công suất) cho mọi máy đang phục vụ cùng loại và cùng công suất chưa
     * theo profile này. Máy đang theo profile khác cũng được chuyển sang.
     */
    @Transactional
    public ApplyResult applyByCapacity(UUID id, String rawReason) {
        String reason = Reasons.require(rawReason);
        PriceProfile p = lockProfile(id);
        if (p.getCapacityKg() == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Bảng giá chưa đặt công suất: sửa bảng giá, chọn công suất máy trước");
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
            Machine locked = machines.lock(m.getId()).get();
            locked.setPriceProfileId(id);
            syncFrom(locked, p, packs);
            assigned.add(m.getCode());
        }
        if (!assigned.isEmpty()) {
            audit.user("PRICE_PROFILE_APPLIED", "price_profile", id.toString(), reason, null,
                    Map.of("capacityKg", p.getCapacityKg(), "machines", assigned));
        }
        List<String> codes = machineCodes(machines.findByPriceProfileIdOrderByCode(id));
        return new ApplyResult(view(p, packs, codes, machines.listInService(),
                profileSlots.findByProfileIdOrderByDisplayOrderAsc(id)), assigned, skipped);
    }

    @Transactional
    public ProfileView create(ProfileInput in) {
        requireUniqueName(in.getName(), null);
        PriceProfile p = new PriceProfile();
        apply(p, in);
        p.setMachineType(in.getMachineType());
        List<PackView> packs = validPacks(p.getMachineType(), in.getPacks());
        List<TimePricing.Slot> slots = validSlots(in.getSlots());
        profiles.saveAndFlush(p);
        List<PriceProfilePack> saved = replacePacks(p.getId(), packs);
        List<PriceProfileSlot> savedSlots = replaceSlots(p.getId(), slots);
        Map<String, Object> after = snapshot(p, saved);
        putSlots(after, savedSlots);
        audit.user("PRICE_PROFILE_CREATED", "price_profile", p.getId().toString(), "Thêm bảng giá " + p.getName(), null,
                after);
        return view(p, saved, List.of(), machines.listInService(), savedSlots);
    }

    /** Sửa profile: mọi máy gắn profile đổi giá/số phút theo ngay. Lượt đã đặt giữ giá cũ. */
    @Transactional
    public ProfileView update(UUID id, ProfileInput in, String rawReason, Long expectedVersion) {
        String reason = Reasons.require(rawReason);
        PriceProfile p = lockProfile(id);
        BusinessException.requireFresh(expectedVersion, p.getVersion());
        if (in.getMachineType() != null && in.getMachineType() != p.getMachineType()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Không đổi được loại máy của bảng giá; tạo bảng giá mới");
        }
        requireUniqueName(in.getName(), id);
        List<PackView> packs = validPacks(p.getMachineType(), in.getPacks());
        List<TimePricing.Slot> slots = validSlots(in.getSlots());
        Map<String, Object> before = snapshot(p, profilePacks.findByProfileIdOrderByDisplayOrderAscMinutesAsc(id));
        putSlots(before, profileSlots.findByProfileIdOrderByDisplayOrderAsc(id));
        List<Machine> attached = machines.findByPriceProfileIdOrderByCode(id);
        if (in.getCapacityKg() != null) {
            List<String> mismatched = new ArrayList<>();
            for (Machine m : attached) {
                if (m.getCapacityKg() == null || m.getCapacityKg().compareTo(in.getCapacityKg()) != 0) {
                    mismatched.add(m.getCode());
                }
            }
            if (!mismatched.isEmpty()) {
                throw new BusinessException(ErrorCode.CONFLICT, "Máy " + String.join(", ", mismatched)
                        + " đang theo bảng giá này nhưng khác công suất " + in.getCapacityKg().stripTrailingZeros().toPlainString()
                        + " kg; gỡ các máy đó hoặc để trống công suất");
            }
        }
        apply(p, in);
        p.setUpdatedAt(Instant.now()); // chỉ đổi gói bán thêm thì phiên bản của profile cũng phải tăng
        List<PriceProfilePack> saved = replacePacks(id, packs);
        // Khung giờ mới chỉ áp cho lượt đặt sau; lượt đã đặt giữ giá đã chốt (UAT G32).
        List<PriceProfileSlot> savedSlots = replaceSlots(id, slots);
        for (Machine m : attached) syncFrom(m, p, saved);
        Map<String, Object> after = snapshot(p, saved);
        putSlots(after, savedSlots);
        after.put("machines", machineCodes(attached));
        audit.user("PRICE_PROFILE_CHANGED", "price_profile", id.toString(), reason, before, after);
        profiles.saveAndFlush(p); // phiên bản mới có ngay trong câu trả lời
        return view(p, saved, machineCodes(attached), machines.listInService(), savedSlots);
    }

    @Transactional
    public void delete(UUID id, String rawReason) {
        String reason = Reasons.require(rawReason);
        PriceProfile p = lockProfile(id);
        List<Machine> attached = machines.findByPriceProfileIdOrderByCode(id);
        if (!attached.isEmpty()) {
            throw new BusinessException(ErrorCode.CONFLICT, "Bảng giá đang có " + attached.size() + " máy dùng ("
                    + String.join(", ", machineCodes(attached)) + "); gán các máy sang bảng giá khác trước");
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
        // Khóa profile trước máy (cùng thứ tự với sửa profile): profile đang được sửa thì máy phải nhận giá mới.
        PriceProfile p = profileId == null ? null : lockProfile(profileId);
        Optional<Machine> lockedMachine = machines.lock(machineId);
        if (!lockedMachine.isPresent()) {
            throw BusinessException.notFound("máy");
        }
        Machine m = lockedMachine.get();
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("priceProfileId", m.getPriceProfileId());
        before.put("priceVnd", m.getPriceVnd());
        before.put("cycleMinutes", m.getCycleMinutes());
        if (p == null) {
            m.setPriceProfileId(null);
        } else {
            if (p.getMachineType() != m.getMachineType()) {
                throw new BusinessException(ErrorCode.MACHINE_TYPE_MISMATCH, "Bảng giá " + p.getName() + " dành cho "
                        + (p.getMachineType() == Machine.Type.DRYER ? "máy sấy" : "máy giặt"));
            }
            if (p.getCapacityKg() != null && (m.getCapacityKg() == null || m.getCapacityKg().compareTo(p.getCapacityKg()) != 0)) {
                throw new BusinessException(ErrorCode.MACHINE_TYPE_MISMATCH, "Bảng giá " + p.getName() + " dành cho máy "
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
        // Gói hiện có của máy theo số phút (trùng số phút thì lỗi như Collectors.toMap).
        Map<Integer, DryerTimePack> current = new HashMap<>();
        for (DryerTimePack existing : machinePacks.findByMachineIdOrderByDisplayOrderAscMinutesAsc(m.getId())) {
            Integer minutes = existing.getMinutes();
            DryerTimePack previous = current.putIfAbsent(minutes, existing);
            if (previous != null) {
                throw duplicateKey(minutes, previous, existing);
            }
        }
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
        for (DryerTimePack mp : current.values()) {
            if (!wanted.contains(mp.getMinutes())) {
                mp.setActive(false);
            }
        }
    }

    /** Gói của profile khớp theo số phút: cập nhật gói trùng, thêm gói mới, xóa gói không còn. */
    private List<PriceProfilePack> replacePacks(UUID profileId, List<PackView> packs) {
        Map<Integer, PriceProfilePack> current = new HashMap<>();
        for (PriceProfilePack existing : profilePacks.findByProfileIdOrderByDisplayOrderAscMinutesAsc(profileId)) {
            Integer minutes = existing.getMinutes();
            PriceProfilePack previous = current.putIfAbsent(minutes, existing);
            if (previous != null) {
                throw duplicateKey(minutes, previous, existing);
            }
        }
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
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Chỉ bảng giá máy sấy mới bán thêm thời gian");
        }
        if (list.size() > MAX_PACKS) throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Tối đa " + MAX_PACKS + " gói bán thêm");
        Set<Integer> seen = new HashSet<>();
        for (PackView p : list) {
            if (p.getMinutes() < 1 || p.getMinutes() > 120) throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Gói thêm từ 1 đến 120 phút");
            if (p.getPriceVnd() < 2000) throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Giá gói thêm tối thiểu 2.000đ");
            if (!seen.add(p.getMinutes())) throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Hai gói thêm trùng " + p.getMinutes() + " phút");
        }
        List<PackView> sorted = new ArrayList<>(list);
        Collections.sort(sorted, new Comparator<PackView>() {
            @Override
            public int compare(PackView a, PackView b) {
                return Integer.compare(a.getMinutes(), b.getMinutes());
            }
        });
        return sorted;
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
        boolean taken = false;
        for (PriceProfile p : profiles.findAll()) {
            if (p.getName().trim().toLowerCase().equals(key) && !p.getId().equals(except)) {
                taken = true;
                break;
            }
        }
        if (taken) throw new BusinessException(ErrorCode.CONFLICT, "Đã có bảng giá tên " + name.trim());
    }

    private static Map<String, Object> snapshot(PriceProfile p, List<PriceProfilePack> packs) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", p.getName());
        m.put("machineType", p.getMachineType());
        m.put("priceVnd", p.getPriceVnd());
        m.put("cycleMinutes", p.getCycleMinutes());
        m.put("capacityKg", p.getCapacityKg());
        if (p.getMachineType() == Machine.Type.DRYER) {
            List<String> packTexts = new ArrayList<>();
            for (PriceProfilePack x : packs) {
                packTexts.add(x.getMinutes() + " phút " + x.getPriceVnd() + (x.isActive() ? "" : " (tắt)"));
            }
            m.put("packs", packTexts);
        }
        return m;
    }

    private static ProfileView view(PriceProfile p, List<PriceProfilePack> packs, List<String> codes, List<Machine> inService,
                                    List<PriceProfileSlot> slots) {
        List<String> matching;
        if (p.getCapacityKg() == null) {
            matching = List.of();
        } else {
            // Máy đang phục vụ cùng loại, cùng công suất, chưa theo profile này; sắp theo số hiệu.
            matching = new ArrayList<>();
            for (Machine m : inService) {
                if (m.getMachineType() == p.getMachineType() && m.getCapacityKg() != null
                        && m.getCapacityKg().compareTo(p.getCapacityKg()) == 0
                        && !p.getId().equals(m.getPriceProfileId())) {
                    matching.add(m.getCode());
                }
            }
            Collections.sort(matching);
        }
        List<PackView> packViews = new ArrayList<>();
        for (PriceProfilePack x : packs) {
            packViews.add(new PackView(x.getMinutes(), x.getPriceVnd(), x.isActive()));
        }
        return new ProfileView(p.getId(), p.getName(), p.getDescription(), p.getMachineType(), p.getPriceVnd(),
                p.getCycleMinutes(), packViews,
                codes.size(), codes, p.getUpdatedAt(), p.getCapacityKg(), matching, p.getVersion(), slotViews(slots));
    }

    private static List<SlotView> slotViews(List<PriceProfileSlot> slots) {
        List<SlotView> out = new ArrayList<>();
        for (PriceProfileSlot x : slots) {
            out.add(new SlotView(x.getDayOfWeek() == null ? null : x.getDayOfWeek().intValue(),
                    TimePricing.hhmm(x.getStartsAt()), TimePricing.hhmm(x.getEndsAt()), x.getPercent(), x.getLabel()));
        }
        return out;
    }

    private static void putSlots(Map<String, Object> m, List<PriceProfileSlot> slots) {
        if (slots.isEmpty()) return;
        List<String> texts = new ArrayList<>();
        for (PriceProfileSlot x : slots) {
            texts.add(TimePricing.describe(x.toSlot()) + " " + x.getPercent() + "%"
                    + (x.getLabel() == null ? "" : " (" + x.getLabel() + ")"));
        }
        m.put("slots", texts);
    }

    /** Khung giờ hợp lệ: đúng giờ "HH:mm", đến sau từ, hệ số 50–200%, nhãn ≤ 40 ký tự, không chồng nhau. */
    static List<TimePricing.Slot> validSlots(List<SlotView> slots) {
        List<SlotView> list = slots == null ? List.of() : slots;
        if (list.size() > MAX_SLOTS) throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Tối đa " + MAX_SLOTS + " khung giờ");
        List<TimePricing.Slot> out = new ArrayList<>();
        for (SlotView v : list) {
            if (v.getDayOfWeek() != null && (v.getDayOfWeek() < 1 || v.getDayOfWeek() > 7)) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Thứ của khung giờ không hợp lệ");
            }
            java.time.LocalTime from = TimePricing.parse(v.getStartsAt());
            java.time.LocalTime to = TimePricing.parse(v.getEndsAt());
            if (from == null || to == null || from.equals(TimePricing.END_OF_DAY)) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Giờ của khung phải dạng HH:mm");
            }
            if (!to.isAfter(from)) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Khung " + v.getStartsAt() + "–" + v.getEndsAt()
                        + ": giờ kết thúc phải sau giờ bắt đầu, trong cùng ngày");
            }
            if (v.getPercent() < TimePricing.MIN_PERCENT || v.getPercent() > TimePricing.MAX_PERCENT) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Hệ số giá từ " + TimePricing.MIN_PERCENT + "% đến "
                        + TimePricing.MAX_PERCENT + "%");
            }
            String label = v.getLabel() == null || v.getLabel().isBlank() ? null : v.getLabel().trim();
            if (label != null && label.length() > 40) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Nhãn khung giờ tối đa 40 ký tự");
            }
            out.add(new TimePricing.Slot(v.getDayOfWeek(), from, to, v.getPercent(), label));
        }
        String overlap = TimePricing.overlap(out);
        if (overlap != null) throw new BusinessException(ErrorCode.VALIDATION_FAILED, overlap);
        return out;
    }

    /** Ghi đè toàn bộ khung giờ của profile theo thứ tự gửi lên. */
    private List<PriceProfileSlot> replaceSlots(UUID profileId, List<TimePricing.Slot> slots) {
        profileSlots.deleteAll(profileSlots.findByProfileIdOrderByDisplayOrderAsc(profileId));
        profileSlots.flush();
        List<PriceProfileSlot> out = new ArrayList<>();
        int order = 0;
        for (TimePricing.Slot in : slots) {
            PriceProfileSlot s = new PriceProfileSlot();
            s.setProfileId(profileId);
            s.setDayOfWeek(in.getDayOfWeek() == null ? null : in.getDayOfWeek().shortValue());
            s.setStartsAt(in.getStartsAt());
            s.setEndsAt(in.getEndsAt());
            s.setPercent((short) in.getPercent());
            s.setLabel(in.getLabel());
            s.setDisplayOrder(order++);
            out.add(profileSlots.save(s));
        }
        profileSlots.flush();
        return out;
    }

    private Map<UUID, List<PriceProfileSlot>> slotsByProfile() {
        Map<UUID, List<PriceProfileSlot>> out = new HashMap<>();
        for (PriceProfileSlot s : profileSlots.listAll()) {
            out.computeIfAbsent(s.getProfileId(), k -> new ArrayList<>()).add(s);
        }
        return out;
    }

    // ==================================================================================
    // P4: giá theo khung giờ
    // ==================================================================================

    /**
     * Bảng giá theo giờ đọc một lần (mọi khung của mọi profile) để tính giá nhiều máy trong cùng một yêu cầu. Máy không gắn
     * profile hoặc profile không có khung: giá riêng của máy.
     */
    public final class Pricer {
        private final Map<UUID, List<TimePricing.Slot>> slots;
        private ZoneId zone;

        private Pricer(Map<UUID, List<TimePricing.Slot>> slots) {
            this.slots = slots;
        }

        public TimePricing.Applied quote(Machine m, Instant at) {
            List<TimePricing.Slot> list = m.getPriceProfileId() == null ? List.of()
                    : slots.getOrDefault(m.getPriceProfileId(), List.of());
            if (list.isEmpty() || at == null || m.getPriceVnd() == null) return TimePricing.Applied.plain(m.getPriceVnd());
            if (zone == null) zone = store.settings().zone();
            return TimePricing.apply(m.getPriceVnd(), list, at, zone);
        }

        /** Giá khách trả; null = máy chưa đặt giá. */
        public Long priceAt(Machine m, Instant at) {
            return quote(m, at).getPriceVnd();
        }
    }

    /** Bảng giá theo giờ của mọi profile, đọc ngay lúc gọi. */
    public Pricer pricer() {
        Map<UUID, List<TimePricing.Slot>> map = new HashMap<>();
        for (PriceProfileSlot s : profileSlots.listAll()) {
            map.computeIfAbsent(s.getProfileId(), k -> new ArrayList<>()).add(s.toSlot());
        }
        return new Pricer(map);
    }

    /** Giá áp dụng cho một lượt trên máy {@code m} bắt đầu lúc {@code at} (giờ cửa hàng), kèm giá gốc và nhãn khung. */
    public TimePricing.Applied quote(Machine m, Instant at) {
        if (m.getPriceProfileId() == null || m.getPriceVnd() == null) return TimePricing.Applied.plain(m.getPriceVnd());
        List<TimePricing.Slot> list = new ArrayList<>();
        for (PriceProfileSlot s : profileSlots.findByProfileIdOrderByDisplayOrderAsc(m.getPriceProfileId())) {
            list.add(s.toSlot());
        }
        if (list.isEmpty() || at == null || m.getPriceVnd() == null) return TimePricing.Applied.plain(m.getPriceVnd());
        return TimePricing.apply(m.getPriceVnd(), list, at, store.settings().zone());
    }

    /** Giá khách trả cho một lượt trên máy {@code m} bắt đầu lúc {@code at}; null = máy chưa đặt giá. */
    public Long priceAt(Machine m, Instant at) {
        return quote(m, at).getPriceVnd();
    }

    /** Khóa profile giá để sửa; không có thì báo không tìm thấy. */
    private PriceProfile lockProfile(UUID id) {
        Optional<PriceProfile> locked = profiles.lock(id);
        if (!locked.isPresent()) {
            throw BusinessException.notFound("bảng giá");
        }
        return locked.get();
    }

    /** Số hiệu các máy theo đúng thứ tự danh sách. */
    private static List<String> machineCodes(List<Machine> list) {
        List<String> codes = new ArrayList<>();
        for (Machine m : list) {
            codes.add(m.getCode());
        }
        return codes;
    }

    /** Cùng lỗi Collectors.toMap ném ra khi hai phần tử trùng khóa. */
    private static IllegalStateException duplicateKey(Object key, Object first, Object second) {
        return new IllegalStateException(String.format("Duplicate key %s (attempted merging values %s and %s)",
                key, first, second));
    }
}
