package com.pojianhuaidao.hc.wifi

import android.content.Context
import android.os.SystemClock
import android.util.Base64
// 用应用自己的日志（进诊断文件）：热点到底读没读到、授权弹没弹，车主导出的诊断里必须看得见。
import com.pojianhuaidao.hc.platform.log.Log
import com.pojianhuaidao.hc.platform.wifi.LocalHotspotRules
import com.pojianhuaidao.hc.platform.wifi.MacText
import com.pojianhuaidao.hc.platform.wifi.ShellHotspot
import com.pojianhuaidao.hc.platform.wifi.ShellHotspotSource
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

/**
 * 车机热点名称、密码、BSSID 的「本机 ADB（shell 身份）」来源：跑 [HotspotInfoMain] 那个小程序，把系统自己保存的
 * 热点配置读回来。
 *
 * 为什么非它不可：安卓 11 起，普通应用读系统热点配置直接被 `NETWORK_SETTINGS` 权限拦住，读网卡 MAC 又一律给
 * `02:00:00:00:00:00`，所以自动读热点名、自动填 BSSID 这两件事在新车机上「永远读不到」。shell 身份两样都能读，
 * 而车机本机的网络 ADB 默认开着，不需要 root。
 *
 * 结果缓存 [TTL_MS]：一次 ADB 往返要一两秒，连接流程等不起，所以热点的名称/密码/BSSID 都从缓存里取（[cached]），
 * 真正的读取放在后台（[prefetch] 或 [read]）。
 *
 * 授权策略（0.3.37 起）：车主已明确同意本应用向车机申请调试授权，所以分两条路——
 * [read] / [prefetch] 是静默通道，只用已经授权过的钥匙，车机没授权就返回缓存，绝不弹「允许调试吗」（开机自动、
 * 后台预热走这条，不能把授权框甩到车主脸上）；[readAskingApproval] 才会走 `ask=true`，让车机弹一次「允许调试吗」，
 * 车主点允许后本应用的钥匙写进车机的 `adb_keys`，此后静默通道也读得到了。车主点了拒绝就冷却
 * [NO_ASK_COOLDOWN_MS]，这段时间不再弹，免得连着上车连着弹。
 */
