package com.laundry.assisted;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/** Mốc thời gian của đơn giặt hộ: quá hạn gửi đồ, phí lưu tủ. Mỗi đơn một transaction. */
@Component
@ConditionalOnProperty(prefix = "app.jobs", name = "enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class LaundryJobs {

    private final LaundryJobRepository jobs;
    private final LaundryService laundry;
    private final LaundryMachineRunRepository machineRuns;
    private final LaundryMachineService machines;
    private final Clock clock;

    @Scheduled(fixedDelay = 60_000, initialDelay = 30_000)
    public void tick() {
        Instant now = clock.instant();
        each("drop-off", jobs.dropOffOverdue(now), new Consumer<UUID>() {
            @Override
            public void accept(UUID orderId) {
                laundry.dropOffExpired(orderId);
            }
        });
        each("storage", jobs.storageCharged(now), new Consumer<UUID>() {
            @Override
            public void accept(UUID orderId) {
                laundry.chargeStorage(orderId);
            }
        });
        each("machine-start", machineRuns.authorizationExpired(now), new Consumer<UUID>() {
            @Override
            public void accept(UUID runId) {
                machines.expireAuthorization(runId);
            }
        });
    }

    private static void each(String job, List<UUID> ids, Consumer<UUID> action) {
        for (UUID id : ids) {
            try {
                action.accept(id);
            } catch (RuntimeException e) {
                log.warn("[JOB laundry {}] {} failed: {}", job, id, e.getMessage());
            }
        }
    }
}
