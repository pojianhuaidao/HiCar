package com.pojianhuaidao.hc.startup

import com.pojianhuaidao.hc.connection.Phase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 开机静默连接（只做 USB 有线）：选路、后台等待的判定、什么时候把界面带到前台。 */
class SilentConnectPolicyTest {

    @Test
    fun silentOffOpensTheUiAsBefore() {
        assertEquals(BootRoute.OPEN_UI, route(silent = false))
        assertTrue(BootRoute.OPEN_UI.opensUi)
    }

    @Test
    fun missingIdentityOpensTheUi() {
        assertEquals(BootRoute.UI_FOR_IDENTITY, route(identityLoaded = false))
        assertTrue(BootRoute.UI_FOR_IDENTITY.opensUi)
    }

    @Test
    fun missingVpnConsentOpensTheUi() {
        assertEquals(BootRoute.UI_FOR_VPN, route(vpnGranted = false), "VPN 授权框只能从界面弹")
        assertTrue(BootRoute.UI_FOR_VPN.opensUi)
    }

    @Test
    fun waitsForTheCableInBackgroundWhenEverythingIsReady() {
        val waiting = route()
        assertEquals(BootRoute.SILENT_WIRED, waiting)
        assertFalse(waiting.opensUi)
    }

    @Test
    fun wiredRouteFollowsTheVpnConsent() {
        assertEquals(BootRoute.SILENT_WIRED, SilentConnectPolicy.wiredRoute(vpnGranted = true))
        assertEquals(BootRoute.UI_FOR_VPN, SilentConnectPolicy.wiredRoute(vpnGranted = false))
    }

    @Test
    fun pendingWhileTheServiceIsNotInForegroundYet() {
        assertEquals(SilentCheck.PENDING, check(snapshot(), deadlineReached = false))
    }

    @Test
    fun waitingOnceTheServiceIsInForeground() {
        assertEquals(SilentCheck.WAITING, check(snapshot(wiredWaiting = true), deadlineReached = false))
    }

    @Test
    fun theDeadlineOpensTheUi() {
        assertEquals(SilentCheck.OPEN_UI, check(snapshot(), deadlineReached = true))
    }

    @Test
    fun wiredThatCannotStartOpensTheUi() {
        assertEquals(SilentCheck.OPEN_UI, check(snapshot(wiredBlocked = true), deadlineReached = false))
    }

    @Test
    fun everyOtherRouteOpensTheUi() {
        for (r in listOf(BootRoute.OPEN_UI, BootRoute.UI_FOR_IDENTITY, BootRoute.UI_FOR_VPN)) {
            assertEquals(
                SilentCheck.OPEN_UI,
                SilentConnectPolicy.check(r, snapshot(wiredWaiting = true), deadlineReached = false),
                "$r",
            )
        }
    }

    @Test
    fun onlyTheSilentWiredWaitIsRecorded() {
        assertEquals(BootOutcome.SILENT_WIRED, SilentConnectPolicy.outcome(BootRoute.SILENT_WIRED, SilentCheck.WAITING))
        assertNull(SilentConnectPolicy.outcome(BootRoute.SILENT_WIRED, SilentCheck.PENDING))
        assertNull(
            SilentConnectPolicy.outcome(BootRoute.SILENT_WIRED, SilentCheck.OPEN_UI),
            "打开界面那条路自己记结果",
        )
    }

    @Test
    fun projectionIsSurfacedOncePerConnection() {
        val tracker = SilentSurfaceTracker()
        assertEquals(
            SilentSurfaceTracker.Surface(1, SilentSurfaceTracker.What.PROJECTION),
            tracker.observe(uiVisible = false, wiredPhase = Phase.PROJECTING, wiredAttempt = 1) { true },
        )
        assertNull(
            tracker.observe(uiVisible = false, wiredPhase = Phase.PROJECTING, wiredAttempt = 1) { true },
            "同一次连接只带一次",
        )
    }

    @Test
    fun aNewAttemptIsSurfacedAgain() {
        val tracker = SilentSurfaceTracker()
        assertTrue(tracker.observe(uiVisible = false, wiredPhase = Phase.PROJECTING, wiredAttempt = 1) { true } != null)
        assertEquals(
            SilentSurfaceTracker.Surface(2, SilentSurfaceTracker.What.PROJECTION),
            tracker.observe(uiVisible = false, wiredPhase = Phase.PROJECTING, wiredAttempt = 2) { true },
        )
    }

    @Test
    fun nothingIsSurfacedWhileTheUiIsVisible() {
        val tracker = SilentSurfaceTracker()
        assertNull(tracker.observe(uiVisible = true, wiredPhase = Phase.PROJECTING, wiredAttempt = 1) { true })
        assertNull(
            tracker.observe(uiVisible = false, wiredPhase = Phase.PROJECTING, wiredAttempt = 1) { true },
            "看到时界面在前台，车主之后自己离开也不再带",
        )
    }

    @Test
    fun nothingIsSurfacedWhenSilentIsOff() {
        assertNull(SilentSurfaceTracker().observe(uiVisible = false, wiredPhase = Phase.PROJECTING, wiredAttempt = 1) { false })
    }

    @Test
    fun pairingAndUsbDebuggingAreSurfacedToo() {
        assertEquals(
            SilentSurfaceTracker.What.PIN,
            SilentSurfaceTracker().observe(uiVisible = false, wiredPhase = Phase.PAIRING, wiredAttempt = 1) { true }?.what,
        )
        assertEquals(
            SilentSurfaceTracker.What.USB_DEBUGGING,
            SilentSurfaceTracker().observe(uiVisible = false, wiredPhase = Phase.USB_DEBUGGING_ON, wiredAttempt = 1) { true }?.what,
        )
        assertNull(SilentSurfaceTracker().observe(uiVisible = false, wiredPhase = Phase.PREPARING, wiredAttempt = 1) { true })
    }

    private fun route(
        silent: Boolean = true,
        identityLoaded: Boolean = true,
        vpnGranted: Boolean = true,
    ) = SilentConnectPolicy.route(silent = silent, identityLoaded = identityLoaded, vpnGranted = vpnGranted)

    private fun check(s: SilentSnapshot, deadlineReached: Boolean) =
        SilentConnectPolicy.check(BootRoute.SILENT_WIRED, s, deadlineReached = deadlineReached)

    private fun snapshot(
        wiredWaiting: Boolean = false,
        wiredBlocked: Boolean = false,
    ) = SilentSnapshot(wiredWaiting = wiredWaiting, wiredBlocked = wiredBlocked)
}
