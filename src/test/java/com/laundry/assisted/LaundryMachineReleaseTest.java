package com.laundry.assisted;

import com.laundry.device.DeviceCommandService;
import com.laundry.device.DeviceEvents;
import com.laundry.device.DeviceRepository;
import com.laundry.device.link.MqttProperties;
import com.laundry.machine.MachineRepository;
import com.laundry.machine.MachineReservationRepository;
import com.laundry.order.BookingSupport;
import com.laundry.order.OrderEventLog;
import com.laundry.order.OrderLegRepository;
import com.laundry.order.OrderRepository;
import com.laundry.realtime.RealtimePublisher;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** L3-03: mẻ sấy đã chạy thì máy giặt của đơn giặt hộ được nhả ngay, không giữ thêm 10 phút. */
class LaundryMachineReleaseTest {

    private final LaundryMachineRunRepository runs = mock(LaundryMachineRunRepository.class);
    private final BookingSupport support = mock(BookingSupport.class);
    private final UUID orderId = UUID.randomUUID();
    private final List<LaundryMachineRun> all = new ArrayList<>();
    private final LaundryMachineService service = new LaundryMachineService(runs, mock(LaundryJobRepository.class),
            mock(LaundryService.class), mock(OrderRepository.class), mock(MachineRepository.class),
            mock(MachineReservationRepository.class), support, mock(DeviceCommandService.class), mock(OrderEventLog.class),
            mock(RealtimePublisher.class), mock(MqttProperties.class), mock(DeviceRepository.class), JsonMapper.builder().build(),
            Clock.fixed(Instant.parse("2026-12-24T02:00:00Z"), ZoneOffset.UTC), mock(OrderLegRepository.class),
            mock(com.laundry.issue.IssueReportRepository.class));

    private LaundryMachineRun run(LaundryJob.Step step, LaundryMachineRun.Status status) {
        LaundryMachineRun r = new LaundryMachineRun();
        r.setOrderId(orderId);
        r.setStep(step);
        r.setStatus(status);
        r.setMachineId(UUID.randomUUID());
        r.setReservationId(UUID.randomUUID());
        r.setAuthorizationId(UUID.randomUUID());
        r.setCycleMinutes(40);
        all.add(r);
        when(runs.findByAuthorizationId(r.getAuthorizationId())).thenReturn(Optional.of(r));
        when(runs.lock(r.getId())).thenReturn(Optional.of(r));
        when(runs.findByOrderIdOrderByCreatedAt(orderId)).thenReturn(all);
        return r;
    }

    private void started(LaundryMachineRun r) {
        service.onAuth(new DeviceEvents.Auth("ESP-1", r.getMachineId(), null, "STARTED", JsonMapper.builder().build()
                .readTree("{\"authorizationId\":\"" + r.getAuthorizationId() + "\"}")));
    }

    @Test
    void startingTheDryerFreesTheWasher() {
        LaundryMachineRun wash = run(LaundryJob.Step.WASHING, LaundryMachineRun.Status.DONE);
        started(run(LaundryJob.Step.DRYING, LaundryMachineRun.Status.AUTHORIZED));
        verify(support).releaseReservation(wash.getReservationId());
    }

    /** Giặt hai máy mà mới sấy một mẻ: chưa biết máy nào đã trống nên giữ nguyên. */
    @Test
    void twoWashersAreFreedOnlyWhenAsManyDryersRan() {
        LaundryMachineRun a = run(LaundryJob.Step.WASHING, LaundryMachineRun.Status.DONE);
        LaundryMachineRun b = run(LaundryJob.Step.WASHING, LaundryMachineRun.Status.DONE);
        started(run(LaundryJob.Step.DRYING, LaundryMachineRun.Status.AUTHORIZED));
        verify(support, never()).releaseReservation(any());
        started(run(LaundryJob.Step.DRYING, LaundryMachineRun.Status.AUTHORIZED));
        verify(support).releaseReservation(a.getReservationId());
        verify(support).releaseReservation(b.getReservationId());
    }
}
