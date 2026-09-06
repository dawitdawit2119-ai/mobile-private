package com.example.hack

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            Log.d("BootReceiver", "Boot completed. Initializing background NetworkManager.")
            NetworkManager.init(context)
            NetworkManager.sendEvent("BOOT_COMPLETED", "Device booted up. Background service active.")
        }
    }
}