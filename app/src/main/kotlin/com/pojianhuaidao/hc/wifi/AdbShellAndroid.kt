package com.pojianhuaidao.hc.wifi

import android.content.Context
import android.util.Log
import com.pojianhuaidao.hc.core.common.adb.AdbClient
import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.GeneralSecurityException
import java.security.KeyPair

/**
 * 经车机本机的网络 ADB（127.0.0.1:5555，只连本机）以 shell 身份跑一条命令，把冒出来的原始输出整段给回去。
 *
 * 和 [LocalAdbRunner] 走同一套东西（同一把钥匙、同样的授权流程），区别是那里只认「头|结果|说明」，这里要读回
 * 小程序打印的整行内容（热点名称、密码、BSSID 都在里面）。[ask] 为真时车机不认这把钥匙会弹「允许调试吗」等车主点。
 */
internal class LocalAdbShell(private val context: Context, private val tag: String) {
    private val app = context.applicationContext

    /**
     * 上一次 [output] 返回 null 的原因，只给上层拼提示用；成功时清空。
     *
     * 0.3.50：以前不管哪种失败都只回 null，上层只能猜「没开 / 没授权」二选一，车主看不出该去动哪个开关。
     */
    @Volatile
    var lastFailure: AdbSwitchResult? = null
        private set

    /** 记下失败原因并返回 null。 */
    private fun fail(reason: AdbSwitchResult): String? {
        lastFailure = reason
        return null
    }

    fun output(command: String, ask: Boolean): String? {
        lastFailure = null
        val keys = try {
            localAdbKeys(app)
        } catch (e: GeneralSecurityException) {
            Log.w(tag, "ADB 钥匙读不了：${e.javaClass.simpleName}")
            return null
        } catch (e: IOException) {
            Log.w(tag, "ADB 钥匙读不了：${e.javaClass.simpleName}")
            return null
        }
        if (!ask) {
            val socket = open()
            if (socket == null) {
                Log.i(tag, "车机本机的网络 ADB 没开（127.0.0.1:$PORT 连不上）")
                return fail(AdbSwitchResult.ADB_OFF)
            }
            return socket.use { runOn(it, keys, command, mayAsk = false, handshakeMillis = HANDSHAKE_TIMEOUT_MS) }
        }
        // 请求授权：这条连接只用来让车机弹框，留到最后再关。
        val prompt = open()
        if (prompt == null) {
            // 0.3.38：这里是「车主说车机上根本没弹允许调试」的第一现场。以前直接 return null，
            // 日志里只看到上层一句「没读到」，看不出是连不上 5555 还是握手被拒。
            Log.i(tag, "本机 $LOCALHOST:$PORT 连不上（$lastConnectError），弹不出「允许调试吗」")
            // 0.3.50：车机重启后「远程调试」会被固件关掉，这是最常见的读不到原因，直接落到日志里。
            Log.i(tag, "车机重启后「远程调试」会被关掉，要回开发者选项重新打开")
            return fail(AdbSwitchResult.ADB_OFF)
        }
        try {
            val first = runOn(prompt, keys, command, mayAsk = true, handshakeMillis = OFFER_WAIT_MS)
            if (first != null) {
                Log.i(tag, "本机 ADB 已授权，命令跑通")
                return first
            }
            Log.i(tag, "已请求车机授权，等车主点「允许」")
            val deadline = System.currentTimeMillis() + APPROVAL_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(APPROVAL_POLL_MS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return fail(AdbSwitchResult.FAILED)
                }
                val result = once(keys, command)
                if (result != null) {
                    Log.i(tag, "车主点了允许，命令跑通")
                    return result
                }
            }
            Log.i(tag, "等了 ${APPROVAL_TIMEOUT_MS / 1000} 秒没等到授权（每 ${APPROVAL_POLL_MS / 1000} 秒重连一次，最后一次：$lastConnectError）")
            // 0.3.50：轮询期间若拿到的是「握手被拒」或「只收 TLS」，那是比「没点允许」更具体的原因，不能被盖掉。
            val precise = lastFailure
            return fail(
                if (precise == AdbSwitchResult.HANDSHAKE_REJECTED || precise == AdbSwitchResult.TLS_ONLY) {
                    precise
                } else {
                    AdbSwitchResult.NOT_APPROVED
                }
            )
        } finally {
            prompt.close()
        }
    }

    private fun once(keys: KeyPair, command: String): String? {
        val socket = open() ?: return null
        return socket.use { runOn(it, keys, command, mayAsk = false, handshakeMillis = HANDSHAKE_TIMEOUT_MS) }
    }

    /** 上一次 [open] 失败的原因，只给上层日志用；成功后清空。 */
    private var lastConnectError: String = "没连过"

    private fun open(): Socket? {
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(InetAddress.getByName(LOCALHOST), PORT), CONNECT_TIMEOUT_MS)
            lastConnectError = "连上了"
            socket
        } catch (e: IOException) {
            // 连不上就是「车机没开网络 ADB」或者「这版系统不给外部 shell 连本机」，
            // 区别全在异常类型和消息里（Connection refused / Permission denied / timeout）。
            lastConnectError = "${e.javaClass.simpleName}（${e.message ?: "无消息"}）"
            socket.close()
            null
        }
    }

    /** 在连好的 [socket] 上握手认证、跑命令。不关 [socket]。 */
    private fun runOn(socket: Socket, keys: KeyPair, command: String, mayAsk: Boolean, handshakeMillis: Int): String? =
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = handshakeMillis
            val client = AdbClient(BufferedInputStream(socket.getInputStream()), socket.getOutputStream(), keys, ADB_KEY_COMMENT)
            when (client.connect(mayAsk)) {
                AdbClient.Access.READY -> {
                    socket.soTimeout = COMMAND_TIMEOUT_MS
                    client.shell(command)
                }
                AdbClient.Access.NOT_APPROVED -> {
                    Log.i(tag, "车机还没授权这个应用调试")
                    fail(AdbSwitchResult.NOT_APPROVED)
                }
                AdbClient.Access.TLS_ONLY -> {
                    Log.i(tag, "车机只接受无线调试（TLS），这条路走不通")
                    fail(AdbSwitchResult.TLS_ONLY)
                }
                // 0.3.38：以前这里是静默 null，日志里看不出握手是怎么失败的。
                AdbClient.Access.FAILED -> {
                    Log.i(tag, "车机 ADB 握手没通过（钥匙没被接受，也没弹授权框）")
                    fail(AdbSwitchResult.HANDSHAKE_REJECTED)
                }
            }
        } catch (e: IOException) {
            Log.w(tag, "车机 ADB 跑命令出错：${e.javaClass.simpleName}")
            fail(AdbSwitchResult.FAILED)
        }

    private companion object {
        const val LOCALHOST = "127.0.0.1"
        const val PORT = 5555
        const val CONNECT_TIMEOUT_MS = 2_000
        const val HANDSHAKE_TIMEOUT_MS = 8_000

        /** 请求授权时，发出公钥后在原连接上等这么久（车机已经认这把钥匙时直接就在这条连接上跑）。 */
        const val OFFER_WAIT_MS = 3_000
        const val APPROVAL_TIMEOUT_MS = 60_000
        const val APPROVAL_POLL_MS = 2_000L

        /** 小程序 12 秒内自己退出，这里多留一些启动时间。 */
        const val COMMAND_TIMEOUT_MS = 20_000
    }
}
