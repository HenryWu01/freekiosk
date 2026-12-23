package com.freekiosk

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context

/**
 * Tracks the currently foregrounded Activity package using [UsageStatsManager.queryEvents]
 * instead of [UsageStatsManager.queryUsageStats].
 *
 * Why `queryEvents` instead of `queryUsageStats`:
 * `UsageStats.lastTimeUsed` is an aggregate bucket timestamp updated by background/system
 * components and services (for example `com.zui.engine` on Lenovo ZUI tablets), so
 * `stats.maxByOrNull { it.lastTimeUsed }` frequently reports a background system service
 * while a real kiosk app is in the foreground. Filtering `UsageEvents` strictly to Activity
 * lifecycle transitions (`ACTIVITY_RESUMED` / `ACTIVITY_PAUSED`) ignores service noise and
 * retains the resumed package across long idle periods via incremental event queries.
 */
class ForegroundAppTracker(
    private val initialLookbackMs: Long = DEFAULT_INITIAL_LOOKBACK_MS,
    private val overlapMs: Long = DEFAULT_OVERLAP_MS,
    private val pauseGraceMs: Long = DEFAULT_PAUSE_GRACE_MS,
) {

    data class ActivityEvent(
        val packageName: String,
        val className: String?,
        val eventType: Int,
        val timestampMs: Long,
    )

    companion object {
        private const val TAG = "ForegroundAppTracker"

        /** Same numeric value as UsageEvents.Event.ACTIVITY_RESUMED (API 29+) and MOVE_TO_FOREGROUND (API 21+). */
        const val EVENT_ACTIVITY_RESUMED = 1

        /** Same numeric value as UsageEvents.Event.ACTIVITY_PAUSED (API 29+) and MOVE_TO_BACKGROUND (API 21+). */
        const val EVENT_ACTIVITY_PAUSED = 2

        /** Same numeric value as UsageEvents.Event.ACTIVITY_DESTROYED (API 29+). */
        const val EVENT_ACTIVITY_DESTROYED = 24

        const val DEFAULT_INITIAL_LOOKBACK_MS = 24 * 60 * 60 * 1000L
        const val DEFAULT_OVERLAP_MS = 1_000L
        const val DEFAULT_PAUSE_GRACE_MS = 1_500L

        private const val UNKNOWN_CLASS = "<unknown>"
    }

    private var lastQueryMs: Long = 0L
    private var lastEventTimestampMs: Long = 0L

    private var activePackage: String? = null
    private var activeClassName: String? = null
    private var pausedAtMs: Long? = null

    private val seenPackages = mutableSetOf<String>()
    private val liveClasses = mutableMapOf<String, MutableSet<String>>()

    /**
     * Queries Android [UsageStatsManager.queryEvents] incrementally and returns the
     * package name of the currently foregrounded Activity, or `null` when unknown
     * (e.g. Usage Access not granted, no Activity resumed yet, or paused past the grace window).
     */
    @Synchronized
    fun getForegroundPackage(context: Context): String? {
        return try {
            val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
                ?: return currentForegroundPackage(System.currentTimeMillis())
            val nowMs = System.currentTimeMillis()
            val fromMs = computeQueryStartMs(nowMs)
            val usageEvents = usm.queryEvents(fromMs, nowMs)
                ?: return currentForegroundPackage(nowMs)

            val event = UsageEvents.Event()
            val batch = mutableListOf<ActivityEvent>()
            while (usageEvents.hasNextEvent()) {
                usageEvents.getNextEvent(event)
                val type = event.eventType
                if (type == EVENT_ACTIVITY_RESUMED ||
                    type == EVENT_ACTIVITY_PAUSED ||
                    type == EVENT_ACTIVITY_DESTROYED
                ) {
                    val pkg = event.packageName
                    if (!pkg.isNullOrEmpty()) {
                        batch.add(ActivityEvent(pkg, event.className, type, event.timeStamp))
                    }
                }
            }
            updateFromEvents(batch, nowMs)
        } catch (e: Exception) {
            DebugLog.d(TAG, "Cannot read usage events: ${e.message}")
            null
        }
    }

    /**
     * Computes the start timestamp for the next `queryEvents(from, now)` call.
     * Uses [initialLookbackMs] on the first call (or after a backward wall-clock jump),
     * and `[lastQueryMs - overlapMs, nowMs]` incrementally thereafter.
     */
    @Synchronized
    fun computeQueryStartMs(nowMs: Long): Long {
        val floor = (nowMs - initialLookbackMs).coerceAtLeast(0L)
        if (lastQueryMs <= 0L || nowMs < lastQueryMs) {
            lastEventTimestampMs = 0L
            return floor
        }
        return maxOf((lastQueryMs - overlapMs).coerceAtLeast(0L), floor)
    }

    /**
     * Applies a chronologically ordered batch of [ActivityEvent]s and returns the
     * resolved foreground Activity package at [nowMs].
     */
    @Synchronized
    fun updateFromEvents(events: Iterable<ActivityEvent>, nowMs: Long): String? {
        if (nowMs < lastQueryMs) {
            // Wall clock moved backward (e.g. NTP sync): drop future-timestamped state
            // so the re-scanned lookback window rebuilds state cleanly.
            reset()
        }
        val minTimestamp = lastEventTimestampMs
        var maxSeenTimestamp = lastEventTimestampMs

        for (event in events) {
            // Skip events strictly older than what we already processed in earlier windows,
            // while still replaying same-millisecond events in order so a PAUSED + RESUMED pair
            // sharing a millisecond boundary is never split across polls.
            if (event.timestampMs < minTimestamp) continue

            when (event.eventType) {
                EVENT_ACTIVITY_RESUMED -> {
                    activePackage = event.packageName
                    activeClassName = event.className
                    pausedAtMs = null
                    seenPackages.add(event.packageName)
                    liveClasses.getOrPut(event.packageName) { mutableSetOf() }
                        .add(event.className ?: UNKNOWN_CLASS)
                }

                EVENT_ACTIVITY_PAUSED -> {
                    // Only pause if this event belongs to the currently active component;
                    // an out-of-order PAUSED from a previously left activity must not clear
                    // the newly resumed one.
                    val samePackage = event.packageName == activePackage
                    val sameClass = event.className == null ||
                        activeClassName == null ||
                        event.className == activeClassName
                    if (samePackage && sameClass) {
                        pausedAtMs = event.timestampMs
                    }
                }

                EVENT_ACTIVITY_DESTROYED -> {
                    // During configuration changes (e.g. screen rotation), the old instance of
                    // the same Activity class is destroyed AFTER the new instance has already
                    // resumed. Ignore a DESTROYED that matches the currently active component.
                    val isActivelyResumed = pausedAtMs == null &&
                        event.packageName == activePackage &&
                        (event.className == null || activeClassName == null || event.className == activeClassName)
                    if (!isActivelyResumed) {
                        liveClasses[event.packageName]?.remove(event.className ?: UNKNOWN_CLASS)
                    }
                }
            }

            if (event.timestampMs > maxSeenTimestamp) {
                maxSeenTimestamp = event.timestampMs
            }
        }

        lastEventTimestampMs = maxSeenTimestamp
        lastQueryMs = nowMs
        return currentForegroundPackage(nowMs)
    }

    /**
     * Returns the current foreground Activity package at [nowMs], tolerating a brief
     * `ACTIVITY_PAUSED` window ([pauseGraceMs]) for intra-app transitions before reporting `null`.
     */
    @Synchronized
    fun currentForegroundPackage(nowMs: Long): String? {
        val pkg = activePackage ?: return null
        val paused = pausedAtMs ?: return pkg
        val elapsedSincePause = nowMs - paused
        return if (elapsedSincePause <= pauseGraceMs) pkg else null
    }

    /**
     * Returns `true` only when [packageName] was previously seen resuming in `UsageEvents`
     * and every tracked Activity class of that package has subsequently emitted
     * `ACTIVITY_DESTROYED`. Returns `false` if the package was never seen (unknown) or
     * still has at least one live Activity (e.g. paused behind a child activity).
     */
    @Synchronized
    fun isPackageDestroyed(packageName: String): Boolean {
        if (packageName !in seenPackages) return false
        return liveClasses[packageName].isNullOrEmpty()
    }

    @Synchronized
    fun reset() {
        lastQueryMs = 0L
        lastEventTimestampMs = 0L
        activePackage = null
        activeClassName = null
        pausedAtMs = null
        seenPackages.clear()
        liveClasses.clear()
    }
}
