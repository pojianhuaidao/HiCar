package com.pojianhuaidao.hc.wireless

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 车机「休眠」不是关机：熄火后系统还在跑。判据是「灭屏」加上「可信的断电」——
 * 供电信号先见过一次「有电」才算可信，否则整车供电车机常年报 false 会把开机打成锁车。
 */
class SleepStateTest {
    @Test
    fun screenOffIsAsleep() {
        assertTrue(SleepState(screenOn = false, powered = true).asleep, "熄火后屏幕先灭，这时就该停播")
    }

    @Test
    fun screenOnStaysAwakeEvenWithoutCharging() {
        assertFalse(
            SleepState(screenOn = true, powered = false).asleep,
            "供电信号还不可信时（从没见过「有电」），亮着屏就是还在用，不能自认熄火",
        )
    }

    @Test
    fun bothSignalsDownIsAsleep() {
        assertTrue(SleepState(screenOn = false, powered = false).asleep)
    }

    @Test
    fun screenOnAndPoweredStaysAwake() {
        assertFalse(SleepState(screenOn = true, powered = true).asleep, "开着屏、供着电就该正常邀请手机")
    }

    @Test
    fun unknownPowerFallsBackToScreenState() {
        assertFalse(SleepState(screenOn = true, powered = null).asleep, "读不到供电状态时，亮屏就当没睡")
        assertTrue(SleepState(screenOn = false, powered = null).asleep)
    }

    @Test
    fun trustedPowerOffIsAsleepEvenWithScreenOn() {
        assertTrue(
            SleepState(screenOn = true, powered = false, powerTrusted = true).asleep,
            "这台车机的供电信号见过「有电」、现在是断的：熄火锁车屏幕常常还亮一会儿，这时就得停播",
        )
    }

    @Test
    fun trustedPowerOnStaysAwake() {
        assertFalse(SleepState(screenOn = true, powered = true, powerTrusted = true).asleep)
    }

    @Test
    fun trustedButUnreadablePowerFallsBackToScreen() {
        assertFalse(
            SleepState(screenOn = true, powered = null, powerTrusted = true).asleep,
            "信号可信但这一拍读不到，别误停",
        )
    }
}
