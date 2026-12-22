package com.laundry.order;

import com.laundry.assisted.LockerAllocator;
import com.laundry.assisted.LockerAssignment;
import com.laundry.assisted.LockerAssignmentRepository;
import com.laundry.device.DeviceCommand;
import com.laundry.device.DeviceCommandService;
import com.laundry.device.DeviceEvents;
import com.laundry.locker.LockerCompartmentRepository;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** KT-24: ngăn giữ đồ bỏ quên chỉ nhận tin đóng cửa từ đúng bo đã nhận lệnh mở. */
class FoundItemLockerBoardTest {
    private static final Instant NOW = Instant.parse("2026-12-22T03:00:00Z");

    @Test
    void onlyTheBoardThatGotTheCommandCounts() {
        LockerAssignmentRepository assignments = mock(LockerAssignmentRepository.class);
        DeviceCommandService devices = mock(DeviceCommandService.class);
        FoundItemRepository items = mock(FoundItemRepository.class);
        OrderEventLog events = mock(OrderEventLog.class);
        JsonMapper json = JsonMapper.builder().build();
        FoundItemLocker locker = new FoundItemLocker(mock(LockerAllocator.class), assignments, mock(LockerCompartmentRepository.class),
                items, mock(OrderLegRepository.class), devices, events, json, Clock.fixed(NOW, ZoneOffset.UTC));
        LockerAssignment a = new LockerAssignment();
        a.setOrderId(UUID.randomUUID());
        a.setPurpose(LockerAssignment.Purpose.FOUND_ITEM);
        DeviceCommand cmd = new DeviceCommand();
        cmd.setDeviceId("ESP-TU");
        cmd.setLockerAssignmentId(a.getId());
        cmd.setPayload("{}");
        when(devices.find(cmd.getId())).thenReturn(cmd);
        when(items.lockByAssignment(a.getId())).thenReturn(Optional.empty());
        when(assignments.lock(a.getId())).thenReturn(Optional.of(a));
        String body = "{\"accessId\":\"" + cmd.getId() + "\",\"opened\":true}";

        locker.onLockerAuth(new DeviceEvents.Auth("ESP-GIA", null, UUID.randomUUID(), "COMPARTMENT_CLOSED", json.readTree(body)));
        assertThat(a.getLastClosedAt()).isNull();
        verify(events).device(eq(a.getOrderId()), eq("LOCKER_AUTH_DEVICE_MISMATCH"), eq("ESP-GIA"), any());

        locker.onLockerAuth(new DeviceEvents.Auth("ESP-TU", null, UUID.randomUUID(), "COMPARTMENT_CLOSED", json.readTree(body)));
        assertThat(a.getLastClosedAt()).isEqualTo(NOW);
    }
}
