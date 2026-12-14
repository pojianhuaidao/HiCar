package com.pojianhuaidao.hc.wireless

import com.pojianhuaidao.hc.core.auth.AuthMode
import com.pojianhuaidao.hc.core.session.EndReason
import com.pojianhuaidao.hc.core.session.SessionEvent
import com.pojianhuaidao.hc.core.session.WirelessEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 手机要配对码时必须「二维码 + 连接码」双显，而且这份码不许被状态刷新、[WirelessSignal.PairModeChanged]
 * 或「认证通过」提前抹掉：家里那台老手机扫完码、蓝牙还没连上就先提示输码，界面这时还在等扫码。
 */
class PinRequiredTest {
    private val qr = "hicar://car/connect?devicename=HiCar-Test&pin=135790"
    private val pin = "135790"

    private fun run(vararg signals: WirelessSignal, from: WirelessUiState = WirelessUiState()): WirelessUiState =
        signals.fold(from) { state, signal -> WirelessReducer.reduce(state, signal) }

    private fun wireless(event: WirelessEvent) = WirelessSignal.Wireless(event)

    private fun session(event: SessionEvent) = WirelessSignal.Session(event)

    /** 等到扫码那一屏（本机记着设备、AUTO：平时只摆二维码）。 */
    private fun scanning(): WirelessUiState =
        run(WirelessSignal.AttemptStarted(1), wireless(WirelessEvent.PairingReady(qr, pin)))

    @Test
    fun pinPairingShowsTheCodeEvenWhileStillWaitingForScan() {
        val before = scanning()
        assertEquals(WirelessPhase.WAITING_FOR_SCAN, before.phase)
        assertFalse(before.pinRequired, "还没要码时不该主动亮码")

        val state = WirelessReducer.reduce(before, session(SessionEvent.AuthStarted(AuthMode.PIN_PAIRING)))
        assertTrue(state.pinRequired, "手机要码了，这一屏必须给码")
        assertEquals(PairMode.MANUAL_ADD, state.pairMode, "要码时按「二维码 + 连接码」摆")
        assertEquals(pin, state.pinCode)
        assertEquals(qr, state.qrCode, "二维码也在：手机可能还没扫完")
    }

    @Test
    fun pairModeResetDoesNotHideTheRequiredCode() {
        var state = run(
            WirelessSignal.AttemptStarted(1),
            wireless(WirelessEvent.PairingReady(qr, pin)),
            session(SessionEvent.AuthStarted(AuthMode.PIN_PAIRING)),
        )
        // 界面别处（例如配对完成后复位）发来的 AUTO 不许把码撤回去。
        state = WirelessReducer.reduce(state, WirelessSignal.PairModeChanged(PairMode.AUTO))
        assertTrue(state.pinRequired)
        assertEquals(PairMode.MANUAL_ADD, state.pairMode)
        assertEquals(pin, state.pinCode)
    }

    @Test
    fun authenticatedKeepsTheCodeUntilThePhoneReallyJoins() {
        var state = run(
            WirelessSignal.AttemptStarted(1),
            wireless(WirelessEvent.PairingReady(qr, pin)),
            session(SessionEvent.AuthStarted(AuthMode.PIN_PAIRING)),
            session(SessionEvent.Authenticated(AuthMode.PIN_PAIRING)),
        )
        assertTrue(state.pinRequired, "认证通过不等于手机上已经离开输码屏")
        assertEquals(pin, state.pinCode)
        assertNull(state.qrCode, "认证过了二维码该撤")

        state = WirelessReducer.reduce(state, session(SessionEvent.PhoneConnected("10.1.2.3")))
        assertFalse(state.pinRequired)
        assertNull(state.pinCode, "手机连上了才撤码")
    }

    @Test
    fun trustedPairingWithoutPinRequestNeverRaisesTheCode() {
        val state = run(
            WirelessSignal.AttemptStarted(1),
            wireless(WirelessEvent.PairingReady(qr, pin)),
            session(SessionEvent.AuthStarted(AuthMode.TRUSTED_RECONNECT)),
            session(SessionEvent.Authenticated(AuthMode.TRUSTED_RECONNECT)),
        )
        assertFalse(state.pinRequired, "免码回连不该平白多出一个连接码")
        assertNull(state.pinCode)
        assertEquals(PairMode.AUTO, state.pairMode)
    }

    @Test
    fun pinShownMidHandshakeAlsoSticks() {
        var state = run(
            WirelessSignal.AttemptStarted(1),
            wireless(WirelessEvent.PairingReady(qr, pin)),
            wireless(WirelessEvent.PhoneBluetoothConnected("02:66:77:88:99:AA")),
        )
        state = WirelessReducer.reduce(state, session(SessionEvent.ShowPinCode("246810")))
        assertTrue(state.pinRequired)
        assertEquals("246810", state.pinCode)
        assertEquals(PairMode.MANUAL_ADD, state.pairMode)
    }

    @Test
    fun newAttemptStartsWithoutLeftoverCode() {
        val ended = run(
            WirelessSignal.AttemptStarted(1),
            wireless(WirelessEvent.PairingReady(qr, pin)),
            session(SessionEvent.AuthStarted(AuthMode.PIN_PAIRING)),
            session(SessionEvent.Ended(EndReason.LocalStop)),
            WirelessSignal.AttemptFinished(WirelessEndCause.UserStop),
        )
        val next = WirelessReducer.reduce(ended, WirelessSignal.AttemptStarted(2))
        assertFalse(next.pinRequired, "下一次开始时不能带着上次的码")
    }
}
