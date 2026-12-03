package com.laundry.security;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Ai đang gọi API: người dùng đăng nhập hoặc kiosk. */
public sealed interface Actor permits Actor.User, Actor.Kiosk {

    @Getter
    @EqualsAndHashCode
    @ToString
    final class User implements Actor {
        private final UUID id;
        private final String email;
        private final Set<Role> roles;

        public User(UUID id, String email, Set<Role> roles) {
            this.id = id;
            this.email = email;
            this.roles = roles;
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

    static Optional<Actor> current() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof Actor actor ? Optional.of(actor) : Optional.empty();
    }

    static User user() {
        return current().filter(User.class::isInstance).map(User.class::cast)
                .orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHORIZED));
    }

    static UUID userId() {
        return user().getId();
    }

    static Optional<UUID> optionalUserId() {
        return current().filter(User.class::isInstance).map(a -> ((User) a).getId());
    }

    static Kiosk kiosk() {
        return current().filter(Kiosk.class::isInstance).map(Kiosk.class::cast)
                .orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHORIZED));
    }
}
