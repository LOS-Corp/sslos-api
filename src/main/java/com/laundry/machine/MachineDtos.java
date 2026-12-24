package com.laundry.machine;

import com.laundry.common.Money;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;

public final class MachineDtos {

    private MachineDtos() {
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class MachineView {
        private final UUID id;
        private final String code;
        private final String displayName;
        private final Machine.Type type;
        private final BigDecimal capacityKg;
        private final int cycleMinutes;
        /** Giá gốc một lượt của máy (trang quản lý máy sửa giá qua trường này); null = máy chưa đặt giá. */
        private final Long priceVnd;
        /**
         * H7: giá khách trả nếu bắt đầu lúc server trả lời (đã áp khung giờ của bảng giá; không có khung thì bằng
         * {@code priceVnd}); null khi máy chưa đặt giá.
         */
        private final Long priceNowVnd;
        /** H7: nhãn khung giờ đang áp lúc trả lời (vd "Thấp điểm"); null khi đang giá gốc hoặc máy chưa đặt giá. */
        private final String priceLabel;
        private final boolean autoDosing;
        private final Machine.AdminStatus adminStatus;
        private final String statusReason;
        private final MachineStatusResolver.DisplayStatus displayStatus;
        private final boolean online;
        private final String deviceId;
        private final Integer remainingSeconds;
        private final Instant busyUntil;
        private final int displayOrder;
        private final List<PackView> timePacks;
        private final UUID priceProfileId;
        private final String priceProfileName;
        private final Machine.DeploymentStatus deploymentStatus;
        private final Instant lastSelfTestAt;
        private final Boolean lastSelfTestPassed;
        private final Instant maintenanceSince;
        /** UAT N4: số yêu cầu "Máy lỗi" khách gửi còn mở (0 trong danh sách cho khách). */
        private final int openFaultReports;
        /** Lúc khách gửi yêu cầu "Máy lỗi" còn mở gần nhất; null khi {@code openFaultReports = 0}. */
        private final Instant lastFaultReportedAt;
        /** Máy đang chờ bấm START: mã đơn (danh sách cho nhân viên, chủ; danh sách cho khách luôn null, HT3-16). */
        private final String startOrderCode;
        /** Hạn bấm START của đơn đó. */
        private final Instant startBy;
        /** V7: mốc phiên bản để màn sửa thông số gửi lại {@code expectedVersion}. */
        private final long version;

        public MachineView(UUID id, String code, String displayName, Machine.Type type, BigDecimal capacityKg, int cycleMinutes, Long priceVnd, boolean autoDosing, Machine.AdminStatus adminStatus, String statusReason, MachineStatusResolver.DisplayStatus displayStatus, boolean online, String deviceId, Integer remainingSeconds, Instant busyUntil, int displayOrder, List<PackView> timePacks, UUID priceProfileId, String priceProfileName, Machine.DeploymentStatus deploymentStatus, Instant lastSelfTestAt, Boolean lastSelfTestPassed, Instant maintenanceSince, long version) {
            this(id, code, displayName, type, capacityKg, cycleMinutes, priceVnd, autoDosing, adminStatus, statusReason,
                    displayStatus, online, deviceId, remainingSeconds, busyUntil, displayOrder, timePacks, priceProfileId,
                    priceProfileName, deploymentStatus, lastSelfTestAt, lastSelfTestPassed, maintenanceSince, version, priceVnd,
                    null);
        }

        public MachineView(UUID id, String code, String displayName, Machine.Type type, BigDecimal capacityKg, int cycleMinutes, Long priceVnd, boolean autoDosing, Machine.AdminStatus adminStatus, String statusReason, MachineStatusResolver.DisplayStatus displayStatus, boolean online, String deviceId, Integer remainingSeconds, Instant busyUntil, int displayOrder, List<PackView> timePacks, UUID priceProfileId, String priceProfileName, Machine.DeploymentStatus deploymentStatus, Instant lastSelfTestAt, Boolean lastSelfTestPassed, Instant maintenanceSince, long version, Long priceNowVnd, String priceLabel) {
            this.id = id;
            this.code = code;
            this.displayName = displayName;
            this.type = type;
            this.capacityKg = capacityKg;
            this.cycleMinutes = cycleMinutes;
            this.priceVnd = priceVnd;
            this.autoDosing = autoDosing;
            this.adminStatus = adminStatus;
            this.statusReason = statusReason;
            this.displayStatus = displayStatus;
            this.online = online;
            this.deviceId = deviceId;
            this.remainingSeconds = remainingSeconds;
            this.busyUntil = busyUntil;
            this.displayOrder = displayOrder;
            this.timePacks = timePacks;
            this.priceProfileId = priceProfileId;
            this.priceProfileName = priceProfileName;
            this.deploymentStatus = deploymentStatus;
            this.lastSelfTestAt = lastSelfTestAt;
            this.lastSelfTestPassed = lastSelfTestPassed;
            this.maintenanceSince = maintenanceSince;
            this.version = version;
            this.priceNowVnd = priceNowVnd;
            this.priceLabel = priceNowVnd == null ? null : priceLabel;
            this.openFaultReports = 0;
            this.lastFaultReportedAt = null;
            this.startOrderCode = null;
            this.startBy = null;
        }

        private MachineView(MachineView v, String statusReason, int openFaultReports, Instant lastFaultReportedAt,
                            String startOrderCode, Instant startBy) {
            this.id = v.id;
            this.code = v.code;
            this.displayName = v.displayName;
            this.type = v.type;
            this.capacityKg = v.capacityKg;
            this.cycleMinutes = v.cycleMinutes;
            this.priceVnd = v.priceVnd;
            this.autoDosing = v.autoDosing;
            this.adminStatus = v.adminStatus;
            this.statusReason = statusReason;
            this.displayStatus = v.displayStatus;
            this.online = v.online;
            this.deviceId = v.deviceId;
            this.remainingSeconds = v.remainingSeconds;
            this.busyUntil = v.busyUntil;
            this.displayOrder = v.displayOrder;
            this.timePacks = v.timePacks;
            this.priceProfileId = v.priceProfileId;
            this.priceProfileName = v.priceProfileName;
            this.deploymentStatus = v.deploymentStatus;
            this.lastSelfTestAt = v.lastSelfTestAt;
            this.lastSelfTestPassed = v.lastSelfTestPassed;
            this.maintenanceSince = v.maintenanceSince;
            this.version = v.version;
            this.priceNowVnd = v.priceNowVnd;
            this.priceLabel = v.priceLabel;
            this.openFaultReports = openFaultReports;
            this.lastFaultReportedAt = openFaultReports > 0 ? lastFaultReportedAt : null;
            this.startOrderCode = startOrderCode;
            this.startBy = startBy;
        }

        /** Bản sao kèm số yêu cầu "Máy lỗi" còn mở (UAT N4). */
        public MachineView withFaults(int openFaultReports, Instant lastFaultReportedAt) {
            return new MachineView(this, statusReason, openFaultReports, lastFaultReportedAt, startOrderCode, startBy);
        }

        /** Bản sao kèm đơn đang chờ bấm START và hạn của đơn đó. */
        MachineView withStart(String orderCode, Instant by) {
            return new MachineView(this, statusReason, openFaultReports, lastFaultReportedAt, orderCode, by);
        }

        /** Bản cho khách: không kèm ghi chú nhân viên gõ khi khóa máy. */
        MachineView withoutStaffNote() {
            return statusReason == null ? this : new MachineView(this, null, openFaultReports, lastFaultReportedAt, null, null);
        }

        /** {@code now}: giá của máy tại thời điểm trả lời (H7), từ {@code PriceProfileService.quote}/{@code Pricer.quote}. */
        static MachineView of(Machine m, MachineStatusResolver.Live live, List<PackView> packs, String profileName,
                              TimePricing.Applied now) {
            return new MachineView(m.getId(), m.getCode(), m.getDisplayName(), m.getMachineType(), m.getCapacityKg(), m.getCycleMinutes(),
                    m.getPriceVnd(), m.isAutoDosing(), m.getAdminStatus(), com.laundry.device.BoardErrors.reason(m.getStatusReason()), live.getStatus(),
                    live.isOnline(), live.getDeviceId(), live.getRemainingSeconds(), live.getBusyUntil(), m.getDisplayOrder(),
                    packs, m.getPriceProfileId(), profileName, m.getDeploymentStatus(), m.getLastSelfTestAt(),
                    m.getLastSelfTestPassed(), m.getMaintenanceSince(), m.getVersion(),
                    now == null ? m.getPriceVnd() : now.getPriceVnd(), now == null ? null : now.getLabel());
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class PackView {
        private final UUID id;
        private final int minutes;
        private final long priceVnd;
        private final boolean active;

        public PackView(UUID id, int minutes, long priceVnd, boolean active) {
            this.id = id;
            this.minutes = minutes;
            this.priceVnd = priceVnd;
            this.active = active;
        }

        static PackView of(DryerTimePack p) {
            return new PackView(p.getId(), p.getMinutes(), p.getPriceVnd(), p.isActive());
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class CreateMachine {
        @NotBlank
        @Pattern(regexp = "^[A-Z0-9-]{1,10}$", message = "Số hiệu 1-10 ký tự: chữ in hoa, số, gạch ngang")
        private final String code;
        @NotNull
        private final Machine.Type type;
        @NotNull
        @DecimalMin("1.0")
        @DecimalMax("99.9")
        private final BigDecimal capacityKg;
        @Min(1)
        @Max(240)
        private final int cycleMinutes;
        private final boolean autoDosing;
        private final int displayOrder;
        @Size(max = 60, message = "Tên hiển thị tối đa 60 ký tự")
        private final String displayName;

        public CreateMachine(String code, Machine.Type type, BigDecimal capacityKg, int cycleMinutes, boolean autoDosing, int displayOrder, String displayName) {
            this.code = code;
            this.type = type;
            this.capacityKg = capacityKg;
            this.cycleMinutes = cycleMinutes;
            this.autoDosing = autoDosing;
            this.displayOrder = displayOrder;
            this.displayName = displayName;
        }
    }

    /** displayName: null = giữ nguyên, chuỗi rỗng = xóa tên (màn hình hiện số hiệu). */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class UpdateMachine {
        @Size(max = 60, message = "Tên hiển thị tối đa 60 ký tự")
        private final String displayName;
        @DecimalMin("1.0")
        @DecimalMax("99.9")
        private final BigDecimal capacityKg;
        @Min(1)
        @Max(240)
        private final Integer cycleMinutes;
        private final Boolean autoDosing;
        private final Integer displayOrder;
        @NotBlank
        private final String reason;
        /** V7: phiên bản client đọc lúc mở hộp; null = client cũ, bỏ qua kiểm tra. */
        private final Long expectedVersion;

        public UpdateMachine(String displayName, BigDecimal capacityKg, Integer cycleMinutes, Boolean autoDosing, Integer displayOrder, String reason, Long expectedVersion) {
            this.displayName = displayName;
            this.capacityKg = capacityKg;
            this.cycleMinutes = cycleMinutes;
            this.autoDosing = autoDosing;
            this.displayOrder = displayOrder;
            this.reason = reason;
            this.expectedVersion = expectedVersion;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class SetPrice {
        @Min(1000)
        @Max(value = Money.MAX_UNIT_PRICE_VND, message = Money.MAX_UNIT_PRICE_MESSAGE)
        private final Long priceVnd;
        @NotBlank
        private final String reason;

        public SetPrice(Long priceVnd, String reason) {
            this.priceVnd = priceVnd;
            this.reason = reason;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class SetStatus {
        @NotNull
        private final Machine.AdminStatus status;
        @NotBlank
        private final String reason;

        public SetStatus(Machine.AdminStatus status, String reason) {
            this.status = status;
            this.reason = reason;
        }
    }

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
        private final boolean active;
        @NotBlank
        private final String reason;

        public PackBody(int minutes, long priceVnd, boolean active, String reason) {
            this.minutes = minutes;
            this.priceVnd = priceVnd;
            this.active = active;
            this.reason = reason;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class MaintenanceBody {
        @NotNull
        private final Instant startsAt;
        @NotNull
        private final Instant endsAt;
        @NotBlank
        private final String reason;

        public MaintenanceBody(Instant startsAt, Instant endsAt, String reason) {
            this.startsAt = startsAt;
            this.endsAt = endsAt;
            this.reason = reason;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class MaintenanceView {
        private final UUID id;
        private final UUID machineId;
        private final Instant startsAt;
        private final Instant endsAt;
        private final String reason;

        public MaintenanceView(UUID id, UUID machineId, Instant startsAt, Instant endsAt, String reason) {
            this.id = id;
            this.machineId = machineId;
            this.startsAt = startsAt;
            this.endsAt = endsAt;
            this.reason = reason;
        }

        static MaintenanceView of(MachineReservation r) {
            return new MaintenanceView(r.getId(), r.getMachineId(), r.getStartsAt(), r.getEndsAt(), r.getNote());
        }
    }
}
