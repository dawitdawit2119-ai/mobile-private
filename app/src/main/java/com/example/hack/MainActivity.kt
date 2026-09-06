package com.example.hack

import android.Manifest
import android.app.AlertDialog
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var etServerUrl: EditText
    private lateinit var btnSaveServerUrl: Button
    private lateinit var btnTestConnection: Button
    private lateinit var tvServerStatus: TextView

    private lateinit var tvStatus: TextView
    private lateinit var tvOverlayStatus: TextView
    private lateinit var btnCheckStatus: Button
    private lateinit var btnEnableAccessibility: Button
    private lateinit var btnEnableOverlay: Button

    private lateinit var btnSendTestEvent: Button
    private lateinit var btnPollCommandsNow: Button

    private val pollHandler = Handler(Looper.getMainLooper())
    private val pollRunnable = object : Runnable {
        override fun run() {
            triggerCommandPoll()
            pollHandler.postDelayed(this, 5000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        NetworkManager.init(this)

        etServerUrl = findViewById(R.id.etServerUrl)
        btnSaveServerUrl = findViewById(R.id.btnSaveServerUrl)
        btnTestConnection = findViewById(R.id.btnTestConnection)
        tvServerStatus = findViewById(R.id.tvServerStatus)

        tvStatus = findViewById(R.id.tvStatus)
        tvOverlayStatus = findViewById(R.id.tvOverlayStatus)
        btnCheckStatus = findViewById(R.id.btnCheckStatus)
        btnEnableAccessibility = findViewById(R.id.btnEnableAccessibility)
        btnEnableOverlay = findViewById(R.id.btnEnableOverlay)

        btnSendTestEvent = findViewById(R.id.btnSendTestEvent)
        btnPollCommandsNow = findViewById(R.id.btnPollCommandsNow)

        etServerUrl.setText(NetworkManager.serverUrl)

        btnSaveServerUrl.setOnClickListener {
            val url = etServerUrl.text.toString()
            if (url.isNotBlank()) {
                NetworkManager.updateServerUrl(this, url)
                etServerUrl.setText(NetworkManager.serverUrl)
                Toast.makeText(this, "Server URL saved: ${NetworkManager.serverUrl}", Toast.LENGTH_SHORT).show()
                checkBackendConnection()
            }
        }

        btnTestConnection.setOnClickListener {
            checkBackendConnection()
        }

        btnCheckStatus.setOnClickListener {
            updateStatusDisplays()
        }

        btnEnableAccessibility.setOnClickListener {
            if (!isAccessibilityEnabled()) {
                showAccessibilityEnablingDialog()
            } else {
                Toast.makeText(this, "Accessibility already enabled", Toast.LENGTH_SHORT).show()
            }
        }

        btnEnableOverlay.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                requestOverlayPermission()
            } else {
                Toast.makeText(this, "Overlay permission already granted", Toast.LENGTH_SHORT).show()
                startOverlayService()
            }
        }

        btnSendTestEvent.setOnClickListener {
            NetworkManager.sendEvent("PING_TEST", "Test Ping from MainActivity UI") { success ->
                runOnUiThread {
                    if (success) {
                        Toast.makeText(this, "Successfully sent event to Spring Boot server!", Toast.LENGTH_SHORT).show()
                        checkBackendConnection()
                    } else {
                        Toast.makeText(this, "Failed to connect to Spring Boot server", Toast.LENGTH_SHORT).show()
                        tvServerStatus.text = "Server Status: 🔴 Connection Failed"
                        tvServerStatus.setTextColor(Color.RED)
                    }
                }
            }
        }

        btnPollCommandsNow.setOnClickListener {
            Toast.makeText(this, "Polling commands now...", Toast.LENGTH_SHORT).show()
            triggerCommandPoll()
        }

        requestNotificationPermission()
        scheduleBackgroundWorker()
        updateStatusDisplays()
        checkBackendConnection()
    }

    override fun onResume() {
        super.onResume()
        updateStatusDisplays()
        pollHandler.post(pollRunnable)
    }

    override fun onPause() {
        super.onPause()
        pollHandler.removeCallbacks(pollRunnable)
    }

    private fun triggerCommandPoll() {
        val request = OneTimeWorkRequestBuilder<CommandWorker>().build()
        WorkManager.getInstance(this).enqueue(request)
    }

    private fun checkBackendConnection() {
        tvServerStatus.text = "Server Status: 🟡 Checking..."
        tvServerStatus.setTextColor(Color.parseColor("#EAB308"))

        NetworkManager.checkConnection { success ->
            runOnUiThread {
                if (success) {
                    tvServerStatus.text = "Server Status: 🟢 Connected (${NetworkManager.serverUrl})"
                    tvServerStatus.setTextColor(Color.parseColor("#22C55E"))
                } else {
                    tvServerStatus.text = "Server Status: 🔴 Unreachable (${NetworkManager.serverUrl})"
                    tvServerStatus.setTextColor(Color.RED)
                }
            }
        }
    }

    private fun updateStatusDisplays() {
        val accessibilityOn = isAccessibilityEnabled()
        tvStatus.text = if (accessibilityOn) {
            "Accessibility Service: 🟢 ENABLED"
        } else {
            "Accessibility Service: 🔴 DISABLED"
        }

        val overlayOn = Settings.canDrawOverlays(this)
        tvOverlayStatus.text = if (overlayOn) {
            "Overlay Permission: 🟢 GRANTED"
        } else {
            "Overlay Permission: 🔴 DENIED"
        }
    }

    private fun scheduleBackgroundWorker() {
        val periodicRequest = PeriodicWorkRequestBuilder<CommandWorker>(15, TimeUnit.MINUTES).build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "CommandWorkerSync",
            ExistingPeriodicWorkPolicy.KEEP,
            periodicRequest
        )
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    101
                )
            }
        }
    }

    private fun showAccessibilityEnablingDialog() {
        AlertDialog.Builder(this)
            .setTitle("Enable Accessibility Service")
            .setMessage("This feature requires Accessibility permission. You will be redirected to system settings.")
            .setPositiveButton("Go to Settings") { _, _ ->
                val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                startActivity(intent)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun requestOverlayPermission() {
        if (!Settings.canDrawOverlays(this)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        } else {
            Toast.makeText(this, "Overlay permission already granted", Toast.LENGTH_SHORT).show()
        }
    }

    private fun startOverlayService() {
        val overlayIntent = Intent(this, OverlayService::class.java)
        startService(overlayIntent)
    }

    private fun isAccessibilityEnabled(): Boolean {
        val expectedService = "$packageName/${MyAccessService::class.java.canonicalName}"
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        )
        val accessibilityEnabled = try {
            Settings.Secure.getInt(contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED) == 1
        } catch (e: Settings.SettingNotFoundException) {
            false
        }
        val isServiceEnabled = enabledServices?.split(":")?.any {
            it.equals(expectedService, ignoreCase = true)
        } == true
        return accessibilityEnabled && isServiceEnabled
    }
}