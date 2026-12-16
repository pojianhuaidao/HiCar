package com.pojianhuaidao.hc

import android.content.Context
import com.pojianhuaidao.hc.wifi.AdbSwitchResult
import com.pojianhuaidao.hc.wifi.HotspotSwitchCommand
import com.pojianhuaidao.hc.wifi.HotspotSwitchMain
import com.pojianhuaidao.hc.wifi.LocalAdbRunner

/**
 * 退出应用：先把车机热点按车机里存的配置重新打开，再结束本进程（见 [MainActivity.exitApp]）。
 *
 * 为什么要重开热点：投屏走的是车机自己建的 WiFi 直连组（P2P GO），退出时组一拆，车机的 WiFi 会回到原来的状态；
 * 车主下车前通常希望车机热点是开着的（手机、平板还要连）。热点只用系统里存着的名称、密码、频段——
 * 经 [HotspotSwitchCommand] 以 shell 身份调 `startTethering`，不读、不打印、也不改热点名称和密码（[HotspotSwitchMain]）。
 *
 * 走车机本机的网络 ADB，没开或没授权时只记日志、照常退出，不挡车主下车。
 */
internal object AppExit {

    /** 按车机里存的热点配置打开车机热点（已经开着时系统不动它）。阻塞几秒到十几秒。 */
    fun reopenCarHotspot(context: Context, ask: Boolean = false): AdbSwitchResult =
        try {
            LocalAdbRunner(context.applicationContext, HotspotSwitchCommand.helper, TAG)
                .run(HotspotSwitchMain.START, ask)
        } catch (e: RuntimeException) {
            AdbSwitchResult.FAILED
        }

    /** 结果说成一句话，写日志和提示车主用。 */
    fun describe(result: AdbSwitchResult): String = when (result) {
        AdbSwitchResult.DONE -> "车机热点已重新打开"
        AdbSwitchResult.ALREADY_ON -> "车机热点本来就开着，没动它"
        AdbSwitchResult.ADB_OFF -> "车机本机的网络 ADB 没开（车机重启后会关掉「远程调试」）"
        AdbSwitchResult.HANDSHAKE_REJECTED -> "车机不认这把调试钥匙（握手被拒）"
        AdbSwitchResult.NOT_APPROVED -> "车机没授权本应用调试"
        AdbSwitchResult.TLS_ONLY -> "车机只接受加密的无线调试"
        AdbSwitchResult.UNSUPPORTED -> "这台车机的系统没有打开热点的接口"
        AdbSwitchResult.DENIED -> "车机系统不让应用打开热点"
        AdbSwitchResult.READY, AdbSwitchResult.FAILED -> "没开成"
    }

    private const val TAG = "HiCar-Exit"
}
