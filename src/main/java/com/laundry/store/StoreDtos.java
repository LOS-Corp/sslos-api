package com.laundry.store;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;

public final class StoreDtos {

    private StoreDtos() {
    }

    /** Mọi trường tùy chọn: chỉ trường có giá trị mới được đổi. Lý do bắt buộc (§2). */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class UpdateSettings {
        @Size(max = 120)
        private final String name;
        @Size(max = 255)
        private final String address;
        @Size(max = 16)
        private final String phone;
        private final Boolean washEnabled;
        private final Boolean dryEnabled;
        private final Boolean washDryEnabled;
        private final Boolean laundryServiceEnabled;
        @Min(1)
        @Max(720)
        private final Integer maxAdvanceBookingHours;
        @Min(0)
        @Max(120)
        private final Integer earlyCheckinMinutes;
        @Min(0)
        @Max(60)
        private final Integer graceMinutes;
        @Min(1)
        @Max(30)
        private final Integer startWindowMinutes;
        @Min(0)
        @Max(60)
        private final Integer unloadMinutes;
        @Min(0)
        @Max(60)
        private final Integer cleanupMinutes;
        @Min(1)
        @Max(60)
        private final Integer transferMinutes;
        @Min(0)
        @Max(60)
        private final Integer transferExtensionMinutes;
        @Min(0)
        @Max(100)
        private final Integer advanceQuotaPercent;
        @Min(0)
        @Max(240)
        private final Integer kioskMaxWaitMinutes;
        @Min(0)
        @Max(240)
        private final Integer dryerExtensionMaxMinutes;
        @Min(0)
        @Max(100)
        private final Integer depositPercent;
        @Min(1)
        private final Integer depositRoundingVnd;
        @Min(0)
        private final Integer freeCancelBeforeMinutes;
        @Min(0)
        private final Integer freeCancelAfterBookingMinutes;
        @Min(1)
        private final Integer violationThreshold;
        @Min(1)
        private final Integer violationWindowDays;
        @Min(0)
        private final Integer violationPenaltyDays;
        @Min(0)
        private final Integer lostItemFreeHours;
        @Min(0)
        private final Long lostItemFeePerDay;
        @Min(1)
        private final Integer lostItemDisposeDays;
        @Min(0)
        private final Integer lostItemNoticeCount;
        @Min(1)
        private final Integer laundryDropOffWindowMinutes;
        @DecimalMin("0.1")
        private final BigDecimal laundryMinWeightKg;
        @DecimalMin("0.1")
        private final BigDecimal laundryWeightStepKg;
        @Min(1)
        private final Integer laundryStandardHours;
        @Min(1)
        private final Integer laundryExpressHours;
        @Min(0)
        private final Integer laundryExpressSurchargePercent;
        @Min(0)
        private final Integer laundryFreeStorageHours;
        @Min(0)
        private final Long laundryStorageFeePerDay;
        @Min(0)
        private final Integer laundryCompensationMultiplier;
        @Min(0)
        private final Integer laundryComplaintWindowHours;
        @Min(0)
        private final Long staffRefundLimitVnd;
        private final Boolean checkoutRewardEnabled;
        @Min(1000)
        @Max(1_000_000)
        private final Long checkoutRewardVnd;
        @Min(1)
        @Max(365)
        private final Integer voucherValidDays;
        @Min(0)
        private final Long voucherMinOrderVnd;
        @Min(0)
        private final Long washCostPerRunVnd;
        @Min(0)
        private final Long dryCostPerRunVnd;
        @NotBlank
        private final String reason;

        public UpdateSettings(String name, String address, String phone, Boolean washEnabled, Boolean dryEnabled, Boolean washDryEnabled, Boolean laundryServiceEnabled, Integer maxAdvanceBookingHours, Integer earlyCheckinMinutes, Integer graceMinutes, Integer startWindowMinutes, Integer unloadMinutes, Integer cleanupMinutes, Integer transferMinutes, Integer transferExtensionMinutes, Integer advanceQuotaPercent, Integer kioskMaxWaitMinutes, Integer dryerExtensionMaxMinutes, Integer depositPercent, Integer depositRoundingVnd, Integer freeCancelBeforeMinutes, Integer freeCancelAfterBookingMinutes, Integer violationThreshold, Integer violationWindowDays, Integer violationPenaltyDays, Integer lostItemFreeHours, Long lostItemFeePerDay, Integer lostItemDisposeDays, Integer lostItemNoticeCount, Integer laundryDropOffWindowMinutes, BigDecimal laundryMinWeightKg, BigDecimal laundryWeightStepKg, Integer laundryStandardHours, Integer laundryExpressHours, Integer laundryExpressSurchargePercent, Integer laundryFreeStorageHours, Long laundryStorageFeePerDay, Integer laundryCompensationMultiplier, Integer laundryComplaintWindowHours, Long staffRefundLimitVnd, Boolean checkoutRewardEnabled, Long checkoutRewardVnd, Integer voucherValidDays, Long voucherMinOrderVnd, Long washCostPerRunVnd, Long dryCostPerRunVnd, String reason) {
            this.name = name;
            this.address = address;
            this.phone = phone;
            this.washEnabled = washEnabled;
            this.dryEnabled = dryEnabled;
            this.washDryEnabled = washDryEnabled;
            this.laundryServiceEnabled = laundryServiceEnabled;
            this.maxAdvanceBookingHours = maxAdvanceBookingHours;
            this.earlyCheckinMinutes = earlyCheckinMinutes;
            this.graceMinutes = graceMinutes;
            this.startWindowMinutes = startWindowMinutes;
            this.unloadMinutes = unloadMinutes;
            this.cleanupMinutes = cleanupMinutes;
            this.transferMinutes = transferMinutes;
            this.transferExtensionMinutes = transferExtensionMinutes;
            this.advanceQuotaPercent = advanceQuotaPercent;
            this.kioskMaxWaitMinutes = kioskMaxWaitMinutes;
            this.dryerExtensionMaxMinutes = dryerExtensionMaxMinutes;
            this.depositPercent = depositPercent;
            this.depositRoundingVnd = depositRoundingVnd;
            this.freeCancelBeforeMinutes = freeCancelBeforeMinutes;
            this.freeCancelAfterBookingMinutes = freeCancelAfterBookingMinutes;
            this.violationThreshold = violationThreshold;
            this.violationWindowDays = violationWindowDays;
            this.violationPenaltyDays = violationPenaltyDays;
            this.lostItemFreeHours = lostItemFreeHours;
            this.lostItemFeePerDay = lostItemFeePerDay;
            this.lostItemDisposeDays = lostItemDisposeDays;
            this.lostItemNoticeCount = lostItemNoticeCount;
            this.laundryDropOffWindowMinutes = laundryDropOffWindowMinutes;
            this.laundryMinWeightKg = laundryMinWeightKg;
            this.laundryWeightStepKg = laundryWeightStepKg;
            this.laundryStandardHours = laundryStandardHours;
            this.laundryExpressHours = laundryExpressHours;
            this.laundryExpressSurchargePercent = laundryExpressSurchargePercent;
            this.laundryFreeStorageHours = laundryFreeStorageHours;
            this.laundryStorageFeePerDay = laundryStorageFeePerDay;
            this.laundryCompensationMultiplier = laundryCompensationMultiplier;
            this.laundryComplaintWindowHours = laundryComplaintWindowHours;
            this.staffRefundLimitVnd = staffRefundLimitVnd;
            this.checkoutRewardEnabled = checkoutRewardEnabled;
            this.checkoutRewardVnd = checkoutRewardVnd;
            this.voucherValidDays = voucherValidDays;
            this.voucherMinOrderVnd = voucherMinOrderVnd;
            this.washCostPerRunVnd = washCostPerRunVnd;
            this.dryCostPerRunVnd = dryCostPerRunVnd;
            this.reason = reason;
        }
    }

