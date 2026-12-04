package com.laundry.realtime;

import com.laundry.kiosk.KioskAuthService;
import com.laundry.security.Actor;
import com.laundry.security.JwtService;
import com.laundry.security.Role;
import com.laundry.security.TokenGate;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.MessageDeliveryException;

import java.security.Principal;
import java.time.Clock;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Chỉ nhân viên / chủ cửa hàng / quản trị viên có JWT hợp lệ mới kết nối được kênh realtime. */
class RealtimeConfigTest {

    final JwtService jwt = new JwtService("0123456789abcdef0123456789abcdef-test", "laundry", 3600, Clock.systemUTC());
    final KioskAuthService kiosks = mock(KioskAuthService.class);
    final TokenGate gate = mock(TokenGate.class);
    final RealtimeConfig config = new RealtimeConfig(jwt, kiosks, gate, new RealtimeSessions());

    RealtimeConfigTest() {
        when(gate.accepts(any(Actor.User.class))).thenReturn(true);
    }

    @Test
    void acceptsOperatorToken() {
        for (Role role : List.of(Role.STAFF, Role.OWNER, Role.ADMIN)) {
            Principal p = config.authenticate("Bearer " + jwt.issue(UUID.randomUUID(), "a@b.c", List.of(role)), null);
            assertThat(p).isNotNull();
        }
    }

    @Test
    void rejectsCustomerMissingOrInvalidToken() {
        String customer = jwt.issue(UUID.randomUUID(), "a@b.c", List.of(Role.CUSTOMER));
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                config.authenticate("Bearer " + customer, null);
            }
        }).isInstanceOf(MessageDeliveryException.class);
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                config.authenticate(null, null);
            }
        }).isInstanceOf(MessageDeliveryException.class);
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                config.authenticate("Bearer not-a-jwt", null);
            }
        }).isInstanceOf(MessageDeliveryException.class);
    }

    @Test
    void rejectsTokenOfEndedSession() {
        String staff = jwt.issue(UUID.randomUUID(), "a@b.c", List.of(Role.STAFF));
        when(gate.accepts(any(Actor.User.class))).thenReturn(false);
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                config.authenticate("Bearer " + staff, null);
            }
        }).isInstanceOf(MessageDeliveryException.class);
    }

    @Test
    void acceptsActiveKioskKeyAndRejectsUnknownKey() {
        when(kiosks.authenticate("good")).thenReturn(new Actor.Kiosk(UUID.randomUUID(), "K1"));
        when(kiosks.authenticate("bad")).thenReturn(null);
        assertThat(config.authenticate(null, "good")).isNotNull();
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                config.authenticate(null, "bad");
            }
        }).isInstanceOf(MessageDeliveryException.class);
    }

    @Test
    void keylessModeConnectsKioskWithoutAnyKey() {
        when(kiosks.openKiosk()).thenReturn(new Actor.Kiosk(UUID.randomUUID(), "KIOSK"));
        when(kiosks.authenticate("old")).thenReturn(null);
        assertThat(config.authenticate(null, null)).isNotNull();
        // Khóa cũ còn lưu trên máy kiosk vẫn kết nối được (rơi về kiosk dùng chung).
        assertThat(config.authenticate(null, "old")).isNotNull();
    }
}
