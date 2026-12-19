package com.laundry.machine;

import com.laundry.common.Money;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Profile giá thuê: Quản trị viên và Chủ cửa hàng xem; chỉ Chủ cửa hàng thêm, sửa, xóa và gán cho máy. */
@RestController
@RequiredArgsConstructor
@Tag(name = "Profile giá thuê")
public class PriceProfileController {

    private final PriceProfileService service;
    private final MachineService machines;

    /** Gói bán thêm thời gian (chỉ profile máy sấy). active null = đang bán. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class PackBody {
        @Min(1)
        @Max(120)
        private final int minutes;
        @Min(1000)
        @Max(value = Money.MAX_UNIT_PRICE_VND, message = Money.MAX_UNIT_PRICE_MESSAGE)
        private final long priceVnd;
        private final Boolean active;

        public PackBody(int minutes, long priceVnd, Boolean active) {
            this.minutes = minutes;
            this.priceVnd = priceVnd;
            this.active = active;
        }

        PriceProfileService.PackView toView() {
            return new PriceProfileService.PackView(minutes, priceVnd, active == null || active);
        }
    }

    /** P4: khung giờ. dayOfWeek ISO 1–7, null = mọi ngày; giờ "HH:mm" (đến "24:00" = hết ngày); percent 50–200. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class SlotBody {
        @Min(1)
        @Max(7)
        private final Integer dayOfWeek;
        @NotBlank
        private final String startsAt;
        @NotBlank
        private final String endsAt;
        @Min(TimePricing.MIN_PERCENT)
        @Max(TimePricing.MAX_PERCENT)
        private final int percent;
        @Size(max = 40)
        private final String label;

        public SlotBody(Integer dayOfWeek, String startsAt, String endsAt, int percent, String label) {
            this.dayOfWeek = dayOfWeek;
            this.startsAt = startsAt;
            this.endsAt = endsAt;
            this.percent = percent;
            this.label = label;
        }

        PriceProfileService.SlotView toView() {
            return new PriceProfileService.SlotView(dayOfWeek, startsAt, endsAt, percent, label);
        }
    }

    /** capacityKg: giá thuê theo công suất, profile chỉ gắn cho máy đúng số kg này; null = mọi công suất. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class CreateBody {
        @NotBlank
        @Size(max = 80)
        private final String name;
        @Size(max = 300)
        private final String description;
        @NotNull
        private final Machine.Type machineType;
        @Min(1000)
        @Max(value = Money.MAX_UNIT_PRICE_VND, message = Money.MAX_UNIT_PRICE_MESSAGE)
        private final long priceVnd;
        @Min(1)
        @Max(240)
        private final int cycleMinutes;
        @Valid
        private final List<PackBody> packs;
        @DecimalMin("1.0")
        @DecimalMax("99.9")
        private final java.math.BigDecimal capacityKg;
        @Valid
        private final List<SlotBody> slots;

        public CreateBody(String name, String description, Machine.Type machineType, long priceVnd, int cycleMinutes, List<PackBody> packs, java.math.BigDecimal capacityKg, List<SlotBody> slots) {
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
    public static final class UpdateBody {
        @NotBlank
        @Size(max = 80)
        private final String name;
        @Size(max = 300)
        private final String description;
        private final Machine.Type machineType;
        @Min(1000)
        @Max(value = Money.MAX_UNIT_PRICE_VND, message = Money.MAX_UNIT_PRICE_MESSAGE)
        private final long priceVnd;
        @Min(1)
        @Max(240)
        private final int cycleMinutes;
        @Valid
        private final List<PackBody> packs;
        @DecimalMin("1.0")
        @DecimalMax("99.9")
        private final java.math.BigDecimal capacityKg;
        @NotBlank
        private final String reason;
        /** Phiên bản profile đã đọc; lệch với hiện tại thì từ chối lưu. Null: không kiểm. */
        private final Long expectedVersion;
        @Valid
        private final List<SlotBody> slots;

