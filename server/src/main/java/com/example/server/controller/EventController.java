package com.example.server.controller;

import com.example.server.model.DeviceEvent;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.List;

import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/events")
@CrossOrigin(origins = "*")
public class EventController {

    private final List<DeviceEvent> events = new CopyOnWriteArrayList<>();

    @PostMapping
    public ResponseEntity<DeviceEvent> createEvent(@RequestBody DeviceEvent event) {
        if (event.getId() == null || event.getId().isEmpty()) {
            event.setId(UUID.randomUUID().toString());
        }
        if (event.getTimestamp() == 0) {
            event.setTimestamp(System.currentTimeMillis());
        }
        events.add(event);
        System.out.println("[SERVER] Received Event: device=" + event.getDeviceId() + " text=" + event.getText());
        return ResponseEntity.ok(event);
    }

    @GetMapping
    public ResponseEntity<List<DeviceEvent>> getAllEvents() {
        return ResponseEntity.ok(new ArrayList<>(events));
    }

    @GetMapping("/devices")
    public ResponseEntity<List<String>> getRegisteredDevices() {
        List<String> devices = events.stream()
                .map(DeviceEvent::getDeviceId)
                .filter(d -> d != null && !d.isEmpty())
                .distinct()
                .collect(Collectors.toList());
        return ResponseEntity.ok(devices);
    }

    @GetMapping("/{deviceId}")
    public ResponseEntity<List<DeviceEvent>> getEventsByDevice(@PathVariable String deviceId) {
        List<DeviceEvent> filtered = events.stream()
                .filter(e -> deviceId.equalsIgnoreCase(e.getDeviceId()))
                .collect(Collectors.toList());
        return ResponseEntity.ok(filtered);
    }
}

