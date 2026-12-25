package com.laundry.user;

import com.laundry.common.Search;
import com.laundry.audit.AuditService;
import com.laundry.auth.PasswordResetTokenRepository;
import com.laundry.auth.RefreshTokenRepository;
import com.laundry.common.Phones;
import com.laundry.common.Reasons;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import com.laundry.user.UserDtos.CreateUser;
import com.laundry.user.UserDtos.UserView;
import com.laundry.wallet.WalletService;
import lombok.RequiredArgsConstructor;
import com.laundry.security.SessionsEndedEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class UserService {

    private final UserRepository users;
    private final RefreshTokenRepository refreshTokens;
    private final PasswordResetTokenRepository resetTokens;
    private final PasswordEncoder passwordEncoder;
    private final WalletService wallets;
    private final AuditService audit;
    private final Clock clock;
    private final ApplicationEventPublisher events;

    public User get(UUID id) {
        Optional<User> found = users.findById(id);
        if (!found.isPresent()) {
            throw BusinessException.notFound("tài khoản");
        }
        return found.get();
    }

    /** Tài khoản còn sửa được: đã xóa thì không ai mở khóa, đổi mật khẩu, đổi quyền hay sửa hồ sơ được nữa. */
    private User editable(UUID id) {
        User u = get(id);
        if (u.isDeleted()) throw new BusinessException(ErrorCode.ACCOUNT_DELETED);
        return u;
    }

    /**
     * Tạo tài khoản; khách hàng có ví ngay (§15.2). Email coi như đã xác thực (chủ cửa hàng / quản trị viên tạo);
     * khách tự đăng ký thì AuthService.register bỏ dấu này và gửi email xác thực.
     */
    @Transactional
    public User create(String fullName, String email, String rawPhone, String password, Set<Role> roles) {
        String phone = Phones.normalize(rawPhone);
        String normalizedEmail = email.trim().toLowerCase();
        if (users.emailTaken(normalizedEmail)) {
            throw new BusinessException(ErrorCode.EMAIL_TAKEN);
        }
        if (users.existsByPhone(phone)) {
            throw new BusinessException(ErrorCode.PHONE_TAKEN);
        }
        UserDtos.requirePasswordFits(password);
        User u = new User();
        u.setFullName(fullName.trim());
        u.setEmail(normalizedEmail);
        u.setPhone(phone);
        u.setPasswordHash(passwordEncoder.encode(password));
        u.setRoles(EnumSet.copyOf(roles));
        u.setEmailVerifiedAt(clock.instant());
        users.saveAndFlush(u);
        if (roles.contains(Role.CUSTOMER)) {
            wallets.open(u.getId());
        }
        return u;
    }

    /**
     * Khách gõ nhầm email lúc đăng ký thì không tự vào được, còn số điện thoại bị giữ. Đăng ký lại bằng số đó được dùng
     * chính tài khoản cũ với tên, email, mật khẩu mới. Nơi gọi đã kiểm liên kết xác thực của tài khoản cũ hết hạn.
     */
    @Transactional
    public User replaceUnverified(User old, String fullName, String email, String password) {
        String normalizedEmail = email.trim().toLowerCase();
        Optional<User> sameEmail = users.findByEmail(normalizedEmail);
        if (sameEmail.isPresent() && !sameEmail.get().getId().equals(old.getId())) {
            throw new BusinessException(ErrorCode.EMAIL_TAKEN);
        }
        UserDtos.requirePasswordFits(password);
        resetTokens.invalidateAll(old.getId(), clock.instant());
        old.setFullName(fullName.trim());
        old.setEmail(normalizedEmail);
        old.setPasswordHash(passwordEncoder.encode(password));
        old.setCreatedAt(clock.instant());
        endSessions(old);
        return users.saveAndFlush(old);
    }

    /** Tài khoản khách chưa xác thực email, chưa có đơn và giao dịch ví nào. */
    @Transactional(readOnly = true)
    public boolean unusedAndUnverified(User u) {
        return u.getEmailVerifiedAt() == null && u.isActive() && u.roleSet().equals(EnumSet.of(Role.CUSTOMER))
                && !users.hasActivity(u.getId());
    }

    @Transactional
    public UserView updateProfile(UUID id, UserDtos.UpdateProfile body) {
        User u = editable(id);
        String phone = Phones.normalize(body.getPhone());
        if (!phone.equals(u.getPhone()) && users.existsByPhone(phone)) {
            throw new BusinessException(ErrorCode.PHONE_TAKEN);
        }
        u.setFullName(body.getFullName().trim());
        u.setPhone(phone);
        return UserView.of(u);
    }

    // ---- Quản trị ----

    @Transactional(readOnly = true)
    public Page<User> search(Role role, User.Status status, String q, int page, int size) {
        // Không truyền null cho :q — Postgres không suy được kiểu tham số trong concat/lower và trả lỗi; "" khớp mọi dòng.
        return users.search(role, status, Search.fold(q), Search.phone(q),
                PageRequest.of(page, Math.min(size, 100), Sort.by("createdAt").descending()));
    }

    @Transactional
    public UserView adminCreate(CreateUser body) {
        User u = create(body.getFullName(), body.getEmail(), body.getPhone(), body.getPassword(), body.getRoles());
        u.setMustChangePassword(u.storeAccount());
        audit.user("USER_CREATED", "user", u.getId().toString(), "Tạo tài khoản " + u.getEmail(), null,
                Map.of("roles", body.getRoles()));
        return UserView.of(u);
    }

    @Transactional
    public UserView updateRoles(UUID id, Set<Role> roles, String reason) {
        User u = editable(id);
        if (u.getId().equals(Actor.userId()) && !roles.contains(Role.ADMIN) && u.getRoles().contains(Role.ADMIN)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Không thể tự bỏ quyền quản trị của chính mình");
        }
        Set<Role> before = u.roleSet();
        u.getRoles().clear();
        u.getRoles().addAll(roles);
        // Không còn vai trò cửa hàng thì thành tài khoản khách: khách không có màn bắt đổi mật khẩu.
        if (!u.storeAccount()) u.setMustChangePassword(false);
        if (!before.equals(u.roleSet())) {
            // Quyền mới có hiệu lực ngay: token cũ còn mang vai trò cũ.
            endSessions(u);
        }
        if (roles.contains(Role.CUSTOMER)) {
            wallets.open(u.getId());
        }
        audit.user("USER_ROLES_CHANGED", "user", id.toString(), Reasons.require(reason),
                Map.of("roles", before), Map.of("roles", roles));
        return UserView.of(u);
    }

    /** Quản trị viên sửa họ tên, số điện thoại của một tài khoản (email là định danh đăng nhập, không đổi). */
    @Transactional
    public UserView adminUpdateProfile(UUID id, String fullName, String rawPhone, String reason) {
        User u = editable(id);
        String phone = Phones.normalize(rawPhone);
        if (!phone.equals(u.getPhone()) && users.existsByPhone(phone)) {
            throw new BusinessException(ErrorCode.PHONE_TAKEN);
        }
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("fullName", u.getFullName());
        before.put("phone", u.getPhone());
        u.setFullName(fullName.trim());
        u.setPhone(phone);
        audit.user("USER_PROFILE_CHANGED", "user", id.toString(), Reasons.require(reason),
                before, Map.of("fullName", u.getFullName(), "phone", phone));
        return UserView.of(u);
    }

    /**
     * Đặt lại mật khẩu cho tài khoản cửa hàng: mọi phiên đang mở của người đó bị đăng xuất, khóa đăng nhập tạm được gỡ
     * (HT8-02), và lần đăng nhập tới phải đổi mật khẩu (HT8-12). Tài khoản khách thì từ chối: khách tự đặt mật khẩu qua liên
     * kết trong email (AuthService.sendResetLink). Không ghi mật khẩu vào nhật ký.
     */
    @Transactional
    public void adminResetPassword(UUID id, String password, String reason) {
        User u = editable(id);
        if (!u.storeAccount()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST,
                    "Khách tự đặt mật khẩu của mình. Dùng Gửi liên kết đặt lại mật khẩu cho tài khoản khách");
        }
        UserDtos.requirePasswordFits(password);
        resetTokens.invalidateAll(id, clock.instant()); // liên kết "quên mật khẩu" đã gửi trước đó không dùng được nữa
        u.setPasswordHash(passwordEncoder.encode(password));
        u.setPasswordChangedAt(clock.instant()); // gỡ khóa đăng nhập tạm (LoginThrottle)
        u.setMustChangePassword(!id.equals(Actor.userIdOrNull())); // tự đặt cho chính mình thì mật khẩu không ai khác biết
        endSessions(u);
        audit.user("USER_PASSWORD_RESET", "user", id.toString(), Reasons.require(reason), null, null);
    }

    /**
     * Quản trị viên khóa (until trong tương lai) hoặc gỡ khóa (until null) quyền đặt trước của khách vì vi phạm.
     * Khách vẫn đăng nhập, xem đơn, dùng ví; đơn đã đặt giữ nguyên.
     */
    @Transactional
    public UserView setBookingBan(UUID id, java.time.Instant until, String rawReason) {
        String reason = Reasons.require(rawReason);
        User u = editable(id);
        if (!u.getRoles().contains(Role.CUSTOMER)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Chỉ khóa quyền đặt lịch của tài khoản khách hàng");
        }
        if (until != null && !until.isAfter(clock.instant())) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Thời hạn khóa phải ở tương lai");
        }
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("bookingBannedUntil", u.getBookingBannedUntil());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("bookingBannedUntil", until);
        u.setBookingBannedUntil(until);
        u.setBookingBanReason(until == null ? null : reason);
        u.setBookingBannedBy(until == null ? null : Actor.userId());
        audit.user(until == null ? "USER_BOOKING_UNBANNED" : "USER_BOOKING_BANNED", "user", id.toString(), reason,
                before, after);
        return UserView.of(u);
    }

    // ---- Chủ cửa hàng: nhân viên ----

    @Transactional(readOnly = true)
    public Page<User> staff() {
        return users.search(Role.STAFF, null, "", "", PageRequest.of(0, 200, Sort.by("fullName")));
    }

    @Transactional
    public UserView ownerCreateStaff(UserDtos.CreateStaff body) {
        User u = create(body.getFullName(), body.getEmail(), body.getPhone(), body.getPassword(), EnumSet.of(Role.STAFF));
        u.setMustChangePassword(true);
        audit.user("STAFF_CREATED", "user", u.getId().toString(), "Tạo tài khoản nhân viên " + u.getEmail(), null,
                Map.of("roles", u.roleSet()));
        return UserView.of(u);
    }

    /** Chủ cửa hàng khóa / mở tài khoản nhân viên; tài khoản có quyền Chủ cửa hàng hoặc Quản trị viên thì không. */
    @Transactional
    public UserView ownerUpdateStaffStatus(UUID id, User.Status status, String reason) {
        requireStaffOnly(get(id));
        return updateStatus(id, status, reason);
    }

    @Transactional
    public void ownerResetStaffPassword(UUID id, String password, String reason) {
        requireStaffOnly(get(id));
        adminResetPassword(id, password, reason);
    }

    public User requireStaff(UUID id) {
        User u = get(id);
        if (!u.getRoles().contains(Role.STAFF) && !u.getRoles().contains(Role.OWNER)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Tài khoản này không phải nhân viên");
        }
        return u;
    }

    private static void requireStaffOnly(User u) {
        if (!u.getRoles().contains(Role.STAFF) || u.getRoles().contains(Role.OWNER) || u.getRoles().contains(Role.ADMIN)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "Chủ cửa hàng chỉ quản lý tài khoản nhân viên");
        }
    }

    @Transactional
    public UserView updateStatus(UUID id, User.Status status, String reason) {
        User u = editable(id);
        if (u.getId().equals(Actor.userId())) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Không thể tự khóa chính mình");
        }
        User.Status before = u.getStatus();
        u.setStatus(status);
        // Mở khóa cũng chấm dứt phiên cũ để TokenGate quên trạng thái "đã khóa" nó còn nhớ (HT8-04): không thì đăng nhập được
        // rồi bị đá ra ngay trong 30 giây.
        if (status != User.Status.ACTIVE || before != User.Status.ACTIVE) {
            endSessions(u);
        }
        audit.user("USER_STATUS_CHANGED", "user", id.toString(), Reasons.require(reason),
                Map.of("status", before), Map.of("status", status));
        return UserView.of(u);
    }

    /**
     * Đăng xuất tài khoản ở mọi nơi, có hiệu lực ngay: thu hồi mọi refresh token, tăng phiên bản token để mọi access
     * token đã cấp bị từ chối (TokenGate), đóng kết nối realtime đang mở (sau khi transaction commit).
     */
    @Transactional
    public void endSessions(User u) {
        // Thiết bị đang làm mới phiên phải xong trước, nếu không token nó vừa nhận sẽ thoát khỏi lệnh thu hồi bên dưới.
        users.lockRow(u.getId());
        refreshTokens.revokeAll(u.getId(), clock.instant());
        u.bumpTokenVersion();
        events.publishEvent(new SessionsEndedEvent(u.getId()));
    }
}
