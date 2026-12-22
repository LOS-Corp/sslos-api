package com.laundry.device;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@ConditionalOnProperty(prefix = "app.jobs", name = "enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class DeviceHousekeepingJob {

    static final String NO_ANSWER = "Không nhận được xác nhận sau 60 giây";

    private final DeviceCommandService commands;
    private final DeviceMessageLog messages;
    private final MachineDeploymentService deployment;
    private final ApplicationEventPublisher events;

    @Scheduled(fixedDelay = 30_000)
    public void timeoutCommands() {
        // Sau khi đã ghi TIMEOUT: STOP thất lạc xử lý như bo từ chối dừng (StopRefusedListener), mỗi lệnh một giao dịch riêng.
        for (DeviceCommand c : commands.timeoutStale()) {
            try {
                events.publishEvent(new DeviceEvents.CommandAck(c.getDeviceId(), c.getId(), c.getCommandType(), false, NO_ANSWER));
            } catch (RuntimeException e) {
                log.warn("Cannot handle lost STOP {} of {}: {}", c.getId(), c.getDeviceId(), e.getMessage());
            }
        }
        deployment.timeoutSelfTests();
        deployment.startScheduledMaintenance();
    }

    /** Nhật ký kỹ thuật của bo chỉ giữ 30 ngày. */
    @Scheduled(cron = "0 30 3 * * *", zone = "Asia/Ho_Chi_Minh")
    @Transactional
    public void purgeMessages() {
        messages.purgeOlderThanDays(30);
    }
}
