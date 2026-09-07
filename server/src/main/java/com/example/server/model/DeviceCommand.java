package com.example.server.model;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Column;

@Entity
public class DeviceCommand {
    @Id
    private String commandId;
    private String targetDeviceId;
    private String action;

    @Column(length = 4000)
    private String payload;

    private String status; // PENDING, EXECUTED
    private long timestamp;

    public DeviceCommand() {}

    public DeviceCommand(String commandId, String targetDeviceId, String action, String payload, String status, long timestamp) {
        this.commandId = commandId;
        this.targetDeviceId = targetDeviceId;
        this.action = action;
        this.payload = payload;
        this.status = status;
        this.timestamp = timestamp;
    }

    public String getCommandId() { return commandId; }
    public void setCommandId(String commandId) { this.commandId = commandId; }

    public String getTargetDeviceId() { return targetDeviceId; }
    public void setTargetDeviceId(String targetDeviceId) { this.targetDeviceId = targetDeviceId; }

    public String getAction() { return action; }
    public void setAction(String action) { this.action = action; }

    public String getPayload() { return payload; }
    public void setPayload(String payload) { this.payload = payload; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public long getTimestamp() { return timestamp; }
    public void setTimestamp(long timestamp) { this.timestamp = timestamp; }
}
