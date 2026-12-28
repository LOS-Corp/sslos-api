package com.laundry.order;

import com.laundry.audit.AuditService;
import com.laundry.device.Device;
import com.laundry.device.DeviceCommandRepository;
import com.laundry.device.DeviceCommandService;
import com.laundry.device.DeviceRepository;
import com.laundry.device.link.DeviceLinkHub;
import com.laundry.locker.LockerRepository;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.store.StoreCalendar;
import com.laundry.store.StoreService;
import com.laundry.store.StoreSettings;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * UAT A1: máy mất kết nối không nhận đặt trước trên web (trước đây chỉ kiosk kiểm). Bo vừa rớt trong 2 phút vẫn tính là
 * còn kết nối; máy chưa gắn bo coi như mất kết nối.
 */
class AdvanceOfflineMachineTest {

    static final Instant NOW = Instant.parse("2026-12-10T03:00:00Z");
    final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    final DeviceRepository deviceRepo = mock(DeviceRepository.class);
    final DeviceLinkHub hub = mock(DeviceLinkHub.class);
    final DeviceCommandService devices = new DeviceCommandService(mock(DeviceCommandRepository.class), deviceRepo,
            mock(MachineRepository.class), mock(LockerRepository.class), hub, mock(AuditService.class),
            mock(ObjectMapper.class), clock);

    final Machine online = washer("W-2");
    final Machine offline = washer("W-001");
    final Machine blip = washer("W-3");
    final Machine noBoard = washer("W-4");

    static Machine washer(String code) {
        Machine m = new Machine();
        m.setCode(code);
        m.setMachineType(Machine.Type.WASHER);
        m.setDeploymentStatus(Machine.DeploymentStatus.ACTIVE);
        m.setPriceVnd(30_000L);
        m.setCapacityKg(new BigDecimal("8"));
        m.setCycleMinutes(30);
        return m;
    }

    static Device board(String id, Machine m, Instant lastSeen) {
        Device d = new Device();
        d.setId(id);
        d.setMachineId(m.getId());
        d.setLinkState(Device.LinkState.BOUND);
        d.setLastSeenAt(lastSeen);
        return d;
    }

    AdvanceOfflineMachineTest() {
        when(deviceRepo.listAll()).thenReturn(List.of(
                board("ESP-ON", online, NOW.minusSeconds(5)),
                board("ESP-OFF", offline, NOW.minus(Duration.ofHours(9))),
                board("ESP-BLIP", blip, NOW.minusSeconds(60))));
        when(hub.isConnected("ESP-ON")).thenReturn(true);
    }

    @Test
    void offlineMachinesUsesTwoMinuteGraceAndCountsMachinesWithoutBoard() {
        Set<UUID> out = devices.offlineMachines(
                List.of(online.getId(), offline.getId(), blip.getId(), noBoard.getId()), OrderJobs.OFFLINE_GRACE);
        assertThat(out).containsExactlyInAnyOrder(offline.getId(), noBoard.getId());
    }

    /** UAT G3: vừa rớt thì chờ; backend vừa nối lại broker thì chưa kết luận bo nào mất kết nối. */
    @Test
    void linkWaitsForShortDropsAndForBoardsToComeBackAfterARestart() {
        when(deviceRepo.findByMachineId(online.getId())).thenReturn(java.util.Optional.of(board("ESP-ON", online, NOW)));
        when(deviceRepo.findByMachineId(offline.getId()))
                .thenReturn(java.util.Optional.of(board("ESP-OFF", offline, NOW.minus(Duration.ofHours(9)))));
        when(deviceRepo.findByMachineId(blip.getId()))
                .thenReturn(java.util.Optional.of(board("ESP-BLIP", blip, NOW.minusSeconds(60))));
        assertThat(devices.link(online.getId())).isEqualTo(DeviceCommandService.Link.ONLINE);
        assertThat(devices.link(blip.getId())).isEqualTo(DeviceCommandService.Link.RECONNECTING);
        assertThat(devices.link(offline.getId())).isEqualTo(DeviceCommandService.Link.LOST);
        assertThat(devices.link(noBoard.getId())).isEqualTo(DeviceCommandService.Link.LOST);
        when(hub.settling(DeviceCommandService.RECONNECT_GRACE)).thenReturn(true);
        assertThat(devices.link(offline.getId())).isEqualTo(DeviceCommandService.Link.RECONNECTING);
        assertThat(devices.link(noBoard.getId())).isEqualTo(DeviceCommandService.Link.LOST);
    }

    /** Lô 10 (F9): đọc nhiều máy một lần, kết quả từng máy như {@code link}. */
    @Test
    void linksOfManyMachinesAreReadOnce() {
        List<UUID> ids = List.of(online.getId(), offline.getId(), blip.getId(), noBoard.getId());
        when(deviceRepo.findByMachineIdIn(ids)).thenReturn(List.of(board("ESP-ON", online, NOW),
                board("ESP-OFF", offline, NOW.minus(Duration.ofHours(9))), board("ESP-BLIP", blip, NOW.minusSeconds(60))));
        assertThat(devices.links(ids)).isEqualTo(java.util.Map.of(online.getId(), DeviceCommandService.Link.ONLINE,
                offline.getId(), DeviceCommandService.Link.LOST, blip.getId(), DeviceCommandService.Link.RECONNECTING,
                noBoard.getId(), DeviceCommandService.Link.LOST));
        org.mockito.Mockito.verify(deviceRepo, org.mockito.Mockito.never()).findByMachineId(any());
    }

    AvailabilityService availability() {
        MachineRepository machines = mock(MachineRepository.class);
        when(machines.listInService()).thenReturn(List.of(online, offline));
        StoreSettings settings = new StoreSettings();
        settings.setMaxAdvanceBookingHours(72);
        settings.setAdvanceQuotaPercent(100);
        StoreService store = mock(StoreService.class);
        when(store.settings()).thenReturn(settings);
        StoreCalendar cal = mock(StoreCalendar.class);
        when(cal.fitsOpen(any(), any())).thenReturn(true);
        when(store.calendar()).thenReturn(cal);
        ScheduleSnapshot snap = mock(ScheduleSnapshot.class);
        when(snap.free(any(), any(), any(), any())).thenReturn(true);
        when(snap.advanceBusyMachines(anyCollection(), any(), any(), any())).thenReturn(0);
        BookingSupport support = mock(BookingSupport.class);
        when(support.snapshot(anyCollection(), any(), any())).thenReturn(snap);
        return new AvailabilityService(machines, store, support, devices, clock, com.laundry.machine.TestPricing.flat());
    }

    @Test
    void advanceBookingMarksOfflineMachineUnavailableAndRefusesHold() {
        AvailabilityService availability = availability();
        AvailabilityService.AdvanceResult r = availability.advance(Order.Service.WASH, NOW.plus(Duration.ofHours(3)), null, null);

        AvailabilityService.Option on = r.getWashers().stream().filter(o -> o.getCode().equals("W-2")).findFirst().get();
        AvailabilityService.Option off = r.getWashers().stream().filter(o -> o.getCode().equals("W-001")).findFirst().get();
        assertThat(on.isAvailable()).isTrue();
        assertThat(off.isAvailable()).isFalse();
        assertThat(off.getReason()).isEqualTo("Máy đang mất kết nối");
        assertThatThrownBy(() -> availability.requireBookable(off)).hasMessageContaining("Máy đang mất kết nối");
    }
}
