package com.laundry.kiosk;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/admin/kiosks")
@RequiredArgsConstructor
@Tag(name = "Admin · Kiosk")
public class AdminKioskController {

    private final KioskAuthService service;

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class CreateKiosk {
        @NotBlank
        @Size(max = 20)
        private final String code;
        @NotBlank
        @Size(max = 120)
        private final String name;

        public CreateKiosk(String code, String name) {
            this.code = code;
            this.name = name;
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

    @GetMapping
    public List<KioskAuthService.KioskView> list() {
        return service.list();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Tạo kiosk (chưa có khóa); ghép bằng mã 6 số hiện trên màn hình kiosk để kiosk nhận khóa")
    public KioskAuthService.KioskView create(@Valid @RequestBody CreateKiosk body) {
        return service.create(body.getCode().trim(), body.getName().trim());
    }

    @PostMapping("/{id}/revoke-key")
    @Operation(summary = "Thu hồi khóa kiosk: máy kiosk bị từ chối ngay và về màn ghép; sau đó mới ghép lại được")
    public KioskAuthService.KioskView revoke(@PathVariable UUID id, @Valid @RequestBody ReasonBody body) {
        return service.revokeKey(id, body.getReason());
    }

    @PostMapping("/{id}/disable")
    public KioskAuthService.KioskView disable(@PathVariable UUID id, @Valid @RequestBody ReasonBody body) {
        return service.setStatus(id, false, body.getReason());
    }

    @PostMapping("/{id}/enable")
    public KioskAuthService.KioskView enable(@PathVariable UUID id, @Valid @RequestBody ReasonBody body) {
        return service.setStatus(id, true, body.getReason());
    }
}