    /**
     * Chính sách hệ thống (Quản trị viên chỉnh, Chủ cửa hàng chỉ xem): quy định đặt lịch, hủy đơn, tiền giữ chỗ,
     * vi phạm và hoàn tiền. Tên trùng trường của {@link UpdateSettings} / {@link StoreSettings}.
     */
    public static final java.util.Set<String> POLICY_FIELDS = java.util.Set.of(
            "maxAdvanceBookingHours", "earlyCheckinMinutes", "graceMinutes", "startWindowMinutes",
            "advanceQuotaPercent", "kioskMaxWaitMinutes",
            "depositPercent", "depositRoundingVnd", "freeCancelBeforeMinutes", "freeCancelAfterBookingMinutes",
            "violationThreshold", "violationWindowDays", "violationPenaltyDays",
            "staffRefundLimitVnd", "laundryCompensationMultiplier", "laundryComplaintWindowHours");

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class HourSlot {
        @Min(1)
        @Max(7)
        private final int dayOfWeek;
        @NotNull
        private final LocalTime opensAt;
        @NotNull
        private final LocalTime closesAt;

        public HourSlot(int dayOfWeek, LocalTime opensAt, LocalTime closesAt) {
            this.dayOfWeek = dayOfWeek;
            this.opensAt = opensAt;
            this.closesAt = closesAt;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ReplaceHours {
        @NotNull
        private final StoreHour.Kind kind;
        @NotNull
        private final List<@Valid HourSlot> slots;
        @NotBlank
        private final String reason;

        public ReplaceHours(StoreHour.Kind kind, List<@Valid HourSlot> slots, String reason) {
            this.kind = kind;
            this.slots = slots;
            this.reason = reason;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class AddClosure {
        @NotNull
        private final Instant startsAt;
        @NotNull
        private final Instant endsAt;
        @NotBlank
        @Size(max = 255)
        private final String reason;

        public AddClosure(Instant startsAt, Instant endsAt, String reason) {
            this.startsAt = startsAt;
            this.endsAt = endsAt;
            this.reason = reason;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ClosureView {
        private final UUID id;
        private final Instant startsAt;
        private final Instant endsAt;
        private final String reason;

        public ClosureView(UUID id, Instant startsAt, Instant endsAt, String reason) {
            this.id = id;
            this.startsAt = startsAt;
            this.endsAt = endsAt;
            this.reason = reason;
        }

        static ClosureView of(StoreClosure c) {
            return new ClosureView(c.getId(), c.getStartsAt(), c.getEndsAt(), c.getReason());
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class HourView {
        private final UUID id;
        private final StoreHour.Kind kind;
        private final int dayOfWeek;
        private final LocalTime opensAt;
        private final LocalTime closesAt;

        public HourView(UUID id, StoreHour.Kind kind, int dayOfWeek, LocalTime opensAt, LocalTime closesAt) {
            this.id = id;
            this.kind = kind;
            this.dayOfWeek = dayOfWeek;
            this.opensAt = opensAt;
            this.closesAt = closesAt;
        }

        static HourView of(StoreHour h) {
            return new HourView(h.getId(), h.getKind(), h.getDayOfWeek(), h.getOpensAt(), h.getClosesAt());
        }
    }

    /** Một đơn bị ảnh hưởng khi tắt dịch vụ: mã đơn, tình trạng, giờ bắt đầu / hẹn trả. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ImpactItem {
        private final String code;
        private final String state;
        private final Instant at;

        public ImpactItem(String code, String state, Instant at) {
            this.code = code;
            this.state = state;
            this.at = at;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ServiceImpact {
        private final String service;
        private final List<ImpactItem> inUse;
        private final List<ImpactItem> upcoming;

        public ServiceImpact(String service, List<ImpactItem> inUse, List<ImpactItem> upcoming) {
            this.service = service;
            this.inUse = inUse;
            this.upcoming = upcoming;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ReadinessCheck {
        private final String key;
        private final boolean ok;
        private final String message;

        public ReadinessCheck(String key, boolean ok, String message) {
            this.key = key;
            this.ok = ok;
            this.message = message;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Readiness {
        private final boolean ready;
        private final List<ReadinessCheck> checks;

        public Readiness(boolean ready, List<ReadinessCheck> checks) {
            this.ready = ready;
            this.checks = checks;
        }
    }

    /** Thông tin công khai cho app/web/kiosk. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class PublicStore {
        private final String name;
        private final String address;
        private final String phone;
        private final String timezone;
        private final boolean washEnabled;
        private final boolean dryEnabled;
        private final boolean washDryEnabled;
        private final boolean laundryServiceEnabled;
        private final boolean ready;
        private final boolean openNow;
        private final List<HourView> openingHours;
        private final List<ClosureView> upcomingClosures;
        private final int maxAdvanceBookingHours;
        private final int depositPercent;
        private final int graceMinutes;
        private final int earlyCheckinMinutes;
        private final int startWindowMinutes;
        private final int freeCancelBeforeMinutes;
        private final int freeCancelAfterBookingMinutes;
        private final int kioskMaxWaitMinutes;
        private final /** Mã giảm giá thưởng check-out ở kiosk (0: chương trình đang tắt). */
                              long checkoutRewardVnd;
        private final /** Đơn tối thiểu để dùng mã giảm giá. */
                              long voucherMinOrderVnd;

        public PublicStore(String name, String address, String phone, String timezone, boolean washEnabled, boolean dryEnabled, boolean washDryEnabled, boolean laundryServiceEnabled, boolean ready, boolean openNow, List<HourView> openingHours, List<ClosureView> upcomingClosures, int maxAdvanceBookingHours, int depositPercent, int graceMinutes, int earlyCheckinMinutes, int startWindowMinutes, int freeCancelBeforeMinutes, int freeCancelAfterBookingMinutes, int kioskMaxWaitMinutes, /** Mã giảm giá thưởng check-out ở kiosk (0: chương trình đang tắt). */
                              long checkoutRewardVnd, /** Đơn tối thiểu để dùng mã giảm giá. */
                              long voucherMinOrderVnd) {
            this.name = name;
            this.address = address;
            this.phone = phone;
            this.timezone = timezone;
            this.washEnabled = washEnabled;
            this.dryEnabled = dryEnabled;
            this.washDryEnabled = washDryEnabled;
            this.laundryServiceEnabled = laundryServiceEnabled;
            this.ready = ready;
            this.openNow = openNow;
            this.openingHours = openingHours;
            this.upcomingClosures = upcomingClosures;
            this.maxAdvanceBookingHours = maxAdvanceBookingHours;
            this.depositPercent = depositPercent;
            this.graceMinutes = graceMinutes;
            this.earlyCheckinMinutes = earlyCheckinMinutes;
            this.startWindowMinutes = startWindowMinutes;
            this.freeCancelBeforeMinutes = freeCancelBeforeMinutes;
            this.freeCancelAfterBookingMinutes = freeCancelAfterBookingMinutes;
            this.kioskMaxWaitMinutes = kioskMaxWaitMinutes;
            this.checkoutRewardVnd = checkoutRewardVnd;
            this.voucherMinOrderVnd = voucherMinOrderVnd;
        }
    }
}
