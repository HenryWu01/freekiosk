package com.freekiosk

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Process
import android.os.SystemClock
import com.facebook.react.HeadlessJsTaskService
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.modules.core.DeviceEventManagerModule
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Process-wide native OkHttp WebSocket client for FreeKiosk Cloud real-time wake push.
 *
 * Why native Kotlin instead of React Native's JS `WebSocket`:
 *   1. React Native's `WebSocketModule` does not configure OkHttp `pingInterval`, leaving
 *      half-open NAT/Wi-Fi sockets undetected.
 *   2. When FreeKiosk is backgrounded behind an external app (e.g. `com.nasurfar.eln`),
 *      `JavaTimerManager.onHostPause()` freezes JS `setTimeout`/`setInterval`, which breaks
 *      JS-driven reconnect timers.
 *   3. Running the OkHttp socket + reconnect scheduler natively inside the process kept alive
 *      by `KioskWatchdogService` lets us receive server push frames in <100ms even while
 *      backgrounded, and immediately wake either the active JS bridge (foreground) or
 *      `CloudHeartbeatTaskService` (background HeadlessJS) so 100% of existing sync, config,
 *      command, screenshot, and OTA logic is reused without duplication.
 */
object CloudWebSocketManager {
    private const val TAG = "FreeKiosk-CloudWS"
    const val EVENT_WAKE = "freekioskCloudWsWake"
    const val EVENT_STATE = "freekioskCloudWsState"

    private const val STATE_DISCONNECTED = "disconnected"
    private const val STATE_CONNECTING = "connecting"
    private const val STATE_CONNECTED = "connected"
    private const val STATE_RECONNECTING = "reconnecting"
    private const val STATE_UNSUPPORTED = "unsupported"

    private const val MIN_BG_WAKE_GAP_MS = 350L
    private const val AUTH_RETRY_DELAY_MS = 60_000L