internal class ShellHotspotProbe(
    context: Context,
) : ShellHotspotSource {
    private val app = context.applicationContext
    private val shell by lazy { LocalAdbShell(app, TAG) }
    private val helper by lazy {
        AdbHelper(HotspotInfoMain::class.java.name, HotspotInfoMain.HEADER, setOf(HotspotInfoMain.READ))
    }
    private val executor by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "hicar-shell-hotspot").apply { isDaemon = true }
        }
    }

    /**
     * 上一次读热点失败的原因（[AdbSwitchResult]），界面和诊断文件直接拿它说话。
     * 0.3.50：以前只回 null，界面只能说「没开或没授权」；这里把端口没开 / 钥匙被拒 / 没点授权分开。
     */
    @Volatile
    private var lastReason: AdbSwitchResult? = null

    /** 上一次读热点为什么失败；读到过热点时为 null。 */
    fun lastFailureReason(): AdbSwitchResult? = lastReason

    /** 0.3.50：把上次失败原因翻译成给车主看的一句话（不带枚举名），界面直接用。 */
    override fun failureHint(): String? = lastReason?.accessAdvice(brief = true)

    private val lock = Any()
    private var latest: ShellHotspot? = null
    private var latestAt = 0L
    private var reading = false

    /** 上次申请调试授权被车主拒掉（或超时）的时刻；冷却期内不再弹「允许调试吗」。 */
    private var askRefusedAt = 0L

    override fun cached(): ShellHotspot? = synchronized(lock) {
        val value = latest ?: return null
        if (SystemClock.elapsedRealtime() - latestAt > TTL_MS) return null
        value
    }

    override fun prefetch() {
        synchronized(lock) {
            if (reading) return
            reading = true
        }
        executor.execute {
            try {
                read()
            } finally {
                synchronized(lock) { reading = false }
            }
        }
    }

    override fun read(): ShellHotspot? = probe(ask = false)

    /**
     * 现读一次，允许车机弹「允许调试吗」把授权给本应用。车主点了允许就一路读完并更新缓存；点了拒绝（或超时）
     * 记下时间，冷却期内再来只走静默通道，不重复弹窗。**阻塞**：最长等车机那边 60 秒，只能在后台线程调。
     */
    override fun readAskingApproval(): ShellHotspot? {
        synchronized(lock) {
            if (askRefusedAt != 0L && SystemClock.elapsedRealtime() - askRefusedAt < NO_ASK_COOLDOWN_MS) {
                Log.i(TAG, "上次申请调试授权没被允许，冷却中（${NO_ASK_COOLDOWN_MS / 60_000} 分钟内不再弹），这次只走静默通道")
                return cached()
            }
        }
        Log.i(TAG, "向车机申请调试授权读热点：车机会弹「允许调试吗」，请点允许（最多等 60 秒）")
        val startedAt = SystemClock.elapsedRealtime()
        val value = probe(ask = true)
        val spent = SystemClock.elapsedRealtime() - startedAt
        // 0.3.42：只有「真的弹了框、车主没点」才进冷却。毫秒级失败的冷却没有意义——那是 ADB 通道没打通，
        // 冷却期内不再申请，等于这台车整个上车过程都不可能再读到热点；不冷却，下次该申请还申请。
        synchronized(lock) {
            askRefusedAt = if (value == null && spent >= QUICK_FAIL_MS) SystemClock.elapsedRealtime() else 0L
        }
        // 0.3.42：以前失败一律报「车主没点允许、或超时、或车机不认钥匙」，把真实原因盖掉了。
        // 实测现场是 3 毫秒就返回——车机的网络 ADB 通道当场拒绝（端口没开 / 只接受无线调试 / 钥匙被拒），
        // 根本没有「等人点授权」这段等待，报成「没点允许」等于让车主去点一个不会出现的弹框。
        // 这里按耗时分流：毫秒级返回就是通道没打通，等满一段时间才是真的没点。
        when {
            value != null -> Log.i(TAG, "申请调试授权后读到热点（耗时 ${spent} ms）：本次授权已写进车机，往后静默通道也能读")
            spent < QUICK_FAIL_MS -> Log.i(
                TAG,
                "申请调试授权 ${spent} ms 就返回，没读到热点：车机 ADB 通道当场拒绝，不是等授权超时" +
                    "（真实原因看上面那行「网络 ADB 没开 / 还没授权这个应用调试 / 只接受无线调试（TLS）/ 握手没通过」，" +
                    "弹框根本没有出现）。本次用缓存：${cached()?.networkName ?: "无"}",
            )
            else -> Log.i(
                TAG,
                "申请调试授权等了 ${spent} ms 仍没读到热点：车主没点允许或点了拒绝，或等待期间车机把 ADB 端口关了。本次用缓存：${cached()?.networkName ?: "无"}",
            )
        }
        return value
    }

    /** 真正跑一次小程序。[ask] 为真时允许车机弹「允许调试吗」，并且会一直等到车主点完或超时。 */
    private fun probe(ask: Boolean): ShellHotspot? {
        val command = helper.line(app.applicationInfo.sourceDir, HotspotInfoMain.READ)
        val output = shell.output(command, ask)
        if (output == null) {
            val reason = shell.lastFailure ?: AdbSwitchResult.FAILED
            lastReason = reason
            Log.i(TAG, "读热点失败（${reason.name}）：${reason.accessAdvice()}")
            return cached()
        }
        val line = output.lineSequence().map { it.trim() }.firstOrNull { it.startsWith(HotspotInfoMain.HEADER + "|") }
        if (line == null) {
            Log.i(TAG, "小程序没给出热点信息（输出 ${output.length} 字节）")
            return cached()
        }
        val parts = line.split('|')
        lastReason = null
        if (parts.getOrNull(1) != "OK") {
            Log.i(TAG, "小程序没读到热点信息：${parts.getOrNull(1) ?: "?"}")
            return cached()
        }
        val fields = HashMap<String, String>(parts.size)
        for (index in 2 until parts.size) {
            val field = parts[index]
            val at = field.indexOf('=')
            if (at > 0) fields[field.substring(0, at)] = field.substring(at + 1)
        }
        val channel = fields["ch"]?.trim()?.toIntOrNull()?.takeIf { it > 0 } ?: 0
        val hotspot = ShellHotspot(
            networkName = decode(fields["ssid64"]),
            passphrase = decode(fields["pwd64"]),
            bssid = MacText.normalize(fields["bssid"]),
            interfaceName = fields["iface"]?.takeIf { it.isNotEmpty() && it != "-" },
            band = LocalHotspotRules.bandOfReported(channel, fields["band"]),
            channel = channel,
            source = fields["src"]?.takeIf { it.isNotEmpty() && it != "-" } ?: "未知通道",
            securityType = fields["sec"]?.trim()?.toIntOrNull(),
            stations = stationsOf(fields["sta"]),
            stationSource = fields["staSrc"]?.takeIf { it.isNotEmpty() && it != "-" } ?: "-",
            liveFrequencyMhz = fields["liveFreq"]?.trim()?.toIntOrNull()?.takeIf { it > 0 } ?: 0,
            liveBssid = fields["liveBssid"]?.takeIf { it.isNotEmpty() && it != "-" }?.let { MacText.normalize(it) },
            liveClients = fields["liveClients"]?.trim()?.toIntOrNull() ?: -1,
            liveSource = fields["liveSrc"]?.takeIf { it.isNotEmpty() && it != "-" } ?: "-",
            neighbors = neighborsOf(fields["neigh"]),
        )
        Log.i(TAG, "本机 ADB 读到热点信息：$hotspot")
        if (!hotspot.isEmpty) remember(hotspot)
        return if (hotspot.isEmpty) cached() else hotspot
    }

    /** 清掉缓存（车机热点改了名、或者要重新读一次时）。 */
    fun invalidate() {
        synchronized(lock) {
            latest = null
            latestAt = 0L
        }
    }

    private fun remember(hotspot: ShellHotspot) {
        synchronized(lock) {
            latest = hotspot
            latestAt = SystemClock.elapsedRealtime()
        }
    }

    /** 小程序给出的关联站点（逗号分隔的 MAC）；"-" 或空 → 空列表，表示没读到，不推断。 */
    private fun stationsOf(value: String?): List<String> =
        value?.split(',')?.mapNotNull { MacText.normalize(it) }?.filter { it.isNotEmpty() } ?: emptyList()

    /** 内核邻居表：`ip neigh` 的每条已经由 shell 侧写成 `IP(打码 MAC,状态)`，这里只按逗号拆开。 */
    private fun neighborsOf(value: String?): List<String> =
        value?.takeIf { it.isNotEmpty() && it != "-" }?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?: emptyList()

    private fun decode(value: String?): String? {
        val text = value?.takeIf { it.isNotEmpty() } ?: return null
        val bytes = runCatching { Base64.decode(text, Base64.NO_WRAP) }.getOrNull() ?: return null
        return String(bytes, StandardCharsets.UTF_8).takeIf { it.isNotEmpty() }
    }

    private companion object {
        const val TAG = "HiCar-HotspotShell"

        /** 缓存多久算过期：够覆盖一次上车连接，车主改完车机热点名也能在几分钟内生效。 */
        const val TTL_MS = 5 * 60_000L

        /** 申请授权被拒后多久不再弹「允许调试吗」：连着上车、连着重试时不重复骚扰车主。 */
        const val NO_ASK_COOLDOWN_MS = 10 * 60_000L

        /**
         * 0.3.42：一次「申请授权」耗时低于这个值，说明 ADB 通道连当拒绝，压根没进到「等人点授权」那一段。
         * 现场实测是 3 毫秒（20:39:49.xxx 发起 → 3 ms 后报失败），而真正弹框等待是秒级起步。
         */
        const val QUICK_FAIL_MS = 1_500L
    }
}
