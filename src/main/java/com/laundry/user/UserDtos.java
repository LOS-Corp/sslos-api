package com.laundry.user;

import com.laundry.security.Role;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;

public final class UserDtos {

    private UserDtos() {
    }

    /**
     * Họ tên (UAT ADM-14): bắt đầu bằng chữ cái (mọi thứ tiếng), sau đó gồm chữ, số, khoảng trắng và các dấu . ' ’ -.
     * Để trống thì @NotBlank báo, nên mẫu này bỏ qua chuỗi trống. Web khách và web quản lý chép lại quy tắc và câu báo này.
     */
    public static final String NAME_REGEX = "^\\s*(\\p{L}[\\p{L}\\p{M}\\p{Nd} .'’-]*)?$";
    public static final String NAME_MESSAGE = "Họ tên bắt đầu bằng chữ cái, chỉ gồm chữ, số, khoảng trắng và các dấu . ' -";

    /**
     * Quy tắc mật khẩu chung (UAT 11/12, người dùng chọn bắt ký tự đặc biệt ở mọi nơi): 8–72 ký tự, có chữ thường, chữ hoa,
     * số và ký tự đặc biệt. Chỉ áp khi đặt mật khẩu mới; mật khẩu cũ vẫn đăng nhập được. Web khách, web quản lý chép lại
     * đúng quy tắc và câu báo lỗi này.
     */
    public static final String PASSWORD_REGEX = "^(?=.*[a-z])(?=.*[A-Z])(?=.*\\d)(?=.*[^A-Za-z\\d]).{8,72}$";
    public static final String PASSWORD_MESSAGE = "Mật khẩu 8–72 ký tự, gồm chữ hoa, chữ thường, số và ký tự đặc biệt";

    /** Bộ mã hóa mật khẩu nhận tối đa 72 byte; chữ có dấu chiếm 2-3 byte nên đếm ký tự ở PASSWORD_REGEX là chưa đủ. */
    public static void requirePasswordFits(String password) {
        if (password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 72) {
            throw new com.laundry.common.error.BusinessException(com.laundry.common.error.ErrorCode.VALIDATION_FAILED,
                    "Mật khẩu quá dài. Chữ có dấu tính nhiều hơn một ký tự, hãy chọn mật khẩu ngắn hơn hoặc không dấu.");
        }
    }

    /**
     * Email tạo tài khoản: @Email mặc định nhận cả "s@a" (không có đuôi tên miền), không gửi thư tới được.
     * Bắt buộc phần tên miền có dấu chấm và đuôi từ 2 chữ cái trở lên.
     */
    public static final String EMAIL_REGEX = "^[^@\\s]+@[^@\\s]+\\.[A-Za-z]{2,}$";
    public static final String EMAIL_MESSAGE = "Email không hợp lệ, ví dụ: ten@gmail.com";

    /** bookingBannedUntil: còn bị khóa đặt trước tới mốc này (đã hết hạn thì null). */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class UserView {
        private final UUID id;
        private final String fullName;
        private final String email;
        private final String phone;
        private final Set<Role> roles;
        private final User.Status status;
        private final Instant createdAt;
        private final Instant lastLoginAt;
        private final Instant bookingBannedUntil;
        private final String bookingBanReason;
        /** Khách tự đăng ký đã bấm liên kết xác thực email chưa (chưa thì không đăng nhập được). */
        private final boolean emailVerified;
        /** Khách đã tự xóa tài khoản lúc này (V54): email, phone null, không thao tác gì được nữa. Null = chưa xóa. */
        private final Instant deletedAt;
        /** Mật khẩu do người khác đặt: phải đổi trước khi dùng tiếp (V58). */
        private final boolean mustChangePassword;
        /** Đang tạm khóa đăng nhập vì sai mật khẩu nhiều lần tới lúc này; chỉ có ở danh sách tài khoản, nơi khác null. */
        private final Instant loginLockedUntil;

        public UserView(UUID id, String fullName, String email, String phone, Set<Role> roles, User.Status status, Instant createdAt, Instant lastLoginAt, Instant bookingBannedUntil, String bookingBanReason, boolean emailVerified, Instant deletedAt, boolean mustChangePassword, Instant loginLockedUntil) {
            this.id = id;
            this.fullName = fullName;
            this.email = email;
            this.phone = phone;
            this.roles = roles;
            this.status = status;
            this.createdAt = createdAt;
            this.lastLoginAt = lastLoginAt;
            this.bookingBannedUntil = bookingBannedUntil;
            this.bookingBanReason = bookingBanReason;
            this.emailVerified = emailVerified;
            this.deletedAt = deletedAt;
            this.mustChangePassword = mustChangePassword;
            this.loginLockedUntil = loginLockedUntil;
        }

        public static UserView of(User u) {
            return of(u, null);
        }

        public static UserView of(User u, Instant loginLockedUntil) {
            boolean banned = u.bookingBanned(Instant.now());
            return new UserView(u.getId(), u.getFullName(), u.getEmail(), u.getPhone(), u.roleSet(), u.getStatus(),
                    u.getCreatedAt(), u.getLastLoginAt(), banned ? u.getBookingBannedUntil() : null,
                    banned ? u.getBookingBanReason() : null, u.getEmailVerifiedAt() != null, u.getDeletedAt(),
                    u.isMustChangePassword(), loginLockedUntil);
        }
    }