    private val lock = Any()
    private val generation = AtomicInteger(0)

    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "FreeKiosk-CloudWS").apply { isDaemon = true }
    }

    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(25, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private var appContext: Context? = null
    @Volatile
    private var reactContext: ReactApplicationContext? = null

    private var activeWsUrl: String? = null
    private var activeApiKey: String? = null
    private var activeSocket: WebSocket? = null
    private var reconnectTask: ScheduledFuture<*>? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var reconnectAttempt = 0
    private var lastBgWakeMs = 0L

    @Volatile
    private var state: String = STATE_DISCONNECTED

    fun currentState(): String = state

    fun attachReactContext(ctx: ReactApplicationContext) {
        reactContext = ctx
        appContext = ctx.applicationContext
    }

    fun detachReactContext(ctx: ReactApplicationContext) {
        if (reactContext === ctx) {
            reactContext = null
        }
    }

    /**
     * Starts or updates the persistent Cloud WebSocket connection.
     * No-op if already connected/connecting with the exact same URL and API key.
     */
    fun start(context: Context, cloudUrl: String, deviceId: String, apiKey: String) {
        val wsUrl = CloudWebSocketConfig.buildWebSocketUrl(cloudUrl, deviceId)
        if (wsUrl == null || apiKey.isBlank()) {
            stop()
            return
        }

        val gen: Int
        synchronized(lock) {
            appContext = context.applicationContext
            if (wsUrl == activeWsUrl && apiKey == activeApiKey &&
                (state == STATE_CONNECTED || state == STATE_CONNECTING || state == STATE_UNSUPPORTED)
            ) {
                return
            }

            gen = generation.incrementAndGet()
            cancelReconnectLocked()
            closeActiveSocketLocked("restarting")

            activeWsUrl = wsUrl
            activeApiKey = apiKey
            reconnectAttempt = 0
            registerNetworkCallbackLocked(context.applicationContext)
        }

        openSocket(gen, wsUrl, apiKey)
    }

    /**
     * Stops the WebSocket cleanly and cancels any scheduled reconnects (e.g. on unenroll).
     */
    fun stop() {
        synchronized(lock) {
            generation.incrementAndGet()
            cancelReconnectLocked()
            closeActiveSocketLocked("client stopped")
            unregisterNetworkCallbackLocked()
            activeWsUrl = null
            activeApiKey = null
            reconnectAttempt = 0
        }
        updateState(STATE_DISCONNECTED)
    }

    private fun openSocket(gen: Int, wsUrl: String, apiKey: String) {
        synchronized(lock) {
            if (gen != generation.get() || activeWsUrl != wsUrl) return
            updateState(if (reconnectAttempt == 0) STATE_CONNECTING else STATE_RECONNECTING)
        }

        val request = Request.Builder()
            .url(wsUrl)
            .header("Authorization", "Bearer $apiKey")
            .build()

        val ws = okHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(lock) {
                    if (gen != generation.get()) {
                        webSocket.close(1000, "stale generation")
                        return
                    }
                    activeSocket = webSocket
                    reconnectAttempt = 0
                }
                DebugLog.d(TAG, "WebSocket connected: $wsUrl")
                updateState(STATE_CONNECTED)
                // Send lightweight hello frame identifying native OkHttp transport
                webSocket.send("""{"type":"hello","transport":"okhttp_ws"}""")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (gen != generation.get()) return
                val signal = CloudWebSocketConfig.parseWakeSignal(text) ?: return
                DebugLog.d(TAG, "Received wake signal: action=${signal.action} reason=${signal.reason}")
                dispatchWake(signal)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                handleDisconnect(gen, webSocket, httpCode = null, closeCode = code, detail = reason)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val httpCode = response?.code
                handleDisconnect(gen, webSocket, httpCode = httpCode, closeCode = null, detail = t.message ?: "failure")
            }
        })

        synchronized(lock) {
            if (gen != generation.get()) {
                ws.close(1000, "superseded")
            } else {
                activeSocket = ws
            }
        }
    }

    private fun handleDisconnect(
        gen: Int,
        socket: WebSocket,
        httpCode: Int?,
        closeCode: Int?,
        detail: String,
    ) {
        var wsUrl: String? = null
        var apiKey: String? = null
        var delayMs = -1L

        synchronized(lock) {
            if (gen != generation.get()) return
            if (activeSocket === socket) {
                activeSocket = null
            }
            wsUrl = activeWsUrl
            apiKey = activeApiKey
            if (wsUrl == null || apiKey == null) {
                updateState(STATE_DISCONNECTED)
                return
            }

            // Server explicitly does not support WebSocket (e.g. Official FreeKiosk Cloud) ->
            // stay quietly on 30-second HTTP polling with zero wasted retries.
            if (CloudWebSocketConfig.isUnsupportedServerResponse(httpCode)) {
                DebugLog.d(TAG, "Server does not expose WebSocket (HTTP $httpCode); falling back to HTTP polling")
                cancelReconnectLocked()
                unregisterNetworkCallbackLocked()
                updateState(STATE_UNSUPPORTED)
                return
            }

            delayMs = if (CloudWebSocketConfig.isAuthRejection(httpCode, closeCode)) {
                AUTH_RETRY_DELAY_MS
            } else {
                val d = CloudWebSocketConfig.computeReconnectDelayMs(reconnectAttempt)
                reconnectAttempt += 1
                d
            }

            DebugLog.d(TAG, "Disconnected (http=$httpCode close=$closeCode detail=$detail), reconnecting in ${delayMs}ms")
            updateState(STATE_RECONNECTING)
            cancelReconnectLocked()
            val urlCopy = wsUrl!!
            val keyCopy = apiKey!!
            reconnectTask = scheduler.schedule({
                openSocket(gen, urlCopy, keyCopy)
            }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun dispatchWake(signal: CloudWsWakeSignal) {
        val rc = reactContext
        val ctx = appContext
        if (rc != null && rc.hasActiveReactInstance() && isProcessForeground()) {
            try {
                val params = Arguments.createMap().apply {
                    putString("action", signal.action)
                    putString("reason", signal.reason)
                }
                rc.getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java)
                    .emit(EVENT_WAKE, params)
                return
            } catch (e: Exception) {
                DebugLog.d(TAG, "Foreground emit failed, falling back to HeadlessJS: ${e.message}")
            }
        }

        // Backgrounded (e.g. External App mode behind com.nasurfar.eln): wake via HeadlessJS task
        if (ctx == null) return
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (now - lastBgWakeMs < MIN_BG_WAKE_GAP_MS) {
                return
            }
            lastBgWakeMs = now
        }

        try {
            val intent = Intent(ctx, CloudHeartbeatTaskService::class.java).apply {
                putExtra(CloudHeartbeatTaskService.EXTRA_ACTION, signal.action)
                putExtra(CloudHeartbeatTaskService.EXTRA_FORCE, true)
            }
            ctx.startService(intent)
            HeadlessJsTaskService.acquireWakeLockNow(ctx)
        } catch (e: Exception) {
            DebugLog.errorProduction(TAG, "Cannot start background wake task: ${e.message}")
        }
    }

    private fun isProcessForeground(): Boolean {
        val ctx = appContext ?: return false
        return try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
            val self = am.runningAppProcesses?.find { it.pid == Process.myPid() } ?: return false
            self.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        } catch (_: Exception) {
            false
        }
    }

    private fun updateState(next: String) {
        if (state == next) return
        state = next
        val rc = reactContext ?: return
        if (!rc.hasActiveReactInstance()) return
        try {
            val params = Arguments.createMap().apply {
                putString("state", next)
            }
            rc.getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java)
                .emit(EVENT_STATE, params)
        } catch (_: Exception) {
        }
    }

    private fun cancelReconnectLocked() {
        reconnectTask?.cancel(false)
        reconnectTask = null
    }

    private fun closeActiveSocketLocked(reason: String) {
        val s = activeSocket
        activeSocket = null
        if (s != null) {
            try {
                s.close(1000, reason)
            } catch (_: Exception) {
            }
        }
    }

    private fun registerNetworkCallbackLocked(ctx: Context) {
        if (networkCallback != null) return
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val gen: Int
                val url: String
                val key: String
                synchronized(lock) {
                    if (state != STATE_RECONNECTING) return
                    url = activeWsUrl ?: return
                    key = activeApiKey ?: return
                    gen = generation.get()
                    reconnectAttempt = 0
                    cancelReconnectLocked()
                }
                DebugLog.d(TAG, "Network available — accelerating WebSocket reconnect")
                scheduler.execute { openSocket(gen, url, key) }
            }
        }
        try {
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (_: Exception) {
        }
    }

    private fun unregisterNetworkCallbackLocked() {
        val cb = networkCallback ?: return
        networkCallback = null
        val ctx = appContext ?: return
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }
}
