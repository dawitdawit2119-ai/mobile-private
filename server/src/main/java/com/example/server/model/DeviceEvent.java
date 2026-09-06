package com.example.server.model;

public class DeviceEvent {
    private String id;
    private String deviceId;
    private String eventType;
    private String text;
    private long timestamp;

    public DeviceEvent() {}

    public DeviceEvent(String id, String deviceId, String eventType, String text, long timestamp) {
        this.id = id;
        this.deviceId = deviceId;
        this.eventType = eventType;
        this.text = text;
        this.timestamp = timestamp;
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getDeviceId() { return deviceId; }
    public void setDeviceId(String deviceId) { this.deviceId = deviceId; }

    public String getEventType() { return eventType; }
    public void setEventType(String eventType) { this.eventType = eventType; }

    public String getText() { return text; }
    public void setText(String text) { this.text = text; }

    public long getTimestamp() { return timestamp; }
    public void setTimestamp(long timestamp) { this.timestamp = timestamp; }
}