        public UpdateBody(String name, String description, Machine.Type machineType, long priceVnd, int cycleMinutes, List<PackBody> packs, java.math.BigDecimal capacityKg, String reason, Long expectedVersion, List<SlotBody> slots) {
            this.name = name;
            this.description = description;
            this.machineType = machineType;
            this.priceVnd = priceVnd;
            this.cycleMinutes = cycleMinutes;
            this.packs = packs;
            this.capacityKg = capacityKg;
            this.reason = reason;
            this.expectedVersion = expectedVersion;
            this.slots = slots;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ReasonBody {
        @NotBlank
        private final String reason;

        public ReasonBody(String reason) {
            this.reason = reason;
        }
    }

    private static List<PriceProfileService.PackView> packs(List<PackBody> packs) {
        if (packs == null) {
            return List.of();
        }
        List<PriceProfileService.PackView> views = new ArrayList<>();
        for (PackBody body : packs) {
            views.add(body.toView());
        }
        return views;
    }

    private static List<PriceProfileService.SlotView> slots(List<SlotBody> slots) {
        if (slots == null) {
            return List.of();
        }
        List<PriceProfileService.SlotView> views = new ArrayList<>();
        for (SlotBody body : slots) {
            views.add(body.toView());
        }
        return views;
    }

    /** profileId null = gỡ khỏi profile, máy giữ giá hiện tại làm giá riêng. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class AssignBody {
        private final UUID profileId;
        @NotBlank
        private final String reason;

        public AssignBody(UUID profileId, String reason) {
            this.profileId = profileId;
            this.reason = reason;
        }
    }

    @GetMapping({"/api/admin/price-profiles", "/api/owner/price-profiles"})
    public List<PriceProfileService.ProfileView> list() {
        return service.list();
    }

    @PostMapping("/api/owner/price-profiles")
    @ResponseStatus(HttpStatus.CREATED)
    public PriceProfileService.ProfileView create(@Valid @RequestBody CreateBody body) {
        return service.create(new PriceProfileService.ProfileInput(body.getName(), body.getDescription(), body.getMachineType(),
                body.getPriceVnd(), body.getCycleMinutes(), packs(body.getPacks()), body.getCapacityKg(), slots(body.getSlots())));
    }

    @PostMapping("/api/owner/price-profiles/{id}/apply-by-capacity")
    @Operation(summary = "Gắn profile cho mọi máy cùng loại, cùng công suất (profile phải đặt công suất)")
    public PriceProfileService.ApplyResult applyByCapacity(@PathVariable UUID id, @Valid @RequestBody ReasonBody body) {
        return service.applyByCapacity(id, body.getReason());
    }

    @PutMapping("/api/owner/price-profiles/{id}")
    @Operation(summary = "Sửa profile: mọi máy gắn profile đổi giá, số phút, gói sấy thêm, khung giờ theo ngay; lượt đã đặt giữ giá cũ")
    public PriceProfileService.ProfileView update(@PathVariable UUID id, @Valid @RequestBody UpdateBody body) {
        return service.update(id, new PriceProfileService.ProfileInput(body.getName(), body.getDescription(), body.getMachineType(),
                body.getPriceVnd(), body.getCycleMinutes(), packs(body.getPacks()), body.getCapacityKg(), slots(body.getSlots())),
                body.getReason(), body.getExpectedVersion());
    }

    @DeleteMapping("/api/owner/price-profiles/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Xóa profile không còn máy nào dùng")
    public void delete(@PathVariable UUID id, @RequestParam String reason) {
        service.delete(id, reason);
    }

    @PutMapping("/api/owner/machines/{id}/price-profile")
    @Operation(summary = "Gắn máy vào profile (giá và số phút theo profile) hoặc gỡ ra (profileId null)")
    public MachineDtos.MachineView assign(@PathVariable UUID id, @Valid @RequestBody AssignBody body) {
        service.assign(id, body.getProfileId(), body.getReason());
        return machines.view(id);
    }
}
