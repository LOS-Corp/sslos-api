package com.laundry.kiosk;

import com.laundry.security.Actor;
import com.laundry.security.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;

import jakarta.persistence.EntityManager;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** G45: tắt rồi bật kiosk vẫn dùng tiếp khóa cũ; mất mạng đúng lúc nhận khóa thì hỏi lại vẫn có. */
@SpringBootTest(properties = {"app.mqtt.enabled=false", "app.jobs.enabled=false", "app.kiosk.require-key=true"})
@Transactional
class KioskKeyFlowTest {

    @Autowired
    KioskAuthService auth;
    @Autowired
    KioskPairingService pairing;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    EntityManager em;
    UUID kiosk;

    @BeforeEach
    void setup() {
        UUID admin = UUID.randomUUID();
        jdbc.update("insert into users (id, email, phone, full_name, password_hash) values (?, ?, '+84911000111', 'QT', 'x')", admin, admin + "@t.local");
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new Actor.User(admin, "qt@t.local", Set.of(Role.ADMIN)), null, List.of()));
        kiosk = auth.create("K-" + admin.toString().substring(0, 6), "Kiosk thử").getId();
        em.flush();
    }

    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }

    private KioskPairingService.Started paired() {
        KioskPairingService.Started s = pairing.start();
        pairing.approve(kiosk, s.getCode(), "Ghép kiosk");
        em.flush();
        em.clear();
        return s;
    }

    @Test
    void theKeyIsHandedOutAgainUntilTheCodeExpires() {
        KioskPairingService.Started s = paired();
        KioskPairingService.Status first = pairing.poll(s.getPairingId(), s.getPollToken());
        KioskPairingService.Status second = pairing.poll(s.getPairingId(), s.getPollToken());
        assertThat(first.getStatus()).isEqualTo("APPROVED");
        assertThat(second.getStatus()).isEqualTo("APPROVED");
        assertThat(second.getApiKey()).isNotBlank().isEqualTo(first.getApiKey());

        jdbc.update("update kiosk_pairings set expires_at = now() - interval '1 second' where id = ?", s.getPairingId());
        assertThat(pairing.poll(s.getPairingId(), s.getPollToken()).getApiKey()).isNull();
    }

    @Test
    void aRevokedKeyIsNotHandedOutAgain() {
        KioskPairingService.Started s = paired();
        auth.revokeKey(kiosk, "Thu hồi khóa");
        em.flush();
        KioskPairingService.Status after = pairing.poll(s.getPairingId(), s.getPollToken());
        assertThat(after.getStatus()).isEqualTo("CLAIMED");
        assertThat(after.getApiKey()).isNull();
    }

    @Test
    void aDisabledKioskKeepsItsKeyAndWorksAgainWhenEnabled() {
        KioskPairingService.Started s = paired();
        String key = pairing.poll(s.getPairingId(), s.getPollToken()).getApiKey();
        assertThat(auth.disabled(key)).isFalse();
        auth.setStatus(kiosk, false, "Tạm tắt");
        assertThat(auth.authenticate(key)).isNull();
        assertThat(auth.disabled(key)).isTrue();
        assertThat(auth.disabled("kio_sai")).isFalse();
        auth.setStatus(kiosk, true, "Bật lại");
        assertThat(auth.authenticate(key)).isNotNull();
        assertThat(auth.disabled(key)).isFalse();
    }
}
