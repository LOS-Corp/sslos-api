package com.laundry.kiosk;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import lombok.RequiredArgsConstructor;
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
    public record KioskConfig(boolean keyRequired) {
    }

    @org.springframework.web.bind.annotation.GetMapping("/api/public/kiosk-config")
    @Operation(summary = "Kiosk có cần khóa không (app.kiosk.require-key); không cần thì kiosk vào thẳng màn chính")
    public KioskConfig config() {
        return new KioskConfig(auth.keyRequired());
    }

    public record PollBody(@NotBlank String pollToken) {
    }

    public record ApproveBody(@NotBlank String code, @NotBlank String reason) {
    }

    @PostMapping("/api/public/kiosk-pairings")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Kiosk chưa cài xin mã ghép 6 số (hết hạn sau 10 phút) và poll token")
    public KioskPairingService.Started start() {
        return service.start();
    }

    @PostMapping("/api/public/kiosk-pairings/{id}/status")
    @Operation(summary = "Kiosk hỏi trạng thái mã ghép; khi đã duyệt thì trả khóa kiosk đúng một lần")
    public KioskPairingService.Status status(@PathVariable UUID id, @Valid @RequestBody PollBody body) {
        return service.poll(id, body.pollToken());
    }

    @PostMapping("/api/admin/kiosks/{id}/pair")
    @Operation(summary = "Duyệt mã ghép đang hiện trên kiosk: cấp khóa mới cho kiosk này (khóa cũ hết hiệu lực)")
    public KioskAuthService.KioskView approve(@PathVariable UUID id, @Valid @RequestBody ApproveBody body) {
        return service.approve(id, body.code(), body.reason());
    }
}
