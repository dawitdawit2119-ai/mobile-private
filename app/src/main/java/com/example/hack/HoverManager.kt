package com.example.hack

import android.content.Context
import android.content.Intent
import android.util.Log
import org.json.JSONObject

/**
 * HoverManager provides end-to-end integration for Hover SDK USSD & Mobile Money Session automation.
 * Handles SDK initialization, action intent building with structured extras (phone, amount, pin),
 * result processing, and telemetry reporting.
 */
object HoverManager {

    private const val TAG = "HoverManager"
    const val HOVER_ACTION_INTENT_EXTRA = "HOVER_ACTION_ID"
    
    private var isInitialized = false

    fun init(context: Context) {
        if (isInitialized) return
        try {
            try {
                val hoverClass = Class.forName("com.hover.sdk.api.Hover")
                val initMethod = hoverClass.getMethod("initialize", Context::class.java)
                initMethod.invoke(null, context)
                Log.d(TAG, "Hover SDK initialized via API")
            } catch (e: Exception) {
                Log.w(TAG, "Hover SDK direct init reflection warning: ${e.message}")
            }
            isInitialized = true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize Hover SDK: ${e.message}")
        }
    }

    /**
     * Data structure representing a Hover USSD request.
     * Payload format: actionId|phoneNumber|amount|pin|extraKey=extraVal
     */
    data class HoverRequest(
        val actionId: String,
        val phoneNumber: String = "",
        val amount: String = "",
        val pin: String = "",
        val reason: String = "Payment",
        val extraParams: Map<String, String> = emptyMap()
    )

    fun parsePayload(payload: String): HoverRequest {
        if (!payload.contains("|")) {
            return HoverRequest(actionId = payload.trim())
        }
        val parts = payload.split("|")
        val actionId = parts.getOrNull(0)?.trim() ?: "default_action"
        val phone = parts.getOrNull(1)?.trim() ?: ""
        val amount = parts.getOrNull(2)?.trim() ?: ""
        val pin = parts.getOrNull(3)?.trim() ?: ""
        var reason = "Payment"

        val extraMap = mutableMapOf<String, String>()
        for (i in 4 until parts.size) {
            val p = parts[i]
            if (p.contains("=")) {
                val k = p.substringBefore("=").trim()
                val v = p.substringAfter("=").trim()
                if (k.equals("reason", ignoreCase = true) || k.equals("remark", ignoreCase = true)) {
                    reason = v
                } else {
                    extraMap[k] = v
                }
            } else if (p.isNotBlank() && i == 4) {
                reason = p.trim()
            }
        }

        return HoverRequest(actionId, phone, amount, pin, reason, extraMap)
    }

    /**
     * Builds Hover Intent for Intent Launcher or Activity result execution
     */
    fun buildHoverIntent(context: Context, req: HoverRequest): Intent {
        init(context)
        return try {
            val hoverParamBuilderClass = Class.forName("com.hover.sdk.api.HoverParameters\$Builder")
            val constructor = hoverParamBuilderClass.getConstructor(Context::class.java)
            val builderObj = constructor.newInstance(context)

            val requestMethod = hoverParamBuilderClass.getMethod("request", String::class.java)
            requestMethod.invoke(builderObj, req.actionId)

            val extraMethod = hoverParamBuilderClass.getMethod("extra", String::class.java, String::class.java)

            if (req.phoneNumber.isNotEmpty()) {
                extraMethod.invoke(builderObj, "phoneNumber", req.phoneNumber)
                extraMethod.invoke(builderObj, "phone", req.phoneNumber)
                extraMethod.invoke(builderObj, "recipient", req.phoneNumber)
                extraMethod.invoke(builderObj, "accountNo", req.phoneNumber)
                extraMethod.invoke(builderObj, "accountNumber", req.phoneNumber)
                extraMethod.invoke(builderObj, "account", req.phoneNumber)
            }
            if (req.amount.isNotEmpty()) {
                extraMethod.invoke(builderObj, "amount", req.amount)
            }
            if (req.pin.isNotEmpty()) {
                extraMethod.invoke(builderObj, "pin", req.pin)
                extraMethod.invoke(builderObj, "code", req.pin)
            }

            req.extraParams.forEach { (k, v) ->
                extraMethod.invoke(builderObj, k, v)
            }

            val buildIntentMethod = hoverParamBuilderClass.getMethod("buildIntent")
            val intent = buildIntentMethod.invoke(builderObj) as Intent
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            intent
        } catch (e: Exception) {
            Log.w(TAG, "Hover SDK builder fallback: ${e.message}")
            Intent(context, MainActivity::class.java).apply {
                putExtra(HOVER_ACTION_INTENT_EXTRA, req.actionId)
                if (req.phoneNumber.isNotEmpty()) {
                    putExtra("phoneNumber", req.phoneNumber)
                    putExtra("accountNo", req.phoneNumber)
                    putExtra("accountNumber", req.phoneNumber)
                }
                if (req.amount.isNotEmpty()) putExtra("amount", req.amount)
                if (req.pin.isNotEmpty()) putExtra("pin", req.pin)
                req.extraParams.forEach { (k, v) -> putExtra(k, v) }
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
        }
    }

    /**
     * Extracts Hover session result details into a JSON payload for telemetry reporting.
     */
    fun extractResultTelemetry(data: Intent?): String {
        if (data == null) return "Hover Session Ended (No Result Data)"
        val json = JSONObject()
        try {
            val extras = data.extras
            if (extras != null) {
                for (key in extras.keySet()) {
                    if (key.equals("pin", ignoreCase = true) || key.contains("secret", ignoreCase = true)) {
                        json.put(key, "[MASKED]")
                    } else {
                        json.put(key, extras.get(key)?.toString() ?: "")
                    }
                }
            }
            val responseText = data.getStringExtra("response_message")
                ?: data.getStringExtra("session_message")
                ?: data.getStringExtra("ussd_message")
                ?: "Session Completed"
            json.put("session_response", responseText)
        } catch (e: Exception) {
            json.put("error", e.message)
        }
        return json.toString()
    }
}
