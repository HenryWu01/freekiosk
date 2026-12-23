package com.freekiosk

import com.freekiosk.ForegroundAppTracker.ActivityEvent
import com.freekiosk.ForegroundAppTracker.Companion.EVENT_ACTIVITY_DESTROYED
import com.freekiosk.ForegroundAppTracker.Companion.EVENT_ACTIVITY_PAUSED
import com.freekiosk.ForegroundAppTracker.Companion.EVENT_ACTIVITY_RESUMED
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundAppTrackerTest {

    private companion object {
        // Non-Activity UsageEvents.Event constants (service/system noise)
        const val EVENT_USER_INTERACTION = 7
        const val EVENT_STANDBY_BUCKET_CHANGED = 11
        const val EVENT_FOREGROUND_SERVICE_START = 19
        const val EVENT_FOREGROUND_SERVICE_STOP = 20
        const val EVENT_ACTIVITY_STOPPED = 23
    }

    @Test
    fun ignoresBackgroundServiceNoiseSuchAsZuiEngine() {
        val tracker = ForegroundAppTracker(
            initialLookbackMs = 60_000L,
            overlapMs = 1_000L,
            pauseGraceMs = 1_500L,
        )

        val t0 = 1_000_000L
        val fg = tracker.updateFromEvents(
            listOf(
                ActivityEvent("com.freekiosk", ".MainActivity", EVENT_ACTIVITY_RESUMED, t0),
                ActivityEvent("com.freekiosk", ".MainActivity", EVENT_ACTIVITY_PAUSED, t0 + 100),
                ActivityEvent("com.nasurfar.eln", ".HomeActivity", EVENT_ACTIVITY_RESUMED, t0 + 150),
                // Lenovo ZUI background engine events arriving after the app resumed
                ActivityEvent("com.zui.engine", null, EVENT_FOREGROUND_SERVICE_START, t0 + 300),
                ActivityEvent("com.zui.engine", null, EVENT_USER_INTERACTION, t0 + 500),
                ActivityEvent("com.zui.engine", null, EVENT_STANDBY_BUCKET_CHANGED, t0 + 700),
                ActivityEvent("com.zui.engine", null, EVENT_FOREGROUND_SERVICE_STOP, t0 + 900),
            ),
            nowMs = t0 + 1_000,
        )

        assertEquals("com.nasurfar.eln", fg)
    }

    @Test
    fun retainsResumedPackageAcrossLongIdleWindows() {
        val tracker = ForegroundAppTracker(
            initialLookbackMs = 24 * 60 * 60 * 1000L,
            overlapMs = 1_000L,
            pauseGraceMs = 1_500L,
        )

        val t0 = 10_000_000L
        assertEquals(
            "com.nasurfar.eln",
            tracker.updateFromEvents(
                listOf(ActivityEvent("com.nasurfar.eln", ".Main", EVENT_ACTIVITY_RESUMED, t0)),
                nowMs = t0 + 500,
            ),
        )

        // Two hours later with no new activity events: incremental window starts at lastQuery - overlap
        val tLater = t0 + 2 * 60 * 60 * 1000L
        assertEquals(t0 + 500 - 1_000L, tracker.computeQueryStartMs(tLater))
        assertEquals("com.nasurfar.eln", tracker.updateFromEvents(emptyList(), nowMs = tLater))
    }

    @Test
    fun handlesActivityPausedWithGraceWindowThenReturnsNull() {
        val tracker = ForegroundAppTracker(pauseGraceMs = 1_500L)
        val t0 = 5_000_000L

        assertEquals(
            "com.nasurfar.eln",
            tracker.updateFromEvents(
                listOf(
                    ActivityEvent("com.nasurfar.eln", ".Main", EVENT_ACTIVITY_RESUMED, t0),
                    ActivityEvent("com.nasurfar.eln", ".Main", EVENT_ACTIVITY_PAUSED, t0 + 1_000),
                ),
                nowMs = t0 + 1_200, // 200ms after pause -> still within 1500ms grace window
            ),
        )

        // Past the 1500ms grace window with no new RESUMED -> returns null
        assertNull(tracker.updateFromEvents(emptyList(), nowMs = t0 + 3_000))
    }

    @Test
    fun ignoresOutOfOrderPauseFromPreviousActivityOrPackage() {
        val tracker = ForegroundAppTracker(pauseGraceMs = 1_500L)
        val t0 = 5_000_000L

        val fg = tracker.updateFromEvents(
            listOf(
                ActivityEvent("com.nasurfar.eln", ".ActivityA", EVENT_ACTIVITY_RESUMED, t0),
                ActivityEvent("com.nasurfar.eln", ".ActivityB", EVENT_ACTIVITY_RESUMED, t0 + 100),
                // Stale PAUSED from ActivityA arrives AFTER ActivityB resumed
                ActivityEvent("com.nasurfar.eln", ".ActivityA", EVENT_ACTIVITY_PAUSED, t0 + 110),
                // Stale PAUSED from another package also ignored
                ActivityEvent("com.freekiosk", ".MainActivity", EVENT_ACTIVITY_PAUSED, t0 + 120),
            ),
            nowMs = t0 + 5_000, // well past pause grace
        )

        assertEquals("com.nasurfar.eln", fg)
    }

    @Test
    fun detectsSwitchToLauncherImmediately() {
        val tracker = ForegroundAppTracker(pauseGraceMs = 1_500L)
        val t0 = 5_000_000L

        tracker.updateFromEvents(
            listOf(ActivityEvent("com.nasurfar.eln", ".Main", EVENT_ACTIVITY_RESUMED, t0)),
            nowMs = t0 + 100,
        )

        val fg = tracker.updateFromEvents(
            listOf(
                ActivityEvent("com.nasurfar.eln", ".Main", EVENT_ACTIVITY_PAUSED, t0 + 500),
                ActivityEvent("com.zui.launcher", ".Launcher", EVENT_ACTIVITY_RESUMED, t0 + 505),
            ),
            nowMs = t0 + 600,
        )

        assertEquals("com.zui.launcher", fg)
    }

    @Test
    fun deduplicatesOverlapWithoutSplittingSameMillisecondEvents() {
        val tracker = ForegroundAppTracker(overlapMs = 1_000L, pauseGraceMs = 1_500L)
        val t0 = 5_000_000L

        // Poll 1 sees PAUSED at t0+500 (same ms as a RESUMED not yet flushed)
        assertEquals(
            "com.nasurfar.eln",
            tracker.updateFromEvents(
                listOf(
                    ActivityEvent("com.nasurfar.eln", ".Main", EVENT_ACTIVITY_RESUMED, t0),
                    ActivityEvent("com.nasurfar.eln", ".Main", EVENT_ACTIVITY_PAUSED, t0 + 500),
                ),
                nowMs = t0 + 500,
            ),
        )

        // Poll 2 replays overlap window including both t0+500 events (PAUSED + RESUMED)
        val fg = tracker.updateFromEvents(
            listOf(
                ActivityEvent("com.nasurfar.eln", ".Main", EVENT_ACTIVITY_RESUMED, t0),
                ActivityEvent("com.nasurfar.eln", ".Main", EVENT_ACTIVITY_PAUSED, t0 + 500),
                ActivityEvent("com.android.camera", ".Camera", EVENT_ACTIVITY_RESUMED, t0 + 500),
            ),
            nowMs = t0 + 1_000,
        )

        assertEquals("com.android.camera", fg)
    }

    @Test
    fun handlesBackwardWallClockJumpSafely() {
        val tracker = ForegroundAppTracker(initialLookbackMs = 10_000L, overlapMs = 1_000L)
        val tFuture = 20_000_000L
        tracker.updateFromEvents(
            listOf(ActivityEvent("com.nasurfar.eln", ".Main", EVENT_ACTIVITY_RESUMED, tFuture)),
            nowMs = tFuture,
        )

        // Wall clock jumps backward by 1 minute (e.g. NTP sync)
        val tBack = tFuture - 60_000L
        val from = tracker.computeQueryStartMs(tBack)
        assertEquals(tBack - 10_000L, from)
        assertTrue(from <= tBack)

        val fg = tracker.updateFromEvents(
            listOf(ActivityEvent("com.freekiosk", ".MainActivity", EVENT_ACTIVITY_RESUMED, tBack - 500)),
            nowMs = tBack,
        )
        assertEquals("com.freekiosk", fg)
    }

    @Test
    fun tracksPackageDestructionAccuratelyAcrossChildActivitiesSplashAndRotation() {
        val tracker = ForegroundAppTracker()
        val t0 = 5_000_000L

        // Unknown package before any events is never treated as destroyed
        assertFalse(tracker.isPackageDestroyed("com.nasurfar.eln"))

        // Splash -> Main -> Splash finishes -> still alive (Main not destroyed)
        tracker.updateFromEvents(
            listOf(
                ActivityEvent("com.nasurfar.eln", ".Splash", EVENT_ACTIVITY_RESUMED, t0),
                ActivityEvent("com.nasurfar.eln", ".Splash", EVENT_ACTIVITY_PAUSED, t0 + 100),
                ActivityEvent("com.nasurfar.eln", ".Main", EVENT_ACTIVITY_RESUMED, t0 + 110),
                ActivityEvent("com.nasurfar.eln", ".Splash", EVENT_ACTIVITY_DESTROYED, t0 + 150),
            ),
            nowMs = t0 + 200,
        )
        assertFalse(tracker.isPackageDestroyed("com.nasurfar.eln"))

        // Screen rotation: old .Main pauses, new .Main resumes, old .Main destroys -> still alive
        tracker.updateFromEvents(
            listOf(
                ActivityEvent("com.nasurfar.eln", ".Main", EVENT_ACTIVITY_PAUSED, t0 + 300),
                ActivityEvent("com.nasurfar.eln", ".Main", EVENT_ACTIVITY_RESUMED, t0 + 320),
                ActivityEvent("com.nasurfar.eln", ".Main", EVENT_ACTIVITY_DESTROYED, t0 + 380),
            ),
            nowMs = t0 + 400,
        )
        assertFalse(tracker.isPackageDestroyed("com.nasurfar.eln"))

        // Child activity (Camera) opens on top of .Main (paused/stopped, NOT destroyed) -> still alive
        tracker.updateFromEvents(
            listOf(
                ActivityEvent("com.nasurfar.eln", ".Main", EVENT_ACTIVITY_PAUSED, t0 + 500),
                ActivityEvent("com.android.camera", ".Camera", EVENT_ACTIVITY_RESUMED, t0 + 510),
                ActivityEvent("com.nasurfar.eln", ".Main", EVENT_ACTIVITY_STOPPED, t0 + 600),
            ),
            nowMs = t0 + 700,
        )
        assertEquals("com.android.camera", tracker.currentForegroundPackage(t0 + 700))
        assertFalse(tracker.isPackageDestroyed("com.nasurfar.eln"))

        // .Main is actually destroyed -> now marked destroyed
        tracker.updateFromEvents(
            listOf(
                ActivityEvent("com.nasurfar.eln", ".Main", EVENT_ACTIVITY_DESTROYED, t0 + 800),
            ),
            nowMs = t0 + 900,
        )
        assertTrue(tracker.isPackageDestroyed("com.nasurfar.eln"))
    }
}
