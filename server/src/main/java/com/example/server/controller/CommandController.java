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
        String logPayload = saved.getPayload();
        if ("KEY_EVENT".equalsIgnoreCase(saved.getAction()) || "KEYBOARD_INPUT".equalsIgnoreCase(saved.getAction())) {
            logPayload = "[PROTECTED KEYBOARD INPUT]";
        }
        System.out.println("[SERVER DB] Saved Command for device=" + saved.getTargetDeviceId() + " action=" + saved.getAction() + " payload=" + logPayload);
        return ResponseEntity.ok(saved);
    }

    private boolean isDeviceMatch(String reqDevId, String targetDevId) {
        if (reqDevId == null || reqDevId.trim().isEmpty() || "ALL".equalsIgnoreCase(reqDevId.trim())) return true;
        if (targetDevId == null || targetDevId.trim().isEmpty() || "ALL".equalsIgnoreCase(targetDevId.trim())) return true;

        String normReq = reqDevId.replace("+", " ").replace("_", " ").replaceAll("\\s+", " ").trim().toLowerCase();
        String normTarget = targetDevId.replace("+", " ").replace("_", " ").replaceAll("\\s+", " ").trim().toLowerCase();

        if (normReq.equals(normTarget)) return true;
        return normReq.contains(normTarget) || normTarget.contains(normReq);
    }

    @GetMapping
    public ResponseEntity<List<DeviceCommand>> getPendingCommands(@RequestParam(required = false) String deviceId) {
        List<DeviceCommand> pending = commandRepository.findByStatusIgnoreCase("PENDING").stream()
                .filter(c -> isDeviceMatch(deviceId, c.getTargetDeviceId()))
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
