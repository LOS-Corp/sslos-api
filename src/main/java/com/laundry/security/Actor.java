package com.laundry.security;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.Set;
import java.util.UUID;

/** Ai đang gọi API: người dùng đăng nhập hoặc kiosk. */
public interface Actor {

    @Getter
    @EqualsAndHashCode
    @ToString
    final class User implements Actor {
        private final UUID id;
        private final String email;
        private final Set<Role> roles;
        /** Claim ver của access token; TokenGate so với users.token_version. */
        private final int tokenVersion;

        public User(UUID id, String email, Set<Role> roles) {
            this(id, email, roles, 0);
        }

        public User(UUID id, String email, Set<Role> roles, int tokenVersion) {
            this.id = id;
            this.email = email;
            this.roles = roles;
            this.tokenVersion = tokenVersion;
        }

        public boolean has(Role role) {
            return roles.contains(role);
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    final class Kiosk implements Actor {
        private final UUID id;
        private final String code;

        public Kiosk(UUID id, String code) {
            this.id = id;
            this.code = code;
        }
    }

    /** Người gọi API hiện tại; null nếu chưa đăng nhập. */
    static Actor current() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null) {
            return null;
        }
        Object principal = auth.getPrincipal();
        if (principal instanceof Actor) {
            return (Actor) principal;
        }
        return null;
    }

    /** Người dùng đang đăng nhập; chưa đăng nhập (hoặc là kiosk) thì báo UNAUTHORIZED. */
    static User user() {
        Actor actor = current();
        if (actor instanceof User) {
            return (User) actor;
        }
        throw new BusinessException(ErrorCode.UNAUTHORIZED);
    }

    static UUID userId() {
        return user().getId();
    }

    /** Id người dùng đang đăng nhập; null nếu chưa đăng nhập hoặc người gọi là kiosk. */
    static UUID userIdOrNull() {
        Actor actor = current();
        if (actor instanceof User) {
            return ((User) actor).getId();
        }
        return null;
    }

    /** Kiosk đang gọi API; không phải kiosk thì báo UNAUTHORIZED. */
    static Kiosk kiosk() {
        Actor actor = current();
        if (actor instanceof Kiosk) {
            return (Kiosk) actor;
        }
        throw new BusinessException(ErrorCode.UNAUTHORIZED);
    }
}
