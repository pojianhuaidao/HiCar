package com.pojianhuaidao.hc.wireless

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.pojianhuaidao.hc.platform.log.Log

/**
 * 车机「睡着」的信号（宏普达这类车机熄火不是关机，是灭屏 + 断外部供电、系统继续跑）：
 * 监听屏幕亮灭、外部供电来去，再加上电池状态兜底，读到变化就回调 [onChanged]，由
 * [WirelessController.onSleepSignals] 决定停播还是恢复。
 */
internal class SleepSignals(
    private val context: Context,
    private val onChanged: (SleepState) -> Unit,
    powerTrusted: Boolean = false,
) {
    private var receiver: BroadcastReceiver? = null

    /**
     * 这台车机的供电信号可不可信：见过一次「有电」就置 true，之后「断电」才算熄火（见 [SleepState.asleep]）。
     * 由调用方传进来（落地在设置里），运行期观察到「有电」也会变 true。
     */
    private var powerTrusted = powerTrusted

    /** 读一拍当前状态，顺手把「见过有电」记下来。 */
    private fun snapshot(context: Context): SleepState {
        val raw = current(context, powerTrusted)
        if (raw.powered == true) powerTrusted = true
        return raw.copy(powerTrusted = powerTrusted)
    }

    fun start() {
        if (receiver != null) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_BATTERY_CHANGED)
        }
        val registered = object : BroadcastReceiver() {
            override fun onReceive(receivingContext: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                val host = receivingContext ?: context
                when (action) {
                    // 电池状态里带着插没插电：和屏幕信号合起来算一次新的车机状态。
                    Intent.ACTION_BATTERY_CHANGED -> {
                        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
                        if (plugged) powerTrusted = true
                        onChanged(current(host, powerTrusted).copy(powered = plugged, powerTrusted = powerTrusted))
                    }
                    Intent.ACTION_SCREEN_ON, Intent.ACTION_SCREEN_OFF,
                    Intent.ACTION_POWER_CONNECTED, Intent.ACTION_POWER_DISCONNECTED,
                    -> onChanged(snapshot(host))
                    else -> Unit
                }
            }
        }
        try {
            ContextCompat.registerReceiver(context, registered, filter, ContextCompat.RECEIVER_EXPORTED)
            receiver = registered
            Log.i(TAG, "开始监听屏幕与外部供电：${snapshot(context)}（供电信号${if (powerTrusted) "可信" else "尚不可信"}）")
        } catch (e: RuntimeException) {
            // 注册不上不致命：只是少一层「熄火自己收手」，连接本身的逻辑照走。
            Log.w(TAG, "注册屏幕/供电监听失败：${e.message}")
        }
    }

    fun stop() {
        val registered = receiver ?: return
        receiver = null
        try {
            context.unregisterReceiver(registered)
            Log.i(TAG, "已注销屏幕/供电监听")
        } catch (e: IllegalArgumentException) {
            // 已经不在注册表里（进程换过、系统清过）：无所谓。
            Log.w(TAG, "注销屏幕/供电监听时已不存在：${e.message}")
        }
    }

    companion object {
        private const val TAG = "HiCar-Sleep"

        /** 当前车机状态：屏幕亮不亮、外部有没有供电。读不到时按「屏幕亮、插着电」算，宁可继续等也不误停。 */
        fun current(context: Context, powerTrusted: Boolean = false): SleepState = SleepState(
            screenOn = screenOn(context),
            powered = powered(context),
            powerTrusted = powerTrusted,
        )

        private fun screenOn(context: Context): Boolean = try {
            val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            power?.isInteractive ?: true
        } catch (e: RuntimeException) {
            Log.w(TAG, "读屏幕状态失败：${e.message}")
            true
        }

        private fun powered(context: Context): Boolean? = try {
            val battery = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            battery?.isCharging
        } catch (e: RuntimeException) {
            Log.w(TAG, "读外部供电状态失败：${e.message}")
            null
        }
    }
}

/**
 * 一次车机状态：屏幕亮没亮、外部有没有供电（读不到时为 null，按「有电」处理）。
 *
 * [powerTrusted]：这台车机的供电信号靠不靠得住（见过一次「有电」才为 true，见 WirelessPreferences.powerSignalUsable）。
 */
internal data class SleepState(
    val screenOn: Boolean,
    val powered: Boolean?,
    val powerTrusted: Boolean = false,
) {
    /**
     * 算不算「车机不在用」。
     *
     * 屏幕灭一定算。外部供电断不断要看信号可不可信：
     * - 有的车机整车供电、没有电池，`BatteryManager.isCharging` 常年报 false（12-09 07:00 那份日志开机瞬间就被打成休眠），
     *   拿它当判据会让应用一启动就自认「熄火锁车」。这种机器从没见过「有电」，[powerTrusted] 一直是 false，断电不参与判定。
     * - 另一些机器这个信号是真会翻转的（12-11 21:14 报「有」、21:19 报「断了」）。见过「有电」之后断电就是熄火，
     *   不停播会一直向手机发邀请（12-11 21:19:33 断电后照样广播到 21:20:24）。
     */
    val asleep: Boolean get() = !screenOn || (powerTrusted && powered == false)

    /** 日志用：这一拍读到的原始信号。 */
    val detail: String get() = "屏幕${if (screenOn) "亮" else "灭"}，外部供电${powered?.let { if (it) "有" else "无" } ?: "读不到"}"
}
