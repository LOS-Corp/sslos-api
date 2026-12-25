package com.laundry.device;

import org.springframework.data.domain.Limit;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface DeviceCommandRepository extends JpaRepository<DeviceCommand, UUID> {

    Page<DeviceCommand> findByDeviceIdOrderByCreatedAtDesc(String deviceId, Pageable pageable);

    java.util.Optional<DeviceCommand> findFirstByOrderLegIdAndCommandTypeAndStatusNotOrderByCreatedAtDesc(UUID orderLegId, String commandType,
                                                                                                  DeviceCommand.Status status);

    boolean existsByOrderLegIdAndCommandTypeAndStatusNotAndCreatedAtAfter(UUID orderLegId, String commandType,
                                                                         DeviceCommand.Status status, Instant after);

    java.util.Optional<DeviceCommand> findFirstByDeviceIdAndCommandTypeAndSourceAndStatusNotAndCreatedAtAfterOrderByCreatedAtDesc(
            String deviceId, String commandType, DeviceCommand.Source source, DeviceCommand.Status status, Instant after);

    /** Lệnh STOP nhân viên gửi tới bo sau {@code after}, mới nhất trước: kể cả lệnh bo từ chối, trừ lệnh không gửi được. */
    @Query("select c from DeviceCommand c where c.deviceId = :deviceId and c.commandType = 'STOP'\n"
            + "  and c.source = com.laundry.device.DeviceCommand.Source.STAFF\n"
            + "  and (c.status <> com.laundry.device.DeviceCommand.Status.FAILED or c.ackedAt is not null)\n"
            + "  and c.createdAt > :after order by c.createdAt desc\n")
    List<DeviceCommand> staffStops(String deviceId, Instant after, Limit limit);

    /** Bo đã trả lời từ chối (khác với lệnh không gửi được vì mất kết nối). */
    boolean existsByOrderLegIdAndCommandTypeAndAckedAtAfter(UUID orderLegId, String commandType, Instant after);

    @Modifying
    @Query("delete from DeviceCommand c where c.deviceId = :deviceId")
    int deleteByDevice(String deviceId);

    List<DeviceCommand> findByCommandTypeAndStatusAndSentAtBefore(String commandType, DeviceCommand.Status status, Instant before);

    /** Một lệnh hết giờ chờ; 0 khi ack vừa kịp tới. */
    @Modifying
    @Query("update DeviceCommand c set c.status = com.laundry.device.DeviceCommand.Status.TIMEOUT\n"
            + "where c.id = :id and c.status = com.laundry.device.DeviceCommand.Status.SENT\n")
    int timeout(UUID id);

    /** Mọi lệnh hết giờ chờ, trừ STOP ({@link #timeout} từng lệnh để còn báo nhân viên). */
    @Modifying
    @Query("update DeviceCommand c set c.status = com.laundry.device.DeviceCommand.Status.TIMEOUT\n"
            + "where c.status = com.laundry.device.DeviceCommand.Status.SENT and c.sentAt < :before and c.commandType <> 'STOP'\n")
    int timeoutOlderThan(Instant before);
}
