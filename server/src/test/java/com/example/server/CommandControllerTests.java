package com.example.server;

import com.example.server.controller.CommandController;
import com.example.server.model.DeviceCommand;
import com.example.server.repository.DeviceCommandRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.ResponseEntity;

import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class CommandControllerTests {

    private DeviceCommandRepository repository;
    private CommandController controller;

    @BeforeEach
    void setUp() {
        repository = Mockito.mock(DeviceCommandRepository.class);
        controller = new CommandController(repository);
    }

    @Test
    void testQueueKeyboardEventCommand() {
        DeviceCommand cmd = new DeviceCommand();
        cmd.setTargetDeviceId("Pixel_6_Pro");
        cmd.setAction("KEY_EVENT");
        cmd.setPayload("CHAR:a");

        when(repository.save(any(DeviceCommand.class))).thenAnswer(invocation -> invocation.getArgument(0));

        ResponseEntity<DeviceCommand> response = controller.queueCommand(cmd);
        assertNotNull(response.getBody());
        assertEquals("PENDING", response.getBody().getStatus());
        assertEquals("Pixel_6_Pro", response.getBody().getTargetDeviceId());
        assertEquals("KEY_EVENT", response.getBody().getAction());
        assertEquals("CHAR:a", response.getBody().getPayload());
        assertNotNull(response.getBody().getCommandId());
    }

    @Test
    void testGetPendingCommandsForDevice() {
        DeviceCommand cmd = new DeviceCommand("cmd1", "Pixel_6_Pro", "KEY_EVENT", "KEY:BACKSPACE", "PENDING", System.currentTimeMillis());
        when(repository.findByStatusIgnoreCase("PENDING")).thenReturn(Collections.singletonList(cmd));

        ResponseEntity<List<DeviceCommand>> response = controller.getPendingCommands("Pixel_6_Pro");
        assertNotNull(response.getBody());
        assertEquals(1, response.getBody().size());
        assertEquals("cmd1", response.getBody().get(0).getCommandId());
    }

    @Test
    void testAcknowledgeCommand() {
        DeviceCommand cmd = new DeviceCommand("cmd1", "Pixel_6_Pro", "KEY_EVENT", "CHAR:X", "PENDING", System.currentTimeMillis());
        when(repository.findById("cmd1")).thenReturn(Optional.of(cmd));
        when(repository.save(any(DeviceCommand.class))).thenAnswer(invocation -> invocation.getArgument(0));

        ResponseEntity<DeviceCommand> response = controller.acknowledgeCommand("cmd1");
        assertNotNull(response.getBody());
        assertEquals("EXECUTED", response.getBody().getStatus());
    }
}
