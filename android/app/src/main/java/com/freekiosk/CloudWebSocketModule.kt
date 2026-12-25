package com.freekiosk

import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod

/**
 * React Native bridge for [CloudWebSocketManager], allowing CloudSyncService to start/stop
 * the native OkHttp WebSocket wake channel without persisting API keys outside Keychain.
 */
class CloudWebSocketModule(private val reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext) {

    init {
        CloudWebSocketManager.attachReactContext(reactContext)
    }

    override fun getName(): String = "CloudWebSocketModule"

    @ReactMethod
    fun start(cloudUrl: String, deviceId: String, apiKey: String) {
        CloudWebSocketManager.attachReactContext(reactContext)
        CloudWebSocketManager.start(reactContext.applicationContext, cloudUrl, deviceId, apiKey)
    }

    @ReactMethod
    fun stop() {
        CloudWebSocketManager.stop()
    }

    @ReactMethod
    fun getState(promise: Promise) {
        promise.resolve(CloudWebSocketManager.currentState())
    }

    @ReactMethod
    fun addListener(eventName: String) {
        // Required for RN NativeEventEmitter
    }

    @ReactMethod
    fun removeListeners(count: Double) {
        // Required for RN NativeEventEmitter
    }

    override fun invalidate() {
        CloudWebSocketManager.detachReactContext(reactContext)
        super.invalidate()
    }
}
