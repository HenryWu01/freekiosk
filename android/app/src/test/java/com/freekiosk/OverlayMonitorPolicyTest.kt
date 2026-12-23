package com.freekiosk

import com.freekiosk.OverlayMonitorPolicy.Action
import com.freekiosk.OverlayMonitorPolicy.ProcessEntry
import com.freekiosk.OverlayMonitorPolicy.ProcessState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayMonitorPolicyTest {

    private companion object {
        const val OWN_PKG = "com.freekiosk"
        const val LOCKED_PKG = "com.nasurfar.eln"
        const val OWN_UID = 10250
        const val OTHER_UID = 10299
    }

    @Test
    fun clearsLockInMultiAppModeWhenMainActivityIsInForeground() {
        val action = OverlayMonitorPolicy.decideAction(
            lockedPackage = LOCKED_PKG,
            ownPackage = OWN_PKG,
            isMainActivityInForeground = true,
            isMultiAppMode = true,
            foregroundPackage = "com.zui.engine",
            isManagedApp = false,
            isNfcIgnored = false,
            isLauncher = false,
            isLockTaskActive = true,
            lockedAppProcessState = ProcessState.UNKNOWN,
        )
        assertEquals(Action.CLEAR_LOCK_AND_STOP_MONITORING, action)
    }

    @Test
    fun doesNotRelaunchInSingleAppModeWhenMainActivityIsInForeground() {
        val action = OverlayMonitorPolicy.decideAction(
            lockedPackage = LOCKED_PKG,
            ownPackage = OWN_PKG,
            isMainActivityInForeground = true,
            isMultiAppMode = false,
            foregroundPackage = "com.zui.engine",
            isManagedApp = false,
            isNfcIgnored = false,
            isLauncher = false,
            isLockTaskActive = true,
            lockedAppProcessState = ProcessState.DEAD,
        )
        assertEquals(Action.NO_OP, action)
    }

    @Test
    fun respectsLaunchGraceWindowOnMultiAppMainActivityResume() {
        assertFalse(OverlayMonitorPolicy.shouldClearLockOnMainActivityResume(null, 5_000L))
        assertFalse(OverlayMonitorPolicy.shouldClearLockOnMainActivityResume(LOCKED_PKG, 0L))
        assertFalse(OverlayMonitorPolicy.shouldClearLockOnMainActivityResume(LOCKED_PKG, 1_999L))
        assertTrue(OverlayMonitorPolicy.shouldClearLockOnMainActivityResume(LOCKED_PKG, 2_000L))
        assertTrue(OverlayMonitorPolicy.shouldClearLockOnMainActivityResume(LOCKED_PKG, 10_000L))
    }

    @Test
    fun android8RestrictedRunningProcessesDoesNotFalselyReportDead() {
        // On Android 5+/8+, ActivityManager.runningAppProcesses only lists FreeKiosk's own UID
        val state = OverlayMonitorPolicy.evaluateProcessState(
            lockedPackage = LOCKED_PKG,
            pidofOutput = null,
            runningProcesses = listOf(ProcessEntry(OWN_PKG, OWN_UID)),
            ownUid = OWN_UID,
            destroyedInUsageEvents = false,
        )
        assertEquals(ProcessState.UNKNOWN, state)
    }

    @Test
    fun pidofOutputConfirmsAliveEvenWhenRunningProcessesHidesOtherUids() {
        val state = OverlayMonitorPolicy.evaluateProcessState(
            lockedPackage = LOCKED_PKG,
            pidofOutput = "14231",
            runningProcesses = listOf(ProcessEntry(OWN_PKG, OWN_UID)),
            ownUid = OWN_UID,
            destroyedInUsageEvents = true,
        )
        assertEquals(ProcessState.ALIVE, state)
    }

    @Test
    fun runningProcessesConfirmsAliveForMainOrSubProcess() {
        val mainState = OverlayMonitorPolicy.evaluateProcessState(
            lockedPackage = LOCKED_PKG,
            pidofOutput = null,
            runningProcesses = listOf(
                ProcessEntry(OWN_PKG, OWN_UID),
                ProcessEntry(LOCKED_PKG, OTHER_UID),
            ),
            ownUid = OWN_UID,
            destroyedInUsageEvents = false,
        )
        assertEquals(ProcessState.ALIVE, mainState)

        val subState = OverlayMonitorPolicy.evaluateProcessState(
            lockedPackage = LOCKED_PKG,
            pidofOutput = null,
            runningProcesses = listOf(
                ProcessEntry(OWN_PKG, OWN_UID),
                ProcessEntry("$LOCKED_PKG:remote", OTHER_UID),
            ),
            ownUid = OWN_UID,
            destroyedInUsageEvents = false,
        )
        assertEquals(ProcessState.ALIVE, subState)
    }

    @Test
    fun reportsDeadWhenCrossUidListingOmitsLockedAppOrUsageEventsSawDestroyed() {
        // OS exposes other UIDs, and locked app is missing -> genuinely dead
        val crossUidDead = OverlayMonitorPolicy.evaluateProcessState(
            lockedPackage = LOCKED_PKG,
            pidofOutput = null,
            runningProcesses = listOf(
                ProcessEntry(OWN_PKG, OWN_UID),
                ProcessEntry("com.other.app", OTHER_UID),
            ),
            ownUid = OWN_UID,
            destroyedInUsageEvents = false,
        )
        assertEquals(ProcessState.DEAD, crossUidDead)

        // Android 8+ hides other UIDs, but UsageEvents observed ACTIVITY_DESTROYED -> dead
        val usageEventsDead = OverlayMonitorPolicy.evaluateProcessState(
            lockedPackage = LOCKED_PKG,
            pidofOutput = null,
            runningProcesses = listOf(ProcessEntry(OWN_PKG, OWN_UID)),
            ownUid = OWN_UID,
            destroyedInUsageEvents = true,
        )
        assertEquals(ProcessState.DEAD, usageEventsDead)
    }

    @Test
    fun allowsChildActivityInLockTaskWhenProcessVisibilityIsUnknown() {
        val action = OverlayMonitorPolicy.decideAction(
            lockedPackage = LOCKED_PKG,
            ownPackage = OWN_PKG,
            isMainActivityInForeground = false,
            isMultiAppMode = true,
            foregroundPackage = "com.android.camera",
            isManagedApp = false,
            isNfcIgnored = false,
            isLauncher = false,
            isLockTaskActive = true,
            lockedAppProcessState = ProcessState.UNKNOWN,
        )
        assertEquals(Action.NO_OP, action)
    }

    @Test
    fun relaunchesWhenLauncherAppearsOrLockedAppIsDeadOrUnpinnedEscape() {
        // Launcher detected -> always relaunch
        assertEquals(
            Action.RELAUNCH,
            OverlayMonitorPolicy.decideAction(
                lockedPackage = LOCKED_PKG,
                ownPackage = OWN_PKG,
                isMainActivityInForeground = false,
                isMultiAppMode = true,
                foregroundPackage = "com.zui.launcher",
                isManagedApp = false,
                isNfcIgnored = false,
                isLauncher = true,
                isLockTaskActive = true,
                lockedAppProcessState = ProcessState.ALIVE,
            ),
        )

        // Confirmed dead even in Lock Task -> relaunch
        assertEquals(
            Action.RELAUNCH,
            OverlayMonitorPolicy.decideAction(
                lockedPackage = LOCKED_PKG,
                ownPackage = OWN_PKG,
                isMainActivityInForeground = false,
                isMultiAppMode = false,
                foregroundPackage = "com.android.camera",
                isManagedApp = false,
                isNfcIgnored = false,
                isLauncher = false,
                isLockTaskActive = true,
                lockedAppProcessState = ProcessState.DEAD,
            ),
        )

        // Outside Lock Task with unknown process state and unauthorized app -> relaunch
        assertEquals(
            Action.RELAUNCH,
            OverlayMonitorPolicy.decideAction(
                lockedPackage = LOCKED_PKG,
                ownPackage = OWN_PKG,
                isMainActivityInForeground = false,
                isMultiAppMode = false,
                foregroundPackage = "com.android.chrome",
                isManagedApp = false,
                isNfcIgnored = false,
                isLauncher = false,
                isLockTaskActive = false,
                lockedAppProcessState = ProcessState.UNKNOWN,
            ),
        )
    }

    @Test
    fun ignoresUnknownForegroundManagedAppsAndNfc() {
        assertEquals(
            Action.NO_OP,
            OverlayMonitorPolicy.decideAction(
                lockedPackage = LOCKED_PKG,
                ownPackage = OWN_PKG,
                isMainActivityInForeground = false,
                isMultiAppMode = true,
                foregroundPackage = null,
                isManagedApp = false,
                isNfcIgnored = false,
                isLauncher = false,
                isLockTaskActive = false,
                lockedAppProcessState = ProcessState.DEAD,
            ),
        )
        assertEquals(
            Action.NO_OP,
            OverlayMonitorPolicy.decideAction(
                lockedPackage = LOCKED_PKG,
                ownPackage = OWN_PKG,
                isMainActivityInForeground = false,
                isMultiAppMode = true,
                foregroundPackage = "com.other.managed",
                isManagedApp = true,
                isNfcIgnored = false,
                isLauncher = false,
                isLockTaskActive = false,
                lockedAppProcessState = ProcessState.DEAD,
            ),
        )
        assertEquals(
            Action.NO_OP,
            OverlayMonitorPolicy.decideAction(
                lockedPackage = LOCKED_PKG,
                ownPackage = OWN_PKG,
                isMainActivityInForeground = false,
                isMultiAppMode = false,
                foregroundPackage = "com.android.nfc",
                isManagedApp = false,
                isNfcIgnored = true,
                isLauncher = false,
                isLockTaskActive = false,
                lockedAppProcessState = ProcessState.DEAD,
            ),
        )
    }

    @Test
    fun validatesPackageNamesBeforePidof() {
        assertTrue(OverlayMonitorPolicy.isValidPackageName("com.nasurfar.eln"))
        assertTrue(OverlayMonitorPolicy.isValidPackageName("com.example.app_2"))
        assertFalse(OverlayMonitorPolicy.isValidPackageName(""))
        assertFalse(OverlayMonitorPolicy.isValidPackageName("com.app; rm -rf /"))
        assertFalse(OverlayMonitorPolicy.isValidPackageName("com.app && echo hi"))
        assertFalse(OverlayMonitorPolicy.isValidPackageName("$(id)"))
    }
}
