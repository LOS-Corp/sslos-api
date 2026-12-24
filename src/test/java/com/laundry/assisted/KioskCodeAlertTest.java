package com.laundry.assisted;

import com.laundry.kiosk.Kiosk;
import com.laundry.kiosk.KioskRepository;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import com.laundry.security.Role;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** HT2-02, HT4-12: kiosk bị khóa nhập mã mở tủ thì nhân viên và chủ cửa hàng đều được báo. */
class KioskCodeAlertTest {

    private final KioskRepository kiosks = mock(KioskRepository.class);
    private final NotificationService notifications = mock(NotificationService.class);
    private final KioskCodeAlert alert = new KioskCodeAlert(kiosks, notifications, Clock.systemUTC());

    @Test
    void staffAndOwnerHearWhichKioskAndWhatStillWorks() {
        UUID id = UUID.randomUUID();
        Kiosk k = new Kiosk();
        k.setCode("K1");
        k.setName("Cửa chính");
        when(kiosks.findById(id)).thenReturn(Optional.of(k));
        alert.otpLocked(id);
        verify(notifications).notifyRole(eq(Set.of(Role.STAFF, Role.OWNER)), eq(Notification.Type.KIOSK_CODE_LOCKED),
                contains("Kiosk Cửa chính"), contains("QR"), eq("/lockers"), any(), any());
    }

    @Test
    void anUnknownKioskIsIgnored() {
        alert.otpLocked(UUID.randomUUID());
        verifyNoInteractions(notifications);
    }
}
