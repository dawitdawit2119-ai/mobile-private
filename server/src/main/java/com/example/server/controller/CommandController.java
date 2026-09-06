package com.example.server.controller;

import com.example.server.model.DeviceCommand;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/commands")
@CrossOrigin(origins = "*")
public class CommandController {

    private final List<DeviceCommand> commandQueue = new CopyOnWriteArrayList<>();

    @PostMapping
    public ResponseEntity<DeviceCommand> queueCommand(@RequestBody DeviceCommand command) {
        if (command.getCommandId() == null || command.getCommandId().isEmpty()) {
            command.setCommandId(UUID.randomUUID().toString());
        }
        if (command.getStatus() == null || command.getStatus().isEmpty()) {
            command.setStatus("PENDING");
        }
        if (command.getTimestamp() == 0) {
            command.setTimestamp(System.currentTimeMillis());
        }
        commandQueue.add(command);
        System.out.println("[SERVER] Queued Command for device=" + command.getTargetDeviceId() + " action=" + command.getAction());
        return ResponseEntity.ok(command);
    }

    @GetMapping
    public ResponseEntity<List<DeviceCommand>> getPendingCommands(@RequestParam(required = false) String deviceId) {
        List<DeviceCommand> pending = commandQueue.stream()
                .filter(c -> "PENDING".equalsIgnoreCase(c.getStatus()))
                .filter(c -> deviceId == null || deviceId.isEmpty() || "ALL".equalsIgnoreCase(c.getTargetDeviceId()) || deviceId.equalsIgnoreCase(c.getTargetDeviceId()))
                .collect(Collectors.toList());
        return ResponseEntity.ok(pending);
    }

    @PostMapping("/{commandId}/ack")
    public ResponseEntity<DeviceCommand> acknowledgeCommand(@PathVariable String commandId) {
        for (DeviceCommand cmd : commandQueue) {
            if (cmd.getCommandId().equals(commandId)) {
                cmd.setStatus("EXECUTED");
                return ResponseEntity.ok(cmd);
            }
        }
        return ResponseEntity.notFound().build();
    }

    @GetMapping("/all")
    public ResponseEntity<List<DeviceCommand>> getAllCommands() {
        return ResponseEntity.ok(new ArrayList<>(commandQueue));
    }
}
