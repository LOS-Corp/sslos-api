package com.laundry.auth;

import com.laundry.security.Actor;
import com.laundry.user.UserDtos;
import com.laundry.user.UserDtos.UserView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.laundry.notification.EmailTemplates;

import java.nio.charset.StandardCharsets;
import java.util.Map;

@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
@Tag(name = "Xác thực")
public class AuthController {

    private final AuthService service;
    private final EmailVerificationService verification;

    @Value("${app.customer-web-url:}")
    private String customerWebUrl;

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ResendVerificationRequest {
        @NotBlank
        @Email
        private final String email;

        public ResendVerificationRequest(String email) {
            this.email = email;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class RegisterRequest {
        @NotBlank
        @Size(max = 120)
        @Pattern(regexp = UserDtos.NAME_REGEX, message = UserDtos.NAME_MESSAGE)
        private final String fullName;
        @NotBlank
        @Email(regexp = UserDtos.EMAIL_REGEX, message = UserDtos.EMAIL_MESSAGE)
        @Size(max = 254)
        private final String email;
        @NotBlank
        private final String phone;
        @NotBlank
        @Pattern(regexp = UserDtos.PASSWORD_REGEX, message = UserDtos.PASSWORD_MESSAGE)
        private final String password;

        public RegisterRequest(String fullName, String email, String phone, String password) {
            this.fullName = fullName;
            this.email = email;
            this.phone = phone;
            this.password = password;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class LoginRequest {
        @NotBlank
        @Email
        private final String email;
        @NotBlank
        private final String password;

        public LoginRequest(String email, String password) {
            this.email = email;
            this.password = password;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class RefreshRequest {
        @NotBlank
        private final String refreshToken;

        public RefreshRequest(String refreshToken) {
            this.refreshToken = refreshToken;
        }
    }

    /** Mọi trường tùy chọn: client cũ không gửi thân yêu cầu. */
    @Getter
    @EqualsAndHashCode
    public static final class LogoutRequest {
        private final String refreshToken;
        private final Boolean allDevices;

        public LogoutRequest(String refreshToken, Boolean allDevices) {
            this.refreshToken = refreshToken;
            this.allDevices = allDevices;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ForgotRequest {
        @NotBlank
        @Email
        private final String email;

        public ForgotRequest(String email) {
            this.email = email;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ResetCheckRequest {
        @NotBlank
        private final String token;

        public ResetCheckRequest(String token) {
            this.token = token;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ResetRequest {
        @NotBlank
        private final String token;
        @NotBlank
        @Pattern(regexp = UserDtos.PASSWORD_REGEX, message = UserDtos.PASSWORD_MESSAGE)
        private final String newPassword;

        public ResetRequest(String token, String newPassword) {
            this.token = token;
            this.newPassword = newPassword;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ChangeRequest {
        @NotBlank
        private final String currentPassword;
        @NotBlank
        @Pattern(regexp = UserDtos.PASSWORD_REGEX, message = UserDtos.PASSWORD_MESSAGE)
        private final String newPassword;

        public ChangeRequest(String currentPassword, String newPassword) {
            this.currentPassword = currentPassword;
            this.newPassword = newPassword;
        }
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Khách tạo tài khoản (vai trò CUSTOMER, có ví)")
    public UserView register(@Valid @RequestBody RegisterRequest body) {
        return service.register(body.getFullName(), body.getEmail(), body.getPhone(), body.getPassword());
    }

    @PostMapping("/login")
    public AuthService.AuthTokens login(@Valid @RequestBody LoginRequest body, HttpServletRequest http) {
        return service.login(body.getEmail(), body.getPassword(), http.getHeader("User-Agent"), http.getRemoteAddr());
    }

    @PostMapping("/refresh")
    public AuthService.AuthTokens refresh(@Valid @RequestBody RefreshRequest body, HttpServletRequest http) {
        return service.refresh(body.getRefreshToken(), http.getHeader("User-Agent"), http.getRemoteAddr());
    }

    @PostMapping("/logout")
    @Operation(summary = "Đăng xuất thiết bị giữ refreshToken gửi kèm; allDevices = true hoặc không gửi token hợp lệ thì mọi thiết bị")
    public Map<String, String> logout(@RequestBody(required = false) LogoutRequest body) {
        service.logout(Actor.userId(), body == null ? null : body.getRefreshToken(), body != null && Boolean.TRUE.equals(body.getAllDevices()));
        return Map.of("message", "Đã đăng xuất");
    }

    @GetMapping(value = "/verify-email", produces = MediaType.TEXT_HTML_VALUE)
    @Operation(summary = "Khách bấm liên kết trong email đăng ký: xác thực email, trả trang báo kết quả")
    public ResponseEntity<String> verifyEmail(@RequestParam(name = "token", required = false) String token) {
        EmailVerificationService.Result result = verification.verify(token);
        // Trang Tài khoản khi chưa đăng nhập có nút Đăng nhập mở ngay form.
        String login = customerWebUrl == null || customerWebUrl.isBlank() ? null
                : customerWebUrl.replaceAll("/+$", "") + "/account";
        String html;
        if (result == EmailVerificationService.Result.INVALID) {
            html = EmailTemplates.page("Liên kết không còn dùng được",
                    "Liên kết xác thực đã hết hạn hoặc đã được thay bằng liên kết mới. Đăng nhập lại, hệ thống sẽ gửi"
                            + " liên kết mới tới email của bạn.", "Đăng nhập", login);
        } else {
            html = EmailTemplates.page("Đã xác thực email",
                    result == EmailVerificationService.Result.VERIFIED
                            ? "Email của bạn đã được xác thực. Giờ bạn có thể đăng nhập LaundryOS để đặt máy."
                            : "Email này đã được xác thực trước đó. Bạn có thể đăng nhập LaundryOS.",
                    "Đăng nhập", login);
        }
        return ResponseEntity.status(result == EmailVerificationService.Result.INVALID ? HttpStatus.BAD_REQUEST : HttpStatus.OK)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .contentType(new MediaType(MediaType.TEXT_HTML, StandardCharsets.UTF_8))
                .body(html);
    }

    @PostMapping("/resend-verification")
    @Operation(summary = "Gửi lại email xác thực (tối đa 1 lần/phút); luôn trả cùng một câu")
    public Map<String, String> resendVerification(@Valid @RequestBody ResendVerificationRequest body) {
        verification.resend(body.getEmail());
        return Map.of("message", "Nếu email đã đăng ký và chưa xác thực, bạn sẽ nhận được email xác thực mới");
    }

    @PostMapping("/forgot-password")
    public Map<String, String> forgot(@Valid @RequestBody ForgotRequest body) {
        service.forgotPassword(body.getEmail());
        return Map.of("message", "Nếu email đã đăng ký, bạn sẽ nhận được hướng dẫn đặt lại mật khẩu");
    }

    @PostMapping("/reset-password/check")
    @Operation(summary = "Kiểm tra liên kết đặt lại mật khẩu khi mở trang (sai, đã dùng, hết hạn → 401 INVALID_TOKEN)")
    public Map<String, Boolean> checkReset(@Valid @RequestBody ResetCheckRequest body) {
        service.checkResetToken(body.getToken());
        return Map.of("valid", true);
    }

    @PostMapping("/reset-password")
    public Map<String, String> reset(@Valid @RequestBody ResetRequest body) {
        service.resetPassword(body.getToken(), body.getNewPassword());
        return Map.of("message", "Đã đặt lại mật khẩu");
    }

    @PostMapping("/change-password")
    @Operation(summary = "Đổi mật khẩu: mọi phiên khác bị đăng xuất ngay; trả cặp token mới cho thiết bị đang đổi")
    public AuthService.AuthTokens change(@Valid @RequestBody ChangeRequest body, HttpServletRequest http) {
        return service.changePassword(Actor.userId(), body.getCurrentPassword(), body.getNewPassword(),
                http.getHeader("User-Agent"), http.getRemoteAddr());
    }
}
