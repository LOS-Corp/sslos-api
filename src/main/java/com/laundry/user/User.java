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

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "user_roles", joinColumns = @JoinColumn(name = "user_id"))
    @Column(name = "role")
    @Enumerated(EnumType.STRING)
    private Set<Role> roles = new HashSet<>();

    public Set<Role> roleSet() {
        return roles.isEmpty() ? EnumSet.noneOf(Role.class) : EnumSet.copyOf(roles);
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
