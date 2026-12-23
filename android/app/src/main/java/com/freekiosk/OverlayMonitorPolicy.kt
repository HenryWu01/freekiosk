package com.freekiosk

/**
 * Pure decision logic for [OverlayService]'s external-app foreground monitor.
 *
 * Extracted so process-liveness heuristics and multi-app/single-app guard rules
 * can be verified directly by JVM unit tests.
 */
object OverlayMonitorPolicy {

    /**
     * Grace window after setting a locked package in Multi-App mode during which a
     * transient `MainActivity.onResume()` (cold-boot race, #106) is ignored instead of
     * clearing the newly launched app's monitor.
     */
    const val MULTI_APP_LAUNCH_GRACE_MS = 2_000L

    private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z0-9._]+$")

    enum class ProcessState {
        /** Confirmed alive via `pidof` or visible in `runningAppProcesses`. */
        ALIVE,

        /** Confirmed dead via cross-UID process listing or `UsageEvents` `ACTIVITY_DESTROYED`. */
        DEAD,

        /** Cross-UID process visibility is restricted on Android 5+/8+ and no destroy event was seen. */
        UNKNOWN,
    }

    enum class Action {
        /** Leave the current foreground untouched. */
        NO_OP,

        /** Relaunch the locked external app (or bring FreeKiosk forward as fallback). */
        RELAUNCH,

        /** Multi-App mode returned to FreeKiosk's app grid: drop the old lock and stop monitoring. */
        CLEAR_LOCK_AND_STOP_MONITORING,
    }

    data class ProcessEntry(
        val processName: String?,
        val uid: Int,
    )

    fun isValidPackageName(packageName: String): Boolean =
        PACKAGE_NAME_REGEX.matches(packageName)

    /**
     * Determines whether [lockedPackage]'s process is [ProcessState.ALIVE], [ProcessState.DEAD],
     * or [ProcessState.UNKNOWN].
     *
     * On Android 5.0+ (and strictly on Android 8+), `ActivityManager.runningAppProcesses` only
     * returns the caller's own UID (`ownUid`), never external apps. Treating an absent entry as
     * "dead" caused constant false relaunches whenever a child activity or system overlay appeared.
     * We only treat absence from `runningAppProcesses` as [ProcessState.DEAD] when the list
     * actually proves cross-UID visibility (contains at least one process with `uid != ownUid`),
     * or when `UsageEvents` observed every tracked Activity of [lockedPackage] being destroyed.
     */
    fun evaluateProcessState(
        lockedPackage: String,
        pidofOutput: String?,
        runningProcesses: List<ProcessEntry>?,
        ownUid: Int,
        destroyedInUsageEvents: Boolean,
    ): ProcessState {
        if (!pidofOutput.isNullOrBlank()) {
            return ProcessState.ALIVE
        }

        if (runningProcesses != null) {
            val found = runningProcesses.any { proc ->
                proc.processName == lockedPackage ||
                    proc.processName?.startsWith("$lockedPackage:") == true
            }
            if (found) {
                return ProcessState.ALIVE
            }

            val hasCrossUidVisibility = runningProcesses.any { it.uid != ownUid }
            if (hasCrossUidVisibility) {
                return ProcessState.DEAD
            }
        }

        if (destroyedInUsageEvents) {
            return ProcessState.DEAD
        }

        return ProcessState.UNKNOWN
    }

    /**
     * Decides whether `MainActivity.onResume()` in Multi-App mode should clear the
     * previous [lockedPackage] and stop foreground monitoring.
     */
    fun shouldClearLockOnMainActivityResume(
        lockedPackage: String?,
        elapsedSinceLockMs: Long,
        launchGraceMs: Long = MULTI_APP_LAUNCH_GRACE_MS,
    ): Boolean = lockedPackage != null && elapsedSinceLockMs >= launchGraceMs

    /**
     * Decides what [OverlayService.checkForegroundApp] should do on a monitor tick.
     */
    fun decideAction(
        lockedPackage: String?,
        ownPackage: String,
        isMainActivityInForeground: Boolean,
        isMultiAppMode: Boolean,
        foregroundPackage: String?,
        isManagedApp: Boolean,
        isNfcIgnored: Boolean,
        isLauncher: Boolean,
        isLockTaskActive: Boolean,
        lockedAppProcessState: ProcessState,
    ): Action {
        if (lockedPackage.isNullOrEmpty()) {
            return Action.NO_OP
        }

        // Own process importance (IMPORTANCE_FOREGROUND) is always accurate regardless of
        // UsageStats permissions or OEM background noise. In Multi-App mode, FreeKiosk being
        // in front means the user is back on the app grid and must not be yanked back into
        // the previously opened app every 5 seconds.
        if (isMainActivityInForeground) {
            return if (isMultiAppMode) {
                Action.CLEAR_LOCK_AND_STOP_MONITORING
            } else {
                Action.NO_OP
            }
        }

        if (foregroundPackage == null) {
            return Action.NO_OP
        }

        if (foregroundPackage == lockedPackage || foregroundPackage == ownPackage) {
            return Action.NO_OP
        }

        if (isManagedApp || isNfcIgnored) {
            return Action.NO_OP
        }

        if (isLauncher) {
            return Action.RELAUNCH
        }

        return when (lockedAppProcessState) {
            ProcessState.ALIVE -> Action.NO_OP
            ProcessState.DEAD -> Action.RELAUNCH
            // In Lock Task mode the user cannot launch unauthorized third-party apps, so an
            // unconfirmed process state on Android 8+ (where cross-UID processes are hidden)
            // indicates a child activity (camera, file picker, permission dialog) — allow it.
            // Outside Lock Task, an unrecognized foreground app may be an escape via Recents.
            ProcessState.UNKNOWN -> if (isLockTaskActive) Action.NO_OP else Action.RELAUNCH
        }
    }
}
