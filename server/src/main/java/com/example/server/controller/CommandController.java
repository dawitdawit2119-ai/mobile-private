package com.example.server.controller;

import com.example.server.model.DeviceCommand;
import com.example.server.repository.DeviceCommandRepository;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/commands")
@CrossOrigin(origins = "*")
public class CommandController {

    private final DeviceCommandRepository commandRepository;

    public CommandController(DeviceCommandRepository commandRepository) {
        this.commandRepository = commandRepository;
    }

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
        DeviceCommand saved = commandRepository.save(command);
        System.out.println("[SERVER DB] Saved Command for device=" + saved.getTargetDeviceId() + " action=" + saved.getAction());
        return ResponseEntity.ok(saved);
    }

    @GetMapping
    public ResponseEntity<List<DeviceCommand>> getPendingCommands(@RequestParam(required = false) String deviceId) {
        List<DeviceCommand> pending = commandRepository.findByStatusIgnoreCase("PENDING").stream()
                .filter(c -> deviceId == null || deviceId.isEmpty() || "ALL".equalsIgnoreCase(c.getTargetDeviceId()) || deviceId.equalsIgnoreCase(c.getTargetDeviceId()))
                .collect(Collectors.toList());
        return ResponseEntity.ok(pending);
    }

    @PostMapping("/{commandId}/ack")
    public ResponseEntity<DeviceCommand> acknowledgeCommand(@PathVariable String commandId) {
        Optional<DeviceCommand> optionalCmd = commandRepository.findById(commandId);
        if (optionalCmd.isPresent()) {
            DeviceCommand cmd = optionalCmd.get();
            cmd.setStatus("EXECUTED");
            DeviceCommand updated = commandRepository.save(cmd);
            return ResponseEntity.ok(updated);
        }
        return ResponseEntity.notFound().build();
    }

    @GetMapping("/all")
    public ResponseEntity<List<DeviceCommand>> getAllCommands() {
        return ResponseEntity.ok(commandRepository.findAll());
    }
}
