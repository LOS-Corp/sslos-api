package com.laundry.device;

import com.laundry.audit.AuditService;
import com.laundry.device.link.DeviceLinkHub;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** UAT ADM-20: duyệt bo không làm đổi giờ kết nối lần đầu. */
class DeviceFirstSeenTest {

    private static final String ID = "ESP-06B8D89698F7";
    private static final Instant FIRST = Instant.parse("2026-12-05T16:34:13Z");
    private static final Instant LAST = Instant.parse("2026-12-09T14:25:00Z");
    private static final Instant APPROVED = Instant.parse("2026-12-09T17:49:07Z");

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void approvingKeepsTheFirstConnectionTime() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new Actor.User(UUID.randomUUID(), "admin@example.com", Set.of(Role.ADMIN)), null, List.of()));
        Device d = new Device();
        d.setId(ID);
        d.setKeyFingerprint("4C2B-F3D4");
        d.setCreatedAt(FIRST);
        d.setLastSeenAt(LAST);
        DeviceRepository devices = mock(DeviceRepository.class);
        when(devices.lock(ID)).thenReturn(Optional.of(d));
        when(devices.findById(ID)).thenReturn(Optional.of(d));
        DeviceAdminService service = new DeviceAdminService(devices, null, null, null, null, null,
                mock(DeviceLinkHub.class), mock(AuditService.class), null, Clock.fixed(APPROVED, ZoneOffset.UTC));

        assertThat(service.get(ID).getFirstSeenAt()).isEqualTo(FIRST);
        DeviceAdminService.DeviceView approved = service.approve(ID, "4C2B-F3D4");

        assertThat(approved.getFirstSeenAt()).isEqualTo(FIRST);
        assertThat(approved.getLastSeenAt()).isEqualTo(LAST);
        assertThat(approved.getApprovedAt()).isEqualTo(APPROVED);
    }
}
