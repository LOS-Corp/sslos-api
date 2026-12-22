package com.laundry.device;

import com.laundry.audit.AuditService;
import com.laundry.device.link.DeviceLinkHub;
import com.laundry.locker.LockerRepository;
import com.laundry.machine.MachineRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** SC-26: lệnh STOP quá 60 giây không có ack được xử lý như bo từ chối dừng. */
class LostStopTest {
    private static final Instant NOW = Instant.parse("2026-12-22T03:00:00Z");

    private final DeviceCommandRepository commands = mock(DeviceCommandRepository.class);
    private final DeviceRepository devices = mock(DeviceRepository.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final DeviceCommandService service = new DeviceCommandService(commands, devices, mock(MachineRepository.class),
            mock(LockerRepository.class), mock(DeviceLinkHub.class), mock(AuditService.class), JsonMapper.builder().build(),
            Clock.fixed(NOW, ZoneOffset.UTC));
    private final DeviceHousekeepingJob job = new DeviceHousekeepingJob(service, mock(DeviceMessageLog.class),
            mock(MachineDeploymentService.class), events);
    private final DeviceCommand stop = stop("ESP-1");
    private final Device board = new Device();

    private static DeviceCommand stop(String deviceId) {
        DeviceCommand c = new DeviceCommand();
        c.setDeviceId(deviceId);
        c.setCommandType("STOP");
        return c;
    }

    private static DeviceEvents.CommandAck refused(DeviceCommand c) {
        return new DeviceEvents.CommandAck(c.getDeviceId(), c.getId(), "STOP", false, "Không nhận được xác nhận sau 60 giây");
    }

    @BeforeEach
    void setUp() {
        when(commands.findByCommandTypeAndStatusAndSentAtBefore("STOP", DeviceCommand.Status.SENT, NOW.minusSeconds(60)))
                .thenReturn(List.of(stop));
        when(commands.timeout(any())).thenReturn(1);
        when(devices.findById("ESP-1")).thenReturn(Optional.of(board));
    }

    @Test
    void aLostStopIsHandledLikeARefusal() {
        board.setLastStatus("{\"running\":true}");
        job.timeoutCommands();
        verify(events).publishEvent(refused(stop));
        verify(commands).timeoutOlderThan(NOW.minusSeconds(60));
    }

    /** Máy đã báo đứng: chỉ mất tin ack, không mở lại lượt. */
    @Test
    void aMachineThatReportedStoppedIsLeftAlone() {
        board.setLastStatus("{\"running\":false,\"phase\":\"AVAILABLE\"}");
        job.timeoutCommands();
        verify(events, never()).publishEvent(any(Object.class));
    }

    @Test
    void anAckArrivingJustInTimeWins() {
        when(commands.timeout(stop.getId())).thenReturn(0);
        job.timeoutCommands();
        verify(events, never()).publishEvent(any(Object.class));
    }

    @Test
    void oneFailingListenerDoesNotHideTheNextStop() {
        DeviceCommand second = stop("ESP-2");
        when(devices.findById("ESP-2")).thenReturn(Optional.empty());
        when(commands.findByCommandTypeAndStatusAndSentAtBefore(any(), any(), any())).thenReturn(List.of(stop, second));
        doThrow(new IllegalStateException("khóa")).when(events).publishEvent(refused(stop));
        job.timeoutCommands();
        verify(events).publishEvent(refused(second));
    }
}
