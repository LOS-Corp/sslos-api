package com.laundry.kiosk;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** Ghép kiosk bằng mã 6 số: kiosk xin mã và hỏi trạng thái (công khai), Quản trị viên duyệt mã (admin). */
@RestController
@RequiredArgsConstructor
@Tag(name = "Kiosk · Ghép bằng mã")
public class KioskPairingController {

    private final KioskPairingService service;
    private final KioskAuthService auth;

    /** keyRequired=false: kiosk dùng ngay, không cần ghép hay nhập khóa. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class KioskConfig {
        private final boolean keyRequired;

        public KioskConfig(boolean keyRequired) {
            this.keyRequired = keyRequired;
        }
    }

    @org.springframework.web.bind.annotation.GetMapping("/api/public/kiosk-config")
    @Operation(summary = "Kiosk có cần khóa không (app.kiosk.require-key); không cần thì kiosk vào thẳng màn chính")
    public KioskConfig config() {
        return new KioskConfig(auth.keyRequired());
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class PollBody {
        @NotBlank
        private final String pollToken;

        public PollBody(String pollToken) {
            this.pollToken = pollToken;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ApproveBody {
        @NotBlank
        private final String code;
        @NotBlank
        private final String reason;

        public ApproveBody(String code, String reason) {
            this.code = code;
            this.reason = reason;
        }
    }

    @PostMapping("/api/public/kiosk-pairings")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Kiosk chưa cài xin mã ghép 6 số (hết hạn sau 10 phút) và poll token")
    public KioskPairingService.Started start() {
        return service.start();
    }

    @PostMapping("/api/public/kiosk-pairings/{id}/status")
    @Operation(summary = "Kiosk hỏi trạng thái mã ghép; khi đã duyệt thì trả khóa kiosk, hỏi lại vẫn có cho tới khi mã hết hạn")
    public KioskPairingService.Status status(@PathVariable UUID id, @Valid @RequestBody PollBody body) {
        return service.poll(id, body.getPollToken());
    }

    @PostMapping("/api/admin/kiosks/{id}/pair")
    @Operation(summary = "Duyệt mã ghép đang hiện trên kiosk: cấp khóa mới cho kiosk này (khóa cũ hết hiệu lực)")
    public KioskAuthService.KioskView approve(@PathVariable UUID id, @Valid @RequestBody ApproveBody body) {
        return service.approve(id, body.getCode(), body.getReason());
    }
}
