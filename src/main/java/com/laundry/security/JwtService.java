package com.laundry.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Access token HS256: sub = userId, email, roles, ver (phiên bản token của tài khoản, xem {@link TokenGate}).
 * Refresh token là mã ngẫu nhiên lưu DB (AuthService).
 */
@Service
public class JwtService {

    private final SecretKey key;
    private final String issuer;
    private final long expirationSeconds;
    private final Clock clock;

    public JwtService(@Value("${app.jwt.secret}") String secret,
                      @Value("${app.jwt.issuer}") String issuer,
                      @Value("${app.jwt.expiration-seconds}") long expirationSeconds,
                      Clock clock) {
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 32) throw new IllegalStateException("JWT_SECRET must be at least 32 bytes");
        this.key = Keys.hmacShaKeyFor(bytes);
        this.issuer = issuer;
        this.expirationSeconds = expirationSeconds;
        this.clock = clock;
    }

    public long expirationSeconds() {
        return expirationSeconds;
    }

    public String issue(UUID userId, String email, Collection<Role> roles) {
        return issue(userId, email, roles, 0);
    }

    public String issue(UUID userId, String email, Collection<Role> roles, int tokenVersion) {
        Instant now = clock.instant();
        return Jwts.builder()
                .subject(userId.toString())
                .issuer(issuer)
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(expirationSeconds)))
                .claim("email", email)
                .claim("roles", roleNames(roles))
                .claim("ver", tokenVersion)
                .signWith(key)
                .compact();
    }

    /** Tên các vai trò, giữ đúng thứ tự của tập vai trò. */
    private static List<String> roleNames(Collection<Role> roles) {
        List<String> names = new ArrayList<>();
        for (Role role : roles) {
            names.add(role.name());
        }
        return names;
    }

    /** Người dùng trong token; null nếu token sai / hết hạn. */
    public Actor.User parse(String token) {
        try {
            Claims claims = Jwts.parser().verifyWith(key).requireIssuer(issuer)
                    .clock(new io.jsonwebtoken.Clock() {
                        @Override
                        public Date now() {
                            return Date.from(clock.instant());
                        }
                    }).build()
                    .parseSignedClaims(token).getPayload();
            Set<Role> roles = EnumSet.noneOf(Role.class);
            Object raw = claims.get("roles");
            if (raw instanceof List<?>) {
                List<?> list = (List<?>) raw;
                for (Object r : list) {
                    try {
                        roles.add(Role.valueOf(String.valueOf(r)));
                    } catch (IllegalArgumentException ignored) {
                        // vai trò không còn tồn tại
                    }
                }
            }
            UUID userId = UUID.fromString(claims.getSubject());
            String email = claims.get("email", String.class);
            // Token cấp trước V36 không có ver: coi là 0.
            Object ver = claims.get("ver");
            int tokenVersion = ver instanceof Number ? ((Number) ver).intValue() : 0;
            return new Actor.User(userId, email, Set.copyOf(roles), tokenVersion);
        } catch (JwtException | IllegalArgumentException e) {
            return null;
        }
    }
}
