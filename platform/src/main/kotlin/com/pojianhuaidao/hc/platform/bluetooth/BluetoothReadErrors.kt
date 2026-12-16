package com.pojianhuaidao.hc.platform.bluetooth

import android.bluetooth.BluetoothSocket
import java.io.IOException

/**
 * 0.3.49：RFCOMM 读线程抛出的 IOException 里，哪些其实是「对端正常断开」。
 *
 * 安卓各版本对同一个「read 返回 -1」给的文案不一样，实测至少有三种：
 * - 安卓 11 及以下：`bt socket closed, read return: -1`
 * - 安卓 12 / 13 / 14：`read failed, socket might closed or timeout, read ret: -1`
 * - 少数机型（厂商改过 framework）：`socket closed`
 *
 * 旧代码只认第一种，于是把「手机主动断开」在日志里报成「蓝牙控制通道读失败」，
 * 看着像故障、实际是正常收尾。这里统一按片段判定，对端断开就走 onClosed()。
 */
private val PEER_CLOSED_MARKS = listOf(
    "read return: -1",
    "read ret: -1",
    "socket might closed",
    "bt socket closed",
)

/** 这条读异常是不是「对端断开、read 返回 -1」。 */
fun isPeerClosedError(message: String?): Boolean {
    if (message.isNullOrBlank()) return false
    val text = message.lowercase()
    return PEER_CLOSED_MARKS.any { text.contains(it) }
}

/**
 * 真·读失败时的描述：把 socket 当前状态一起带上，日志里能看出是链断了还是本地已经关了。
 *
 * 车主导出的诊断文件里，这条会跟异常类名、异常 cause 一起出现，够直接定位，不用再连一次车机复现。
 */
fun describeReadFailure(e: IOException, socket: BluetoothSocket?): String {
    val state = runCatching {
        if (socket == null) "socket=空" else "socket已连=" + socket.isConnected
    }.getOrDefault("socket状态读不到")
    val cause = e.cause?.let { " <- " + it.javaClass.simpleName + ": " + (it.message ?: "") } ?: ""
    val text = e.message ?: "（异常没有文案）"
    return "读失败：" + e.javaClass.simpleName + ": " + text + cause + "（" + state + "）"
}
