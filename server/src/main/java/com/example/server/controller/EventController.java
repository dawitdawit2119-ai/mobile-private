package com.example.server.controller;

import com.example.server.model.DeviceEvent;
import com.example.server.repository.DeviceEventRepository;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/events")
@CrossOrigin(origins = "*")
public class EventController {

    private final DeviceEventRepository eventRepository;

    public EventController(DeviceEventRepository eventRepository) {
        this.eventRepository = eventRepository;
    }

    @PostMapping
    public ResponseEntity<DeviceEvent> createEvent(@RequestBody DeviceEvent event) {
        if (event.getId() == null || event.getId().isEmpty()) {
            event.setId(UUID.randomUUID().toString());
        }
        if (event.getTimestamp() == 0) {
            event.setTimestamp(System.currentTimeMillis());
        }
        DeviceEvent saved = eventRepository.save(event);
        System.out.println("[SERVER DB] Saved Event: id=" + saved.getId() + " device=" + saved.getDeviceId() + " text=" + saved.getText());
        return ResponseEntity.ok(saved);
    }

    @GetMapping
    public ResponseEntity<List<DeviceEvent>> getAllEvents() {
        return ResponseEntity.ok(eventRepository.findAll());
    }

    @GetMapping("/devices")
    public ResponseEntity<List<String>> getRegisteredDevices() {
        return ResponseEntity.ok(eventRepository.findDistinctDeviceIds());
    }

    @GetMapping("/{deviceId}")
    public ResponseEntity<List<DeviceEvent>> getEventsByDevice(@PathVariable String deviceId) {
        return ResponseEntity.ok(eventRepository.findByDeviceIdIgnoreCase(deviceId));
    }
}