    /** until null = gỡ khóa đặt lịch. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class BookingBan {
        private final Instant until;
        @NotBlank
        @Size(max = 255)
        private final String reason;

        public BookingBan(Instant until, String reason) {
            this.until = until;
            this.reason = reason;
        }
    }

    /** Chủ cửa hàng tạo tài khoản nhân viên (chỉ vai trò STAFF). */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class CreateStaff {
        @NotBlank
        @Size(max = 120)
        @Pattern(regexp = NAME_REGEX, message = NAME_MESSAGE)
        private final String fullName;
        @NotBlank
        @Email(regexp = EMAIL_REGEX, message = EMAIL_MESSAGE)
        @Size(max = 254)
        private final String email;
        @NotBlank
        private final String phone;
        @NotBlank
        @Pattern(regexp = PASSWORD_REGEX, message = PASSWORD_MESSAGE)
        private final String password;

        public CreateStaff(String fullName, String email, String phone, String password) {
            this.fullName = fullName;
            this.email = email;
            this.phone = phone;
            this.password = password;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class UpdateProfile {
        @NotBlank
        @Size(max = 120)
        @Pattern(regexp = NAME_REGEX, message = NAME_MESSAGE)
        private final String fullName;
        @NotBlank
        private final String phone;

        public UpdateProfile(String fullName, String phone) {
            this.fullName = fullName;
            this.phone = phone;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class CreateUser {
        @NotBlank
        @Size(max = 120)
        @Pattern(regexp = NAME_REGEX, message = NAME_MESSAGE)
        private final String fullName;
        @NotBlank
        @Email(regexp = EMAIL_REGEX, message = EMAIL_MESSAGE)
        @Size(max = 254)
        private final String email;
        @NotBlank
        private final String phone;
        @NotBlank
        @Pattern(regexp = PASSWORD_REGEX, message = PASSWORD_MESSAGE)
        private final String password;
        @NotEmpty
        private final Set<Role> roles;

        public CreateUser(String fullName, String email, String phone, String password, Set<Role> roles) {
            this.fullName = fullName;
            this.email = email;
            this.phone = phone;
            this.password = password;
            this.roles = roles;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class UpdateRoles {
        @NotEmpty
        private final Set<Role> roles;
        @NotBlank
        private final String reason;

        public UpdateRoles(Set<Role> roles, String reason) {
            this.roles = roles;
            this.reason = reason;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class UpdateStatus {
        private final User.Status status;
        @NotBlank
        private final String reason;

        public UpdateStatus(User.Status status, String reason) {
            this.status = status;
            this.reason = reason;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class AdminUpdateProfile {
        @NotBlank
        @Size(max = 120)
        @Pattern(regexp = NAME_REGEX, message = NAME_MESSAGE)
        private final String fullName;
        @NotBlank
        private final String phone;
        @NotBlank
        private final String reason;

        public AdminUpdateProfile(String fullName, String phone, String reason) {
            this.fullName = fullName;
            this.phone = phone;
            this.reason = reason;
        }
    }

    /** Xác nhận xóa tài khoản bằng mật khẩu hiện tại. */
    @Getter
    @EqualsAndHashCode
    public static final class DeleteAccount {
        @NotBlank
        private final String password;

        public DeleteAccount(String password) {
            this.password = password;
        }
    }

    /** Gửi email liên kết đặt lại mật khẩu cho một tài khoản. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class SendResetLink {
        @NotBlank
        private final String reason;

        public SendResetLink(String reason) {
            this.reason = reason;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ResetPassword {
        @NotBlank
        @Pattern(regexp = PASSWORD_REGEX, message = PASSWORD_MESSAGE)
        private final String password;
        @NotBlank
        private final String reason;

        public ResetPassword(String password, String reason) {
            this.password = password;
            this.reason = reason;
        }
    }
}
