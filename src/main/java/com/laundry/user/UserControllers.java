package com.laundry.user;

import com.laundry.auth.AuthService;
import com.laundry.auth.LoginEventService;
import com.laundry.common.PageResponse;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import com.laundry.user.UserDtos.UserView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class UserControllers {

    private UserControllers() {
    }

    private static List<UUID> ids(Page<User> users) {
        List<UUID> ids = new ArrayList<>();
        for (User u : users) {
            ids.add(u.getId());
        }
        return ids;
    }

    @RestController
    @RequestMapping("/api/me")
    @RequiredArgsConstructor
    @Tag(name = "Tài khoản của tôi")
    public static class MeController {
        private final UserService service;
        private final AccountDeletionService deletion;

        @GetMapping
        public UserView me() {
            return UserView.of(service.get(Actor.userId()));
        }

        @PutMapping
        public UserView update(@Valid @RequestBody UserDtos.UpdateProfile body) {
            return service.updateProfile(Actor.userId(), body);
        }

        @GetMapping("/deletion")
        @Operation(summary = "Kiểm trước khi xóa tài khoản: các việc còn dở khiến chưa xóa được")
        public AccountDeletionService.Check deletionCheck() {
            return deletion.check(Actor.userId());
        }

        @PostMapping("/deletion")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        @Operation(summary = "Khách tự xóa tài khoản (nhập lại mật khẩu). Còn việc dở: 409 ACCOUNT_DELETE_BLOCKED, details.blockers")
        public void delete(@Valid @RequestBody UserDtos.DeleteAccount body) {
            deletion.delete(Actor.userId(), body.getPassword());
        }
    }

    @RestController
    @RequestMapping("/api/admin/users")
    @RequiredArgsConstructor
    @Tag(name = "Admin · Tài khoản")
    public static class AdminUserController {
        private final UserService service;
        private final AuthService auth;
        private final LoginEventService loginEvents;

        @GetMapping
        @Operation(summary = "Tài khoản, mới tạo trước; lọc theo vai trò, trạng thái (tài khoản đã xóa là DISABLED); q = tên, email, số điện thoại")
        public PageResponse<UserView> search(@RequestParam(required = false) Role role,
                                             @RequestParam(required = false) User.Status status,
                                             @RequestParam(required = false) String q,
                                             @RequestParam(defaultValue = "0") int page,
                                             @RequestParam(defaultValue = "20") int size) {
            Page<User> users = service.search(role, status, q, page, size);
            Map<UUID, Instant> locks = loginEvents.lockedUntil(ids(users));
            return PageResponse.of(users, user -> UserView.of(user, locks.get(user.getId())));
        }

        @PostMapping
        @ResponseStatus(HttpStatus.CREATED)
        public UserView create(@Valid @RequestBody UserDtos.CreateUser body) {
            return service.adminCreate(body);
        }

        @PutMapping("/{id}")
        @Operation(summary = "Sửa họ tên, số điện thoại của tài khoản (bắt buộc lý do, ghi nhật ký)")
        public UserView profile(@PathVariable UUID id, @Valid @RequestBody UserDtos.AdminUpdateProfile body) {
            return service.adminUpdateProfile(id, body.getFullName(), body.getPhone(), body.getReason());
        }

        @PutMapping("/{id}/password")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        @Operation(summary = "Đặt lại mật khẩu tài khoản cửa hàng; người dùng bị đăng xuất và phải đổi mật khẩu khi đăng nhập lại")
        public void resetPassword(@PathVariable UUID id, @Valid @RequestBody UserDtos.ResetPassword body) {
            service.adminResetPassword(id, body.getPassword(), body.getReason());
        }

        @PostMapping("/{id}/password-reset-link")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        @Operation(summary = "Gửi email liên kết đặt lại mật khẩu (tài khoản khách); tối đa 1 lần mỗi phút")
        public void sendResetLink(@PathVariable UUID id, @Valid @RequestBody UserDtos.SendResetLink body) {
            auth.sendResetLink(id, body.getReason());
        }

        @PutMapping("/{id}/roles")
        public UserView roles(@PathVariable UUID id, @Valid @RequestBody UserDtos.UpdateRoles body) {
            return service.updateRoles(id, body.getRoles(), body.getReason());
        }

        @PutMapping("/{id}/status")
        public UserView status(@PathVariable UUID id, @Valid @RequestBody UserDtos.UpdateStatus body) {
            return service.updateStatus(id, body.getStatus(), body.getReason());
        }

        @PutMapping("/{id}/booking-ban")
        @Operation(summary = "Khóa quyền đặt trước của khách tới `until` (vi phạm); until null = gỡ khóa")
        public UserView bookingBan(@PathVariable UUID id, @Valid @RequestBody UserDtos.BookingBan body) {
            return service.setBookingBan(id, body.getUntil(), body.getReason());
        }
    }

    /** Chủ cửa hàng: tạo tài khoản nhân viên, khóa / mở, đặt lại mật khẩu. Không cấp được quyền khác STAFF. */
    @RestController
    @RequestMapping("/api/owner/staff")
    @RequiredArgsConstructor
    @Tag(name = "Chủ cửa hàng · Nhân viên")
    public static class OwnerStaffController {
        private final UserService service;
        private final LoginEventService loginEvents;

        @GetMapping
        public List<UserView> list() {
            Page<User> staff = service.staff();
            Map<UUID, Instant> locks = loginEvents.lockedUntil(ids(staff));
            List<UserView> views = new ArrayList<>();
            for (User u : staff) {
                views.add(UserView.of(u, locks.get(u.getId())));
            }
            return views;
        }

        @PostMapping
        @ResponseStatus(HttpStatus.CREATED)
        public UserView create(@Valid @RequestBody UserDtos.CreateStaff body) {
            return service.ownerCreateStaff(body);
        }

        @PutMapping("/{id}/status")
        public UserView status(@PathVariable UUID id, @Valid @RequestBody UserDtos.UpdateStatus body) {
            return service.ownerUpdateStaffStatus(id, body.getStatus(), body.getReason());
        }

        @PutMapping("/{id}/password")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        public void resetPassword(@PathVariable UUID id, @Valid @RequestBody UserDtos.ResetPassword body) {
            service.ownerResetStaffPassword(id, body.getPassword(), body.getReason());
        }
    }
}
