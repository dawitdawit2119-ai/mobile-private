package com.example.server.controller;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@RestController
@RequestMapping("/api/screen")
@CrossOrigin(origins = "*")
public class ScreenController {

    private final Map<String, byte[]> latestFrames = new ConcurrentHashMap<>();
    private final Map<String, Long> lastFrameTimes = new ConcurrentHashMap<>();

    @PostMapping("/frame")
    public ResponseEntity<Void> receiveFrame(
            @RequestParam(value = "deviceId", defaultValue = "DEFAULT_DEVICE") String deviceId,
            @RequestBody byte[] frameData) {
        if (frameData != null && frameData.length > 0) {
            long now = System.currentTimeMillis();
            latestFrames.put(deviceId, frameData);
            lastFrameTimes.put(deviceId, now);
        }
        return ResponseEntity.ok().build();
    }

    @GetMapping(value = "/latest", produces = MediaType.IMAGE_JPEG_VALUE)
    public ResponseEntity<byte[]> getLatestFrame(
            @RequestParam(value = "deviceId", defaultValue = "ALL") String deviceId) {
        byte[] frame = null;
        if ("ALL".equalsIgnoreCase(deviceId) || deviceId == null || deviceId.isEmpty()) {
            String newestDev = null;
            long newestTime = 0;
            for (Map.Entry<String, Long> entry : lastFrameTimes.entrySet()) {
                if (entry.getValue() > newestTime) {
                    newestTime = entry.getValue();
                    newestDev = entry.getKey();
                }
            }
            if (newestDev != null) {
                frame = latestFrames.get(newestDev);
            }
        } else {
            frame = latestFrames.get(deviceId);
        }

        if (frame == null || frame.length == 0) {
            return ResponseEntity.notFound().build();
        }

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.IMAGE_JPEG);
        headers.setCacheControl("no-cache, no-store, must-revalidate");
        return new ResponseEntity<>(frame, headers, HttpStatus.OK);
    }

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> getStreamStatus(
            @RequestParam(value = "deviceId", defaultValue = "ALL") String deviceId) {
        Long lastTime = null;
        if ("ALL".equalsIgnoreCase(deviceId) || deviceId == null || deviceId.isEmpty()) {
            long newestTime = 0;
            for (Map.Entry<String, Long> entry : lastFrameTimes.entrySet()) {
                if (entry.getValue() > newestTime) {
                    newestTime = entry.getValue();
                }
            }
            if (newestTime > 0) lastTime = newestTime;
        } else {
            lastTime = lastFrameTimes.get(deviceId);
        }
        boolean isStreaming = lastTime != null && (System.currentTimeMillis() - lastTime) < 10000;
        return ResponseEntity.ok(Map.of(
                "deviceId", deviceId,
                "isStreaming", isStreaming,
                "lastFrameTimestamp", lastTime != null ? lastTime : 0
        ));
    }
}
