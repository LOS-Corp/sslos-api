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
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
@Tag(name = "Xác thực")
public class AuthController {

    private final AuthService service;

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class RegisterRequest {
        @NotBlank
        @Size(max = 120)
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
    public Map<String, String> logout() {
        service.logout(Actor.userId());
        return Map.of("message", "Đã đăng xuất");
    }

    @PostMapping("/forgot-password")
    public Map<String, String> forgot(@Valid @RequestBody ForgotRequest body) {
        service.forgotPassword(body.getEmail());
        return Map.of("message", "Nếu email đã đăng ký, bạn sẽ nhận được hướng dẫn đặt lại mật khẩu");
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
