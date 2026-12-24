package com.laundry.assisted;

import com.laundry.kiosk.Kiosk;
import com.laundry.kiosk.KioskRepository;
import com.laundry.notification.Notification;
import com.laundry.notification.NotificationService;
import com.laundry.security.Role;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Kiosk vừa bị khóa nhập mã mở tủ vì sai {@link LockerCodeThrottle#MAX_FAILURES} lần: báo nhân viên và chủ cửa hàng (HT2-02).
 * Giao dịch riêng, vì lần quét sai luôn kết thúc bằng lỗi và giao dịch của nó bị hủy.
 */
@Component
@RequiredArgsConstructor
public class KioskCodeAlert {

    private final KioskRepository kiosks;
    private final NotificationService notifications;
    private final Clock clock;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void otpLocked(UUID kioskId) {
        Optional<Kiosk> kiosk = kiosks.findById(kioskId);
        if (!kiosk.isPresent()) return;
        String name = kiosk.get().getName() == null || kiosk.get().getName().isBlank() ? kiosk.get().getCode()
                : kiosk.get().getName();
        notifications.notifyRole(Set.of(Role.STAFF, Role.OWNER), Notification.Type.KIOSK_CODE_LOCKED,
                "Kiosk " + name + ": nhập sai mã mở tủ " + LockerCodeThrottle.MAX_FAILURES + " lần",
                "Kiosk tạm khóa nhập mã mở tủ " + LockerCodeThrottle.LOCKOUT.toMinutes()
                        + " phút. Khách vẫn quét được QR hoặc nhập mã đơn và 4 số cuối điện thoại. Ra xem nếu khách cần giúp.",
                "/lockers", NotificationService.MEDIUM, "kiosk-code:" + kioskId + ":" + clock.instant().getEpochSecond());
    }
}
