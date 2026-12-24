package com.laundry.user;

import com.laundry.common.AssignedIdEntity;
import com.laundry.security.Role;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.Instant;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

@Entity
@Table(name = "users")
@Getter
@Setter
public class User extends AssignedIdEntity<UUID> {

    public enum Status { ACTIVE, LOCKED, DISABLED }

    /** Tên hiện thay cho khách đã xóa tài khoản, ở mọi màn của cửa hàng. */
    public static final String DELETED_NAME = "Tài khoản đã xóa";

    @Id
    private UUID id = UUID.randomUUID();
    private String fullName;
    private String email;
    private String phone;
    private String passwordHash;
    @Enumerated(EnumType.STRING)
    private Status status = Status.ACTIVE;
    private Instant emailVerifiedAt;
    private Instant lastLoginAt;
    /** V50: lần đặt lại / đổi mật khẩu gần nhất; lần sai mật khẩu trước mốc này không tính vào khóa đăng nhập (LoginThrottle). */
    private Instant passwordChangedAt;
    /** V58: mật khẩu do người khác đặt, chủ tài khoản chưa đổi ({@link #storeAccount()}); còn bật thì AuthFilter chặn mọi việc khác. */
    private boolean mustChangePassword;
    /** V5: Quản trị viên khóa quyền đặt trước tới mốc này (vi phạm); null = không khóa. */
    private Instant bookingBannedUntil;
    private String bookingBanReason;
    private UUID bookingBannedBy;
    @CreationTimestamp
    private Instant createdAt;
    @UpdateTimestamp
    private Instant updatedAt;
    @Version
    private long version;
    /** V36: claim ver của access token phải bằng số này; tăng lên thì mọi access token đã cấp bị từ chối. */
    private int tokenVersion;
    /** V54: khách tự xóa tài khoản lúc này ({@link AccountDeletionService}); null = chưa xóa. Đã xóa thì không mở lại được. */
    private Instant deletedAt;

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "user_roles", joinColumns = @JoinColumn(name = "user_id"))
    @Column(name = "role")
    @Enumerated(EnumType.STRING)
    private Set<Role> roles = new HashSet<>();

    public Set<Role> roleSet() {
        return roles.isEmpty() ? EnumSet.noneOf(Role.class) : EnumSet.copyOf(roles);
    }

    /** Tài khoản của cửa hàng (nhân viên, chủ, quản trị); còn lại là tài khoản khách. */
    public boolean storeAccount() {
        return roles.contains(Role.STAFF) || roles.contains(Role.OWNER) || roles.contains(Role.ADMIN);
    }

    public boolean isDeleted() {
        return deletedAt != null;
    }

    /** Null khi tài khoản đã xóa: cột chỉ còn giá trị giữ chỗ (NOT NULL, duy nhất), không phải địa chỉ liên hệ. */
    public String getEmail() {
        return isDeleted() ? null : email;
    }

    /** Null khi tài khoản đã xóa, như {@link #getEmail()}. */
    public String getPhone() {
        return isDeleted() ? null : phone;
    }

    /**
     * Xóa dấu vết cá nhân và đánh dấu đã xóa. Email, số điện thoại cũ được nhả ra để đăng ký lại; {@code placeholderPhone}
     * là số giữ chỗ chưa ai dùng, {@code passwordHash} là mật khẩu không ai biết.
     */
    void anonymize(Instant now, String placeholderPhone, String passwordHash) {
        this.fullName = DELETED_NAME;
        this.email = "deleted-" + id + "@deleted.invalid";
        this.phone = placeholderPhone;
        this.passwordHash = passwordHash;
        this.status = Status.DISABLED;
        this.emailVerifiedAt = null;
        this.lastLoginAt = null;
        this.passwordChangedAt = null;
        this.mustChangePassword = false;
        this.bookingBannedUntil = null;
        this.bookingBanReason = null;
        this.bookingBannedBy = null;
        this.deletedAt = now;
    }

    public boolean isActive() {
        return status == Status.ACTIVE;
    }

    /** Mọi access token cấp trước đó hết hiệu lực ngay (xem TokenGate). */
    public void bumpTokenVersion() {
        tokenVersion++;
    }

    public boolean bookingBanned(Instant now) {
        return bookingBannedUntil != null && bookingBannedUntil.isAfter(now);
    }
}
