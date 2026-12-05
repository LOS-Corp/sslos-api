package com.laundry.machine;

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
        private final Long priceVnd;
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

        public MachineView(UUID id, String code, String displayName, Machine.Type type, BigDecimal capacityKg, int cycleMinutes, Long priceVnd, boolean autoDosing, Machine.AdminStatus adminStatus, String statusReason, MachineStatusResolver.DisplayStatus displayStatus, boolean online, String deviceId, Integer remainingSeconds, Instant busyUntil, int displayOrder, List<PackView> timePacks, UUID priceProfileId, String priceProfileName, Machine.DeploymentStatus deploymentStatus, Instant lastSelfTestAt, Boolean lastSelfTestPassed, Instant maintenanceSince) {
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
        }

        static MachineView of(Machine m, MachineStatusResolver.Live live, List<PackView> packs, String profileName) {
            return new MachineView(m.getId(), m.getCode(), m.getDisplayName(), m.getMachineType(), m.getCapacityKg(), m.getCycleMinutes(),
                    m.getPriceVnd(), m.isAutoDosing(), m.getAdminStatus(), m.getStatusReason(), live.getStatus(),
                    live.isOnline(), live.getDeviceId(), live.getRemainingSeconds(), live.getBusyUntil(), m.getDisplayOrder(),
                    packs, m.getPriceProfileId(), profileName, m.getDeploymentStatus(), m.getLastSelfTestAt(),
                    m.getLastSelfTestPassed(), m.getMaintenanceSince());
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

        public UpdateMachine(String displayName, BigDecimal capacityKg, Integer cycleMinutes, Boolean autoDosing, Integer displayOrder, String reason) {
            this.displayName = displayName;
            this.capacityKg = capacityKg;
            this.cycleMinutes = cycleMinutes;
            this.autoDosing = autoDosing;
            this.displayOrder = displayOrder;
            this.reason = reason;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class SetPrice {
        @Min(1000)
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
