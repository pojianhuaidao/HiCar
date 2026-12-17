package com.pojianhuaidao.hc.wifi

import android.content.Context
import android.util.Log
import com.pojianhuaidao.hc.platform.wifi.WifiSwitch

/**
 * 经车机本机的网络 ADB、以 shell 身份把车机 WiFi 打开，给建直连组用（见 `WifiDirectGroup` 的 [WifiSwitch] 参数）。
 *
 * 为什么需要：车机自带热点开着时，系统往往把 WiFi 关掉（网卡被热点占住），而建直连组要 WiFi 开着。0.3.52 把它当成
 * 「直连组不依赖 WiFi 开关」，实车 12-17 07:40 那次是车主自己手动打开 WiFi 才建起组，判断错了。车主明确不要手动开，
 * 所以这里替他开，并且整个过程都往应用日志写一行，改动了车机就留痕。
 *
 * 只做一件事：**开 WiFi 开关**。不改热点名称、口令、频段（热点是车主开的，改配置会让手机上存的密码失效），
 * 不碰无线方式、不动调试设置。
 *
 * 本应用不向车机申请调试授权：只用已经授权过的钥匙（静默通道，`ask = false`），车机没授权就直接返回原因。
 */
internal class ShellWifiSwitch(
    context: Context,
) : WifiSwitch {
    private val app: Context = context.applicationContext
    private val shell by lazy { LocalAdbShell(app, TAG) }

    override fun turnOn(): String? {
        val before = probe()
        Log.i(TAG, "自动打开 WiFi：动手前 ${before.text}")
        val output = shell.output(TURN_ON, false)
        if (output == null) {
            val why = shell.lastFailure?.accessAdvice(brief = true) ?: "本机 ADB 不通，打不开 WiFi"
            Log.i(TAG, "自动打开 WiFi：没发出去（$why）")
            return why
        }
        val said = output.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("EXIT=") }
            .take(3)
            .joinToString(" / ")
            .take(300)
        Log.i(TAG, "自动打开 WiFi：命令回话 ${if (said.isEmpty()) "（空）" else said}")
        if (output.contains("Permission denial", true) || output.contains("SecurityException", true)) {
            Log.i(TAG, "自动打开 WiFi：系统不让 shell 身份改 WiFi 开关")
            return "车机系统不让 shell 身份改 WiFi 开关"
        }
        val after = probe()
        Log.i(TAG, "自动打开 WiFi：动手后 ${after.text}")
        // 命令跑通不等于开关已经翻过来（系统要重起 supplicant、扫一遍信道），真正的结论由建组那边按真值等，
        // 这里只要能确认「已经开」就提前说成功，读不到也照样交给上面判，不在这里卡住。
        return null
    }

    /** 读一次 WiFi 真值，三个来源互相印证：系统设置里的开关位、`cmd wifi status`、supplicant 进程在不在。 */
    private fun probe(): Probe = Probe.parse(shell.output(PROBE, false))

    /** 一次真值快照。 */
    private class Probe(
        private val settings: String?,
        private val status: String?,
        private val supplicant: Boolean,
    ) {
        /** true 开、false 关、null 三个来源都说不清。前两个是强证据，进程在不在只作辅证。 */
        val on: Boolean?
            get() = when {
                settings == "1" -> true
                settings == "0" -> false
                status?.contains("wifi is enabled") == true -> true
                status?.contains("wifi is disabled") == true -> false
                supplicant -> true
                else -> null
            }

        /** 写进日志的一句话。 */
        val text: String
            get() {
                val state = when {
                    status == null -> "没读到"
                    "wifi is enabled" in status -> "enabled"
                    "wifi is disabled" in status -> "disabled"
                    else -> "没说开关状态"
                }
                return "settings wifi_on=${settings ?: "读不到"}，cmd wifi status=${state}，" +
                    "wpa_supplicant=${if (supplicant) "在跑" else "没在跑"}"
            }

        companion object {
            fun parse(output: String?): Probe {
                if (output == null) return Probe(null, null, false)
                val lines = output.lineSequence().map { it.trim() }.toList()
                val settings = lines.firstOrNull()?.takeIf { it == "1" || it == "0" }
                val status = lines.drop(1)
                    .joinToString("\n")
                    .lowercase()
                    .takeIf { "wifi is enabled" in it || "wifi is disabled" in it }
                val supplicant = output.contains("WPA=") &&
                    !output.lineSequence().any { it.trim() == "WPA=" }
                return Probe(settings, status, supplicant)
            }
        }
    }

    private companion object {
        const val TAG = "HiCar-WifiSwitch"

        /**
         * 三源核验：`settings get global wifi_on` 给开关位，`cmd wifi status` 给系统自己的说法（安卓 10 起），
         * `pidof wpa_supplicant` 看 WiFi 栈有没有起来。`head` 只取前几行，别把几万行的 dumpsys 拖回来。
         */
        const val PROBE =
            "settings get global wifi_on; cmd wifi status 2>&1 | head -n 8; " +
                "echo WPA=\$(pidof wpa_supplicant)"

        /**
         * 打开 WiFi：先走 `svc wifi enable`（安卓 6～13 都在），再走 `cmd wifi set-wifi-enabled enabled`
         * （安卓 11 起更直接）。两条都发，哪条这个系统认就用哪条，另一条报的错吞掉。
         */
        const val TURN_ON =
            "svc wifi enable 2>&1; cmd wifi set-wifi-enabled enabled 2>&1; echo EXIT=\$?"
    }
}
