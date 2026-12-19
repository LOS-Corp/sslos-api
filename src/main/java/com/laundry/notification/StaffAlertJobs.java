package com.laundry.notification;

import com.laundry.device.Device;
import com.laundry.device.DeviceCommandService;
import com.laundry.device.DeviceRepository;
import com.laundry.device.link.DeviceLinkHub;
import com.laundry.locker.Locker;
import com.laundry.locker.LockerRepository;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.report.InsightRules;
import com.laundry.report.InsightService;
import com.laundry.security.Role;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.IsoFields;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Tin vận hành không gắn với một thao tác: (2) bo mất kết nối quá ngưỡng, (6) máy chạm ngưỡng bảo trì. Tin trùng sự việc
 * đã có dedupe_key nên chạy lại (khởi động lại máy chủ, nhiều lần trong ngày) không gửi lại.
 */
@Component
@ConditionalOnProperty(prefix = "app.jobs", name = "enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class StaffAlertJobs {

    /**
     * Bo rớt quá ngưỡng này mới báo: cùng ngưỡng hệ thống đã dùng để coi máy là mất kết nối (không nhận đặt trước, lượt
     * đang chạy coi là gián đoạn), nên bo chập chờn vài giây không làm rung chuông.
     */
    static final Duration OFFLINE_AFTER = DeviceCommandService.RECONNECT_GRACE;
    /** Bo mất kết nối từ trước đó quá lâu (lần đầu bật tính năng) thì không báo lại cả loạt. */
    static final Duration OFFLINE_LOOKBACK = Duration.ofHours(24);
    private static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm dd/MM").withZone(ZONE);

    private final DeviceRepository devices;
    private final DeviceLinkHub hub;
    private final MachineRepository machines;
    private final LockerRepository lockers;
    private final InsightService insights;
    private final NotificationService notifications;
    private final Clock clock;

    /** (2) Mỗi phút: bo gắn máy / tủ đã rớt quá {@link #OFFLINE_AFTER} thì nhân viên và chủ cửa hàng được báo một lần. */
    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    public void boardOffline() {
        // Backend chưa nối broker hoặc vừa nối lại: bo chưa kịp vào lại, chưa kết luận được bo nào mất kết nối.
        if (hub.settling(OFFLINE_AFTER)) return;
        Instant now = clock.instant();
        for (Device d : devices.listAll()) {
            try {
                boardOffline(d, now);
            } catch (RuntimeException e) {
                log.warn("Cannot announce offline board {}: {}", d.getId(), e.getMessage());
            }
        }
    }

    void boardOffline(Device d, Instant now) {
        if (d.getLinkState() != Device.LinkState.BOUND || d.isOnline() || hub.isConnected(d.getId())) return;
        Instant since = d.getLastSeenAt();
        if (since == null || since.isAfter(now.minus(OFFLINE_AFTER)) || since.isBefore(now.minus(OFFLINE_LOOKBACK))) return;
        String what;
        Map<Role, String> links;
        if (d.getMachineId() != null) {
            Optional<Machine> m = machines.findById(d.getMachineId());
            if (!m.isPresent() || m.get().getAdminStatus() == Machine.AdminStatus.RETIRED) return;
            what = "Máy " + m.get().getCode();
            links = NotificationService.machineLinks(m.get().getCode());
        } else if (d.getLockerId() != null) {
            Optional<Locker> l = lockers.findById(d.getLockerId());
            if (!l.isPresent()) return;
            what = "Tủ " + l.get().getCode();
            links = new EnumMap<>(Role.class);
            links.put(Role.OWNER, "/owner/iot");
            links.put(Role.STAFF, "/operations/machines");
        } else {
            return;
        }
        notifications.notifyRoles(links, Notification.Type.BOARD_OFFLINE, what + " mất kết nối",
                "Bo mạch " + d.getId() + " không gửi tin từ " + TIME.format(since)
                        + ". Kiểm tra nguồn điện và mạng của bo.",
                NotificationService.HIGH, "board-offline:" + d.getId() + ":" + since.getEpochSecond());
    }

    /** (6) 7:15 mỗi sáng: máy chạm ngưỡng bảo trì thì chủ cửa hàng được báo, mỗi máy một lần mỗi tuần (ISO). */
    @Scheduled(cron = "0 15 7 * * *", zone = "Asia/Ho_Chi_Minh")
    public void maintenanceDue() {
        ZonedDateTime today = clock.instant().atZone(ZONE);
        String week = today.get(IsoFields.WEEK_BASED_YEAR) + "-W"
                + String.format("%02d", today.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR));
        for (InsightRules.MaintenanceSuggestion m : insights.insights().getMaintenance()) {
            if (!m.isDue()) continue;
            try {
                notifications.notifyRole(Set.of(Role.OWNER), Notification.Type.MAINTENANCE_DUE,
                        "Máy " + m.getCode() + " tới hạn bảo trì", m.getReason() + ".",
                        "/owner/reports?tab=insights", NotificationService.MEDIUM,
                        "maintenance-due:" + m.getMachineId() + ":" + week);
            } catch (RuntimeException e) {
                log.warn("Cannot announce maintenance of {}: {}", m.getCode(), e.getMessage());
            }
        }
    }
}
