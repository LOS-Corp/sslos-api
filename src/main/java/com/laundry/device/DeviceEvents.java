package com.laundry.device;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;
import tools.jackson.databind.JsonNode;

import java.util.UUID;

/** Sự kiện từ bo mạch, phát trong JVM cho các module nghiệp vụ (đặt lượt, locker). */
public final class DeviceEvents {

    private DeviceEvents() {
    }

    /** Bo online/offline theo topic presence. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Connectivity {
        private final String deviceId;
        private final UUID machineId;
        private final UUID lockerId;
        private final boolean online;

        public Connectivity(String deviceId, UUID machineId, UUID lockerId, boolean online) {
            this.deviceId = deviceId;
            this.machineId = machineId;
            this.lockerId = lockerId;
            this.online = online;
        }
    }

    /** Kênh auth: AUTH_ACK, START_REQUEST, STARTED, START_REJECTED, START_FAILED, AUTH_EXPIRED, LOAD_WEIGHED;
     *  tủ: COMPARTMENT_CLOSED, OPEN_FAILED. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Auth {
        private final String deviceId;
        private final UUID machineId;
        private final UUID lockerId;
        private final String type;
        private final JsonNode body;

        public Auth(String deviceId, UUID machineId, UUID lockerId, String type, JsonNode body) {
            this.deviceId = deviceId;
            this.machineId = machineId;
            this.lockerId = lockerId;
            this.type = type;
            this.body = body;
        }
    }

    /** Bản trạng thái (status/telemetry/heartbeat): status, phase, running, remainingSeconds, runId... */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Snapshot {
        private final String deviceId;
        private final UUID machineId;
        private final UUID lockerId;
        private final String channel;
        private final JsonNode body;

        public Snapshot(String deviceId, UUID machineId, UUID lockerId, String channel, JsonNode body) {
            this.deviceId = deviceId;
            this.machineId = machineId;
            this.lockerId = lockerId;
            this.channel = channel;
            this.body = body;
        }
    }

    /** Kênh event: STATE_CHANGED, CYCLE_STOPPED, SELF_TEST_RESULT, DOOR_OPENED... */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Event {
        private final String deviceId;
        private final UUID machineId;
        private final UUID lockerId;
        private final String type;
        private final JsonNode body;

        public Event(String deviceId, UUID machineId, UUID lockerId, String type, JsonNode body) {
            this.deviceId = deviceId;
            this.machineId = machineId;
            this.lockerId = lockerId;
            this.type = type;
            this.body = body;
        }
    }

    /** Trả lời lệnh (command/ack). */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class CommandAck {
        private final String deviceId;
        private final UUID commandId;
        private final String command;
        private final boolean success;
        private final String reason;

        public CommandAck(String deviceId, UUID commandId, String command, boolean success, String reason) {
            this.deviceId = deviceId;
            this.commandId = commandId;
            this.command = command;
            this.success = success;
            this.reason = reason;
        }
    }
}
