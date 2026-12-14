package com.pojianhuaidao.hc.wifi

import android.content.Context
import android.util.Log
import com.pojianhuaidao.hc.platform.wifi.CarHotspotRebuild

/**
 * 经车机本机的 ADB、以 shell 身份让系统热点按原配置重开一次（[SoftApRebuildMain]）。
 *
 * 只在「手机认证已过、连接串还没下发」这一步调用：这一刻热点上没有真正的数据流，重开不会打断已经建立的连接，
 * 代价也最小。重开只做「关一次、按同一份配置再开一次」，不改名称、不改口令、不动别的配置。
 *
 * 本应用不再向车机申请调试授权：只用已经授权过的钥匙（静默通道），车机没授权就直接返回原因，不悄悄失败、也不弹框。
 *
 * 要不要重开由「连接前重开一次车机热点」单独决定（见 [com.pojianhuaidao.hc.settings.WirelessPreferences.carHotspotRebuild]），
 * 和「自动打开车机热点」无关：热点是车主自己开着的，也能重开。
 */
internal class ShellSoftApRebuild(
    context: Context,
) : CarHotspotRebuild {
    private val app: Context = context.applicationContext
    private val shell by lazy { LocalAdbShell(app, TAG) }
    private val helper by lazy {
        AdbHelper(SoftApRebuildMain::class.java.name, SoftApRebuildMain.HEADER, setOf(SoftApRebuildMain.REBUILD))
    }

    override fun rebuild(): String? {
        val command = helper.line(app.applicationInfo.sourceDir, SoftApRebuildMain.REBUILD)
        val output = shell.output(command, false) ?: return "本机 ADB 不通，没能让系统重开热点"
        val line = output.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("${SoftApRebuildMain.HEADER}|") }
            ?: return "重开热点的小程序没有输出（${output.length} 字节）"
        val parts = line.split('|')
        val result = parts.getOrNull(1) ?: "?"
        if (result == "OK") {
            Log.i(TAG, "已重开热点：${parts.drop(2).joinToString("，")}")
            return null
        }
        val why = when (result) {
            "DENIED" -> "没有 shell 身份"
            "NO_CONFIG" -> "读不到系统热点配置，不敢重开（会把热点名和口令弄丢）"
            "UNSUPPORTED" -> "这个系统的接口里没有重开热点"
            else -> "重开没成功"
        }
        val detail = parts.drop(2).filter { it.contains('=') }.joinToString("，")
        Log.i(TAG, "重开热点失败：$result ${if (detail.isEmpty()) "" else detail}")
        return if (detail.isEmpty()) why else "$why（$detail）"
    }

    private companion object {
        const val TAG = "HiCar-SoftApRebuild"
    }
}
