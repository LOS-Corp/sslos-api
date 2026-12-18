package com.laundry.device;

import com.laundry.locker.LockerCompartment;
import com.laundry.locker.LockerCompartmentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Tin của bo đã gắn máy/tủ: lưu trạng thái, ghi nhật ký, rồi phát {@link DeviceEvents} cho module nghiệp vụ.
 * Chạy trên luồng mqtt-link, mỗi tin một transaction.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DeviceInbound {

    private static final List<String> STATE_FIELDS = List.of("status", "phase", "error", "runId");

    private final DeviceRepository devices;
    private final DeviceCommandRepository commands;
    private final LockerCompartmentRepository compartments;
    private final DeviceMessageLog messageLog;
    private final ApplicationEventPublisher events;
    private final ObjectMapper mapper;
    private final Clock clock;

    @Transactional
    public void route(String deviceId, String channel, String payload) {
        Optional<Device> found = devices.findById(deviceId);
        if (!found.isPresent() || found.get().getLinkState() != Device.LinkState.BOUND) {
            return;
        }
        Device d = found.get();
        JsonNode body;
        try {
            body = mapper.readTree(payload);
        } catch (JacksonException e) {
            return;
        }
        UUID machineId = d.getMachineId();
        UUID lockerId = d.getLockerId();
        Instant now = clock.instant();
        switch (channel) {
            case "status":
            case "telemetry":
            case "heartbeat": {
                String previous = d.getLastStatus();
                devices.saveStatus(deviceId, payload, now);
                // Bo gửi lại status mỗi 0,5-2 giây dù không có gì mới: chỉ ghi nhật ký khi trạng thái đổi.
                if ("status".equals(channel) && stateChanged(previous, body)) {
                    messageLog.record(deviceId, channel, text(body, "status"), payload);
                }
                if (lockerId != null) {
                    updateCompartments(lockerId, body, now);
                }
                events.publishEvent(new DeviceEvents.Snapshot(deviceId, machineId, lockerId, channel, body));
                break;
            }
            case "event": {
                String rawType = text(body, "type") != null ? text(body, "type") : text(body, "event");
                String type = upper(rawType);
                messageLog.record(deviceId, channel, type, payload);
                events.publishEvent(new DeviceEvents.Event(deviceId, machineId, lockerId, type, body));
                break;
            }
            case "auth": {
                String type = upper(text(body, "type"));
                messageLog.record(deviceId, channel, type, payload);
                events.publishEvent(new DeviceEvents.Auth(deviceId, machineId, lockerId, type, body));
                break;
            }
            case "command/ack": {
                messageLog.record(deviceId, channel, upper(text(body, "command")), payload);
                onAck(deviceId, body, payload, now);
                break;
            }
            default:
                log.debug("[DEVICE] {} channel {} ignored", deviceId, channel);
                break;
        }
    }

    /** Khác bản trạng thái trước ở trạng thái, bước đang chạy, lỗi hoặc lượt chạy (bỏ qua số giây còn lại, uptime...). */
    private boolean stateChanged(String previous, JsonNode body) {
        if (previous == null) return true;
        JsonNode before;
        try {
            before = mapper.readTree(previous);
        } catch (JacksonException e) {
            return true;
        }
        for (String field : STATE_FIELDS) {
            if (!Objects.equals(text(before, field), text(body, field))) return true;
        }
        return false;
    }

    private void onAck(String deviceId, JsonNode body, String payload, Instant now) {
        UUID id = uuid(text(body, "commandId"));
        boolean success = body.path("success").asBoolean(false);
        String reason = text(body, "reason");
        if (id != null) {
            Optional<DeviceCommand> found = commands.findById(id);
            if (found.isPresent()) {
                DeviceCommand c = found.get();
                if (c.getDeviceId().equals(deviceId)) {
                    c.setStatus(success ? DeviceCommand.Status.ACKED : DeviceCommand.Status.FAILED);
                    c.setAckedAt(now);
                    c.setResult(payload);
                }
            }
        }
        events.publishEvent(new DeviceEvents.CommandAck(deviceId, id, upper(text(body, "command")), success, reason));
    }

    private void updateCompartments(UUID lockerId, JsonNode body, Instant now) {
        JsonNode list = body.path("compartments");
        if (!list.isArray()) {
            return;
        }
        for (JsonNode c : list) {
            int no = c.path("no").asInt(0);
            if (no < 1) {
                continue;
            }
            Optional<LockerCompartment> found = compartments.findByLockerIdAndCompartmentNo(lockerId, no);
            if (found.isPresent()) {
                LockerCompartment comp = found.get();
                comp.setDoorClosed(c.path("doorClosed").asBoolean(true));
                comp.setUnlocked(c.path("unlocked").asBoolean(false));
                comp.setStateUpdatedAt(now);
                // Chỉ tính khi bo thật sự gửi doorClosed = true (thiếu trường thì giá trị trên là mặc định, không phải công tắc báo).
                if (c.path("doorClosed").isBoolean() && c.path("doorClosed").asBoolean() && comp.getDoorSeenClosedAt() == null) {
                    comp.setDoorSeenClosedAt(now);
                }
            }
        }
    }

    static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null || v.isNull() ? null : v.asString();
    }

    static String upper(String s) {
        return s == null ? "" : s.trim().toUpperCase(Locale.ROOT);
    }

    static UUID uuid(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return UUID.fromString(s.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
