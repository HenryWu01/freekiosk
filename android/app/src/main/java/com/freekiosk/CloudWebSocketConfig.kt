package com.freekiosk

import org.json.JSONObject
import java.net.URLEncoder

/**
 * Parsed wake/control frame pushed by FreeKiosk Cloud over WebSocket.
 */
data class CloudWsWakeSignal(
    val action: String,
    val reason: String = "",
)

/**
 * Pure JVM helper for FreeKiosk Cloud WebSocket URL resolution, server-capability
 * fallback classification, exponential reconnect backoff, and wake frame parsing.
 */
object CloudWebSocketConfig {
    private val BACKOFF_SCHEDULE_MS = longArrayOf(1_000L, 2_000L, 5_000L, 15_000L, 30_000L)

    const val ACTION_SYNC_NOW = "sync_now"
    const val ACTION_POLL_COMMANDS = "poll_commands"
    const val ACTION_POLL_UPDATES = "poll_updates"

    /**
     * Converts an HTTP(S) FreeKiosk Cloud base URL + deviceId into the device WebSocket URL:
     *   https://cloud.example.com -> wss://cloud.example.com/api/v1/devices/{id}/ws?transport=okhttp_ws
     *   http://192.168.2.250:8787 -> ws://192.168.2.250:8787/api/v1/devices/{id}/ws?transport=okhttp_ws
     */
    fun buildWebSocketUrl(cloudUrl: String, deviceId: String): String? {
        val base = cloudUrl.trim().trimEnd('/')
        val id = deviceId.trim()
        if (base.isEmpty() || id.isEmpty()) return null

        val lower = base.lowercase()
        val wsBase = when {
            lower.startsWith("https://") -> "wss://" + base.substring(8)
            lower.startsWith("http://") -> "ws://" + base.substring(7)
            lower.startsWith("wss://") || lower.startsWith("ws://") -> base
            else -> return null
        }

        val encodedId = URLEncoder.encode(id, "UTF-8").replace("+", "%20")
        return "$wsBase/api/v1/devices/$encodedId/ws?transport=okhttp_ws"
    }

    /**
     * Returns true when the server explicitly signals that WebSocket is not supported
     * (e.g. Official FreeKiosk Cloud returning 404/405/501), so the client stops retrying
     * and stays quietly on 30-second HTTP polling.
     */
    fun isUnsupportedServerResponse(httpStatus: Int?): Boolean {
        return httpStatus == 404 || httpStatus == 405 || httpStatus == 501 || httpStatus == 426
    }

    /**
     * Returns true when credentials were rejected (device deleted or API key revoked).
     */
    fun isAuthRejection(httpStatus: Int?, closeCode: Int?): Boolean {
        return httpStatus == 401 || httpStatus == 403 || closeCode == 4401 || closeCode == 4403
    }

    /**
     * Bounded exponential reconnect delay (1s -> 2s -> 5s -> 15s -> 30s).
     */
    fun computeReconnectDelayMs(attempt: Int): Long {
        if (attempt <= 0) return BACKOFF_SCHEDULE_MS[0]
        val idx = attempt.coerceAtMost(BACKOFF_SCHEDULE_MS.lastIndex)
        return BACKOFF_SCHEDULE_MS[idx]
    }

    /**
     * Parses a JSON text frame from the server into an actionable wake signal,
     * or returns null for non-actionable frames (e.g. pong, connected with 0 pending).
     */
    fun parseWakeSignal(rawText: String): CloudWsWakeSignal? {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return null
        val json = try {
            JSONObject(trimmed)
        } catch (_: Exception) {
            return null
        }
        return when (json.optString("type", "")) {
            ACTION_SYNC_NOW -> CloudWsWakeSignal(
                action = ACTION_SYNC_NOW,
                reason = json.optString("reason", ""),
            )
            ACTION_POLL_COMMANDS -> CloudWsWakeSignal(
                action = ACTION_POLL_COMMANDS,
                reason = json.optString("command_type", ""),
            )
            ACTION_POLL_UPDATES -> CloudWsWakeSignal(
                action = ACTION_POLL_UPDATES,
                reason = json.optString("package_name", ""),
            )
            "connected" -> {
                if (json.optInt("pending_commands", 0) > 0) {
                    CloudWsWakeSignal(action = ACTION_POLL_COMMANDS, reason = "connected_catchup")
                } else {
                    null
                }
            }
            else -> null
        }
    }
}
