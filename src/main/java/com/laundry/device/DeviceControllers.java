package com.laundry.device;

import com.laundry.common.Reasons;
import com.laundry.device.asset.DeviceAssetService;
import com.laundry.device.link.DeviceIds;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class DeviceControllers {

    private DeviceControllers() {
    }

    /** Bo mạch tự gọi (không đăng nhập), xem DeviceRegistrationService. */
    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Bo mạch · Đăng ký")
    public static class RegistrationController {
        private final DeviceRegistrationService service;

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class ChallengeRequest {
            @NotBlank
            @Pattern(regexp = DeviceIds.REGEX)
            private final String deviceId;

            public ChallengeRequest(String deviceId) {
                this.deviceId = deviceId;
            }
        }

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class RegisterRequest {
            @NotBlank
            @Pattern(regexp = DeviceIds.REGEX)
            private final String deviceId;
            @Size(max = 40)
            private final String firmwareVersion;
            @Size(max = 16)
            private final String deviceType;
            @NotBlank
            @Size(max = 200)
            private final String publicKey;
            @NotBlank
            @Size(max = 100)
            private final String nonce;
            @NotBlank
            @Size(max = 200)
            private final String signature;
            private final Integer rssi;

            public RegisterRequest(String deviceId, String firmwareVersion, String deviceType, String publicKey, String nonce, String signature, Integer rssi) {
                this.deviceId = deviceId;
                this.firmwareVersion = firmwareVersion;
                this.deviceType = deviceType;
                this.publicKey = publicKey;
                this.nonce = nonce;
                this.signature = signature;
                this.rssi = rssi;
            }
        }

        @PostMapping("/api/devices/register/challenge")
        @Operation(summary = "Nonce dùng một lần (1 phút); bo ký LAUNDRYOS-REGISTER|<deviceId>|<nonce>")
        public DeviceRegistrationService.Challenge challenge(@Valid @RequestBody ChallengeRequest body,
                                                            HttpServletRequest http) {
            return service.challenge(body.getDeviceId(), http.getRemoteAddr());
        }

        @PostMapping("/api/devices/register")
        @Operation(summary = "200: tài khoản MQTT niêm phong bằng khóa của bo; 403 {state: AUTH_FAILED | REVOKED}")
        public ResponseEntity<Object> register(@Valid @RequestBody RegisterRequest body, HttpServletRequest http) {
            Object result = service.register(body.getDeviceId(), body.getPublicKey(), body.getNonce(), body.getSignature(),
                    body.getFirmwareVersion(), body.getDeviceType(), body.getRssi(), http.getRemoteAddr());
            return result instanceof DeviceRegistrationService.Refused
                    ? ResponseEntity.status(HttpStatus.FORBIDDEN).body(result)
                    : ResponseEntity.ok(result);
        }
    }

    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Admin · Thiết bị IoT")
    public static class AdminDeviceController {
        private final DeviceAdminService service;
        private final DeviceCommandService commands;
        private final DeviceAssetService assets;

        /** asset (tùy chọn): xác nhận tài sản ngay khi duyệt, cùng một giao dịch. */
        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class ApproveBody {
            @NotBlank
            private final String fingerprint;
            @Valid
            private final DeviceAssetService.AssetInput asset;

            public ApproveBody(String fingerprint, DeviceAssetService.AssetInput asset) {
                this.fingerprint = fingerprint;
                this.asset = asset;
            }
        }

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class BindBody {
            private final UUID machineId;
            private final UUID lockerId;
            @NotBlank
            private final String reason;

            public BindBody(UUID machineId, UUID lockerId, String reason) {
                this.machineId = machineId;
                this.lockerId = lockerId;
                this.reason = reason;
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

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class ReplaceBody {
            @NotBlank
            @Pattern(regexp = DeviceIds.REGEX)
            private final String replacementId;
            @NotBlank
            private final String reason;

            public ReplaceBody(String replacementId, String reason) {
                this.replacementId = replacementId;
                this.reason = reason;
            }
        }

        /**
         * Chủ cửa hàng setup và vận hành cửa hàng: thêm máy, tủ đồ, gắn / gỡ / thay thiết bị (/api/owner/devices/{id}/...,
         * máy thì qua MachineDeploymentController /pairing), nhận bàn giao (commission). Quản trị viên không đụng vào máy,
         * tủ (kể cả self-test): duyệt thiết bị mới, thu hồi, quên, đặt lại Wi-Fi.
         */
        @GetMapping({"/api/admin/devices", "/api/owner/devices"})
        public List<DeviceAdminService.DeviceView> list() {
            return service.list();
        }

        @GetMapping({"/api/admin/devices/{id}", "/api/owner/devices/{id}"})
        public DeviceAdminService.DeviceView get(@PathVariable String id) {
            return service.get(id);
        }

        @PostMapping("/api/admin/devices/{id}/approve")
        @Operation(summary = "Duyệt khóa của bo; fingerprint là mã XT A1B2-C3D4 hiện trên màn hình bo; asset tùy chọn")
        public DeviceAdminService.DeviceView approve(@PathVariable String id, @Valid @RequestBody ApproveBody body) {
            return assets.approve(id, body.getFingerprint(), body.getAsset());
        }

        /** Gắn thiết bị là việc setup cửa hàng: chỉ chủ cửa hàng. Quản trị viên thay thiết bị hỏng qua /replace. */
        @PostMapping("/api/owner/devices/{id}/bind")
        @Operation(summary = "Chủ cửa hàng gắn thiết bị đã duyệt vào máy (đúng loại) hoặc tủ đồ")
        public DeviceAdminService.DeviceView bind(@PathVariable String id, @Valid @RequestBody BindBody body) {
            return service.bind(id, body.getMachineId(), body.getLockerId(), body.getReason());
        }

        /** Gỡ thiết bị khỏi máy / tủ: việc của chủ cửa hàng (Quản trị viên không đụng vào máy, tủ). */
        @PostMapping("/api/owner/devices/{id}/unbind")
        public DeviceAdminService.DeviceView unbind(@PathVariable String id, @Valid @RequestBody ReasonBody body) {
            return service.unbind(id, body.getReason());
        }

        /** Thay thiết bị hỏng của máy / tủ bằng thiết bị dự phòng đã duyệt: việc của chủ cửa hàng. */
        @PostMapping("/api/owner/devices/{id}/replace")
        @Operation(summary = "Thay thiết bị đang gắn bằng thiết bị dự phòng đã duyệt, cùng loại; máy/tủ giữ nguyên; từ chối khi máy có khách")
        public DeviceAdminService.DeviceView replace(@PathVariable String id, @Valid @RequestBody ReplaceBody body) {
            return service.replace(id, body.getReplacementId(), body.getReason());
        }

        @PostMapping("/api/admin/devices/{id}/revoke")
        public DeviceAdminService.DeviceView revoke(@PathVariable String id, @Valid @RequestBody ReasonBody body) {
            return service.revokeUnbound(id, body.getReason());
        }

        @DeleteMapping("/api/admin/devices/{id}")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        public void forget(@PathVariable String id, @RequestParam String reason) {
            service.forget(id, reason);
        }

        @PostMapping("/api/admin/devices/{id}/network-reset")
        @Operation(summary = "Đưa bo về chế độ cài Wi-Fi (bo từ chối khi đang chạy)")
        public Map<String, String> networkReset(@PathVariable String id, @Valid @RequestBody ReasonBody body) {
            Reasons.require(body.getReason());
            commands.network(id, "RESET");
            return Map.of("message", "Đã gửi lệnh");
        }
    }

    @RestController
    @RequiredArgsConstructor
    @Tag(name = "Nhân viên · Lệnh máy")
    public static class StaffCommandController {
        private final DeviceCommandService commands;

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class CommandBody {
            @NotBlank
            private final String type;
            @NotBlank
            private final String reason;

            public CommandBody(String type, String reason) {
                this.type = type;
                this.reason = reason;
            }
        }

        @Getter
        @EqualsAndHashCode
        @ToString
        public static final class CommandView {
            private final UUID id;
            private final String type;
            private final DeviceCommand.Status status;
            private final Instant createdAt;

            public CommandView(UUID id, String type, DeviceCommand.Status status, Instant createdAt) {
                this.id = id;
                this.type = type;
                this.status = status;
                this.createdAt = createdAt;
            }
        }

        @PostMapping("/api/staff/machines/{id}/commands")
        @Operation(summary = "Ra lệnh cho máy: STOP, RESET, STATUS, SELF_TEST; bắt buộc lý do, ghi nhật ký")
        public CommandView command(@PathVariable UUID id, @Valid @RequestBody CommandBody body) {
            DeviceCommand c = commands.staffMachineCommand(id, body.getType().trim().toUpperCase(), body.getReason());
            return new CommandView(c.getId(), c.getCommandType(), c.getStatus(), c.getCreatedAt());
        }
    }
}
