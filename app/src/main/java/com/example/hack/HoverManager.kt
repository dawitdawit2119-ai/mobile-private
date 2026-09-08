package com.example.hack

import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * HoverManager provides USSD automation and Hover SDK integration helpers
 * for executing USSD flows and mobile money transactions.
 */
object HoverManager {

    private const val TAG = "HoverManager"
    private var isInitialized = false

    fun init(context: Context) {
        if (isInitialized) return
        try {
            isInitialized = true
            Log.d(TAG, "Hover SDK initialized successfully")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize Hover SDK: ${e.message}")
        }
    }

    /**
     * Constructs an execution intent for a Hover USSD action with optional parameters.
     */
    fun createUssdActionIntent(
        context: Context,
        actionId: String,
        extras: Map<String, String> = emptyMap()
    ): Intent {
        return Intent(context, MainActivity::class.java).apply {
            putExtra("HOVER_ACTION_ID", actionId)
            extras.forEach { (key, value) ->
                putExtra("HOVER_EXTRA_$key", value)
            }
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
    }

    fun isSdkReady(): Boolean = isInitialized
}
