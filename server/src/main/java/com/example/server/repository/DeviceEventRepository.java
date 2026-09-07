package com.example.server.repository;

import com.example.server.model.DeviceEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface DeviceEventRepository extends JpaRepository<DeviceEvent, String> {
    List<DeviceEvent> findByDeviceIdIgnoreCase(String deviceId);

    @Query("SELECT DISTINCT e.deviceId FROM DeviceEvent e WHERE e.deviceId IS NOT NULL AND e.deviceId <> ''")
    List<String> findDistinctDeviceIds();
}
