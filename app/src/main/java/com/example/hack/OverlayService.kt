package com.example.hack

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class OverlayService : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn?.let {
            try {
                cancelNotification(it.key)
            } catch (e: Exception) {
                // Handle cancellation error if service is not connected
            }
        }
    }
}