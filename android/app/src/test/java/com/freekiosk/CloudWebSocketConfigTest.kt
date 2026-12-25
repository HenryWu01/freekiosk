package com.freekiosk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudWebSocketConfigTest {

    @Test
    fun buildsWssAndWsUrlsFromHttpBase() {
        assertEquals(
            "wss://cloud.example.com/api/v1/devices/dev-123/ws?transport=okhttp_ws",
            CloudWebSocketConfig.buildWebSocketUrl("https://cloud.example.com/", "dev-123"),
        )
        assertEquals(
            "ws://192.168.2.250:8787/api/v1/devices/dev-123/ws?transport=okhttp_ws",
            CloudWebSocketConfig.buildWebSocketUrl("http://192.168.2.250:8787", "dev-123"),
        )
        assertNull(CloudWebSocketConfig.buildWebSocketUrl("", "dev-123"))
        assertNull(CloudWebSocketConfig.buildWebSocketUrl("ftp://invalid", "dev-123"))
    }

    @Test
    fun classifiesUnsupportedServerAndAuthRejections() {
        assertTrue(CloudWebSocketConfig.isUnsupportedServerResponse(404))
        assertTrue(CloudWebSocketConfig.isUnsupportedServerResponse(405))
        assertTrue(CloudWebSocketConfig.isUnsupportedServerResponse(501))
        assertFalse(CloudWebSocketConfig.isUnsupportedServerResponse(502))
        assertFalse(CloudWebSocketConfig.isUnsupportedServerResponse(null))

        assertTrue(CloudWebSocketConfig.isAuthRejection(401, null))
        assertTrue(CloudWebSocketConfig.isAuthRejection(null, 4401))
        assertFalse(CloudWebSocketConfig.isAuthRejection(500, 1006))
    }

    @Test
    fun computesBoundedExponentialBackoff() {
        assertEquals(1_000L, CloudWebSocketConfig.computeReconnectDelayMs(0))
        assertEquals(2_000L, CloudWebSocketConfig.computeReconnectDelayMs(1))
        assertEquals(5_000L, CloudWebSocketConfig.computeReconnectDelayMs(2))
        assertEquals(15_000L, CloudWebSocketConfig.computeReconnectDelayMs(3))
        assertEquals(30_000L, CloudWebSocketConfig.computeReconnectDelayMs(4))
        assertEquals(30_000L, CloudWebSocketConfig.computeReconnectDelayMs(99))
    }

    @Test
    fun parsesWakeSignalsAndIgnoresControlNoise() {
        val cmd = CloudWebSocketConfig.parseWakeSignal("""{"type":"poll_commands","command_type":"screenshot"}""")
        assertNotNull(cmd)
        assertEquals(CloudWebSocketConfig.ACTION_POLL_COMMANDS, cmd!!.action)
        assertEquals("screenshot", cmd.reason)

        val upd = CloudWebSocketConfig.parseWakeSignal("""{"type":"poll_updates","package_name":"com.freekiosk"}""")
        assertNotNull(upd)
        assertEquals(CloudWebSocketConfig.ACTION_POLL_UPDATES, upd!!.action)
        assertEquals("com.freekiosk", upd.reason)

        val sync = CloudWebSocketConfig.parseWakeSignal("""{"type":"sync_now","reason":"drift_remediation"}""")
        assertNotNull(sync)
        assertEquals(CloudWebSocketConfig.ACTION_SYNC_NOW, sync!!.action)
        assertEquals("drift_remediation", sync.reason)

        val catchup = CloudWebSocketConfig.parseWakeSignal("""{"type":"connected","pending_commands":2}""")
        assertNotNull(catchup)
        assertEquals(CloudWebSocketConfig.ACTION_POLL_COMMANDS, catchup!!.action)

        assertNull(CloudWebSocketConfig.parseWakeSignal("""{"type":"connected","pending_commands":0}"""))
        assertNull(CloudWebSocketConfig.parseWakeSignal("""{"type":"pong"}"""))
        assertNull(CloudWebSocketConfig.parseWakeSignal("not-json"))
    }
}
