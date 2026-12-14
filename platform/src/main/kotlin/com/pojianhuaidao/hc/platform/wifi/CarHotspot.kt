package com.pojianhuaidao.hc.platform.wifi

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock

/**
 * 车机自带热点：名称、密码、频段（设置里填的，或从车机系统里读到的），以及车主在设置页手填的 BSSID、信道。
 *
 * [manualBssid]、[manualChannel] 只作保底：系统回报了真实的 BSSID / 频率就用系统的，系统报不出来才用这两个
 * （2026-11 实测：车机热点的 BSSID 是本地管理地址，重开热点不变，但恢复出厂会重生成）。toString 不含名称和密码，
 * BSSID 只说填没填。
 */
class CarHotspotSettings(
    val networkName: String,
    val passphrase: String,
    val band: WifiBand,
    val manualBssid: String? = null,
    val manualChannel: Int = 0,
    /** 系统热点配置里读到的信道（0 = 读不到或由系统挑）：推测报给手机的频率时用它换算，比频段字段准。 */
    val autoChannel: Int = 0,
) {
    override fun toString() =
        "CarHotspotSettings(${band.label}，BSSID ${if (manualBssid != null) "手填" else "未填"}，" +
            "信道 ${if (manualChannel > 0) manualChannel else "未填"}" +
            "，系统信道 ${if (autoChannel > 0) autoChannel else "未读到"}，网络名与密码不显示)"
}

/**
 * 替车主打开、关掉车机自带热点（可选，应用层经车机本机的 ADB 实现）。在 [CarHotspot] 的工作线程上调用。
 */
interface CarHotspotSwitch {
    /** 热点没开着就打开，等它开好（阻塞几秒）。开好了或本来就开着返回 null，否则返回没打开的原因（一句话，给车主看）。 */
    fun open(): String?

    /** 关掉 [open] 打开的热点；不是这次打开的什么都不做。不阻塞。 */
    fun close()
}

/**
 * 把车机系统热点按它自己保存的配置重开一次（可选，应用层经车机本机的 ADB 实现）。在 [CarHotspot] 的工作线程上调用。
 *
 * 2026-12 实车：手机拿到连接串后约 20 秒关蓝牙、始终没连上热点，热点配置却可能是很久以前车主设的，
 * 加密方式、隐藏标记都看不见。重开一次不换名字也不换口令，只为把「下发的配置」和「系统此刻广播的」对齐。
 */
interface CarHotspotRebuild {
    /** 重开成功返回 null；没重开成返回一句话原因（给车主看）。阻塞几秒，不能删配置、不能改名称和口令。 */
    fun rebuild(): String?
}

/**
 * 用车机自带的热点（车主在车机设置里打开；名称和密码没在 HiCar 里填时，直接从车机系统里读）给手机加入，不开本地热点。
 * 用法同 [LocalHotspotHandle]。
 *
 * 普通应用开不了、也读不到系统的热点配置，所以：
 * - 热点要车主自己先开着，或者给了 [switch]（设置里打开了「自动打开车机热点」）由它先打开。[start] 后在 [FIND_WAIT_MS]
 *   内找开着的热点网卡（[LocalHotspotRules.pickInterface]，优先认打开前后新出现的地址），找不到就明说；
 * - 给了 [rebuild]（设置里打开了「连接前重开一次车机热点」，与 [switch] 互不影响）就在找网卡之前让系统把热点按原配置重开
 *   一次：关一次再开一次，名称、口令、加密都不改。重开失败只记日志，照样按现在开着的热点往下找，不中断这次连接；
 * - 名称、密码用 [CarHotspotSettings] 里的（设置里填的，或从车机系统读到的）；
 * - BSSID 和频率**只下发系统真值**，推测值一律不写进连接串：BSSID 只用系统回报（[HotspotInfoWatcher]）、本机 ADB
 *   （shell 身份）读到的网卡地址、设置页手填（[CarHotspotSettings.manualBssid]），或用系统扫描里唯一那个同名热点的 MAC；
 *   频率只用本机 ADB 读到的信道、系统回报、设置页手填的信道（[CarHotspotSettings.manualChannel]）、系统扫描实测，
 *   或系统热点配置里明确写出的信道。
 *   （2026-12 实测：把 IPv6 反推出来的本地管理地址当 BSSID 下发，手机照着定向关联，一直转圈连不上。）
 *   网卡找到后再给 [TRUTH_WAIT_MS] 等系统回报，等不到就报 [LocalHotspotEvents.onFailed]，不拿占位值硬发。
 * - 车主自己开的热点 [stop] 不关；[switch] 打开的由它在 [stop] 时关掉。开着期间每 [WATCH_MS] 看一次网卡上的地址还在不在，
 *   没了报 [LocalHotspotEvents.onLost]。
 *
 * 车机自带热点能开在 5 GHz（本地热点在不少车机上只能 2.4 GHz），开着时系统不扫描 WiFi，投屏不容易被打断。
 * 线程：自己的工作线程；[LocalHotspotEvents] 在这条线程上回调。
 */
class CarHotspot(
    context: Context,
    private val settings: CarHotspotSettings,
    private val events: LocalHotspotEvents,
    private val switch: CarHotspotSwitch? = null,
    private val rebuild: CarHotspotRebuild? = null,
    private val log: (String) -> Unit,
) : LocalHotspotHandle {
    private val app: Context = context.applicationContext ?: context
    private val thread = HandlerThread("HiCar-CarHotspot").also { it.start() }
    private val handler = Handler(thread.looper)

    // 以下只在工作线程上访问。
    private var stopped = false
    private var deadline = 0L
    private var ready: LocalHotspot? = null

    /** 等系统回报真实 BSSID/频率的期限（[find] 第一次找到热点网卡时开始算）；0 表示还没开始算。 */
    private var truthDeadline = 0L

    /** 为等系统真值重试了几次：只用来控制日志和扫描频次。 */
    private var truthWaits = 0

    /** 上次让 shell 通道后台读热点信息的时间（[now] 的时钟）；两秒内不重复起，免得每 [POLL_MS] 都打一次 ADB。 */
    private var shellPrefetchAt = 0L

    /** [watch] 调了几次：每 [WATCH_PROBE_EVERY] 次打一次热点复盘。 */
    private var watchTicks = 0

    /** 上一次让 shell 通道去读关联站点的时间：等手机加入期间按 [STATION_READ_MS] 节流，别把 ADB 打满。 */
    private var stationReadAt = 0L

    /** 系统回报热点真实 BSSID/频率的回调（车机自带热点由系统 Tethering 管，要 registerSoftApCallback）。 */
    private val infoWatcher: HotspotInfoWatcher? = (app.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
        ?.let { manager -> HotspotInfoWatcher(manager, { command -> handler.post(command) }, { log("车机热点：$it") }) }

    /** 自动打开前的网卡快照：打开后新出现的地址最像热点。 */
    private var before: Map<String, Set<String>> = emptyMap()

    /** 自动打开没成功的原因（车主也可能自己开着，所以先照样找）。 */
    private var switchFailure: String? = null
    private val find = Runnable { find() }
    private val watch = Runnable { watch() }

    override fun start() {
        handler.post {
            log("用车机自带热点（$settings）：${if (switch != null) "没开着就自动打开，再" else ""}${if (rebuild != null) "连接前按原配置重开一次，再" else ""}找开着的热点网卡")
            switch?.let { open(it) }
            if (stopped) return@post
            // 认证已经过了、连接串还没发：这时重开一次热点，代价最小，也保证下发的就是此刻真正广播的。
            rebuild?.let { rebuild(it) }
            if (stopped) return@post
            deadline = now() + FIND_WAIT_MS
            find()
        }
    }

    /** 停止并退出工作线程；自动打开的热点关掉。没找到热点、热点丢了时自己已经置了 [stopped]，这里照样要退线程。 */
    override fun stop() {
        handler.post {
            stopped = true
            handler.removeCallbacksAndMessages(null)
            HotspotProbe.forgetPhoneMac()
            switch?.close()
            thread.quitSafely()
        }
    }

    private fun open(switch: CarHotspotSwitch) {
        before = InterfaceAddresses.ipv4Snapshot()
        switchFailure = switch.open()
        switchFailure?.let { log("没能自动打开车机热点：$it；车主也可能自己开着，照样找") }
    }

    /**
     * 让系统热点按原配置重开一次：下发的名称、口令、加密方式就是此刻系统真正广播的那一份。
     *
     * 没重开成不终止会话——热点这时还开着，照旧往下找网卡，只在日志里如实说明「可能受配置与广播不一致影响」，
     * 免得车主看到「连不上」却查不到原因。重开成功后 BSSID、信道、客户端数全变了，缓存与打开前的网卡快照一并作废，
     * 否则会拿重开前的旧值当系统真值写进连接串。
     */
    private fun rebuild(rebuild: CarHotspotRebuild) {
        val began = now()
        val failure = rebuild.rebuild()
        val spent = now() - began
        if (failure != null) {
            log("没重开热点（$failure；耗时 $spent ms）：接着按现在开着的热点走")
            return
        }
        log("已按原配置重开热点（耗时 $spent ms）：下发的名称与口令就是此刻系统广播的")
        shellPrefetchAt = 0
        truthDeadline = 0
        truthWaits = 0
        watchTicks = 0
        stationReadAt = 0
    }

    private fun find() {
        if (stopped || ready != null) return
        // 连接时只读 shell 通道的缓存，缓存过期（[ShellHotspotProbe] 里 5 分钟）或进程刚起来就是空的，
        // 那时 BSSID 和信道都没得用。所以每次找热点都先让它在后台读一次，读到了下一轮就用上。
        prefetchShell()
        val picked = LocalHotspotRules.pickInterface(before, InterfaceAddresses.ipv4Snapshot(), stationIpv4())
        if (picked == null) {
            if (now() < deadline) {
                handler.postDelayed(find, POLL_MS)
                return
            }
            stopped = true
            val why = switchFailure?.let { "自动打开没成功（$it），" } ?: ""
            events.onFailed("没找到车机自带热点：${why}请先在车机设置里打开热点，再连接（等了 ${FIND_WAIT_MS / 1000} 秒）")
            return
        }
        val (iface, ip) = picked
        // 热点网卡找到了，从这里开始算等系统回报真值的时限。
        if (truthDeadline == 0L) truthDeadline = now() + TRUTH_WAIT_MS
        // 先问系统要这个热点的真实 BSSID 和频率：车机热点是系统（Tethering）开的，SoftApCallback 挂上就会立刻
        // 回一次当前热点信息。这是最可靠的真值来源——不是网卡硬件地址、也不是按频段挑的常用信道。
        val reported = systemHotspotInfo()
        val hardware = InterfaceAddresses.hardwareAddress(iface)
        val hardwareText = MacText.of(hardware) ?: InterfaceAddresses.hardwareAddressText(iface)
        val linkLocal = InterfaceAddresses.linkLocalMac(iface)
        // 网卡硬件地址和 IPv6 反推只用来记日志、交叉核对，不写进连接串：热点运行时的 BSSID 常是系统随机生成的
        // 本地管理地址（本地管理位为 1），与网卡静态 MAC 不同，拿它当 BSSID 下发，手机会照着去关联一个不存在的 AP。
        InterfaceAddresses.crossCheck(hardwareText, linkLocal)?.let(log)
        // BSSID 的真值顺序：本机 ADB（shell 身份）读到的网卡地址 > 系统回报 > 设置页手填。
        // shell 身份也是「系统真值」：普通应用读网卡 MAC 一律给 02:00:00:00:00:00。三者都没有就是没有真值。
        val manualBssid = settings.manualBssid
        val shellHotspot = ShellHotspotHolder.cached()
        val shellBssid = shellHotspot?.bssid ?: shellHotspot?.liveBssid
        var bssidPick: Pair<String, HotspotMacSource>? = when {
            shellBssid != null -> shellBssid to HotspotMacSource.SHELL
            reported.bssid != null -> reported.bssid to HotspotMacSource.REPORTED
            manualBssid != null -> manualBssid to HotspotMacSource.MANUAL
            else -> null
        }
        val manualFrequency = LocalHotspotRules.frequencyOfManualChannel(settings.manualChannel) ?: 0
        // 系统热点的实时频率（dumpsys 的 SoftApInfo）排第一：它是「热点现在真正开在哪个频率」的唯一真值。
        // 配置信道会骗人：2026-12 实车配置写第 3 信道（2422 MHz），系统实际开在 5180 MHz，按配置下发手机永远连不上。
        val liveFrequency = shellHotspot?.liveFrequencyMhz ?: 0
        // shell 身份读到的信道是系统热点配置里的信道，只有实时值读不到时才用它换算。
        val shellFrequency = shellHotspot?.let { hotspot ->
            val band = LocalHotspotRules.bandOfReported(hotspot.channel, null) ?: hotspot.band
            if (band == null) null else LocalHotspotRules.frequencyOf(hotspot.channel, band)
        } ?: 0
        // 频率的真值顺序：系统热点实时频率 > 本机 ADB 读到的配置信道 > 系统回报的真实频率 > 设置页手填的信道。
        var frequencyPick: Pair<Int, HotspotFrequencySource>? = when {
            liveFrequency > 0 -> liveFrequency to HotspotFrequencySource.LIVE
            shellFrequency > 0 -> shellFrequency to HotspotFrequencySource.SHELL
            reported.frequencyMhz > 0 -> reported.frequencyMhz to HotspotFrequencySource.REPORTED
            manualFrequency > 0 -> manualFrequency to HotspotFrequencySource.MANUAL
            else -> null
        }
        // 系统不回报时退一步看系统扫描里的同名热点：扫到的那条是实测，不是推测，BSSID 和频率都能用。
        // 扫描本身要几百毫秒到几秒，不用每轮重试都扫：第一轮和之后每 [TRUTH_LOG_EVERY] 轮各扫一次。
        var measured: HotspotProbe.MeasuredAp? = null
        val needScan = bssidPick == null || frequencyPick == null
        if (needScan && (truthWaits == 0 || truthWaits % TRUTH_LOG_EVERY == 0)) {
            measured = try {
                HotspotProbe.measuredAp(app, settings.networkName, bssidPick?.first ?: "")
            } catch (e: Throwable) {
                log("扫描同名热点没能做完（${e.message ?: e.javaClass.simpleName}）")
                null
            }
            if (measured != null) {
                if (bssidPick == null) bssidPick = measured.bssid to HotspotMacSource.REPORTED
                if (frequencyPick == null) frequencyPick = measured.frequencyMhz to HotspotFrequencySource.REPORTED
            }
        }
        if (frequencyPick == null) {
            // 系统热点配置里明确写出的信道（[HotspotFrequencySource.verified]）也算真值；按频段挑的常用信道是推测，不下发。
            val (configured, configuredSource) = LocalHotspotRules.estimateFrequency(HotspotBandHint(settings.band, settings.autoChannel))
            if (configuredSource.verified && configured > 0) frequencyPick = configured to configuredSource
        }
        val bssidTruth = bssidPick
        val frequencyTruth = frequencyPick
        if (bssidTruth == null || frequencyTruth == null) {
            // 一个真值都没有：不下发推测值。错的 BSSID 会让手机定向关联到不存在的 AP，一直转圈（2026-12 实车）。
            val missing = listOfNotNull(
                if (bssidTruth == null) "BSSID" else null,
                if (frequencyTruth == null) "频率" else null,
            ).joinToString("和")
            val why = reported.missingReason ?: "原因不明"
            if (now() < truthDeadline) {
                // 真要等真值时再让 shell 通道读一次：进 [find] 时那次可能还没从 ADB 回来，或者刚好读失败了。
                // 只在这一轮触发（之后 [truthWaits] 就大于 0），通道正在读时它自己不会重复起。
                if (truthWaits == 0) ShellHotspotHolder.source?.prefetch()
                if (truthWaits == 0 || truthWaits % TRUTH_LOG_EVERY == 0) {
                    log("热点网卡找到了，但系统还没回报热点$missing（$why）：不下发推测值，继续等（最多 ${TRUTH_WAIT_MS / 1000} 秒）")
                }
                truthWaits++
                handler.postDelayed(find, POLL_MS)
                return
            }
            stopped = true
            events.onFailed(
                "拿不到车机热点的真实$missing（$why）：连接串不发推测值，发了手机也认不出这个热点。" +
                    "请在设置页手填热点 BSSID 和信道，或重开车机热点后再连",
            )
            return
        }
        val bssid = bssidTruth.first
        val macSource = bssidTruth.second
        val frequency = frequencyTruth.first
        val frequencySource = frequencyTruth.second
        log(
            "热点网卡 $iface（$ip）：硬件地址 ${MacText.mask(hardwareText ?: "读不到")}，" +
                "由 IPv6 链路本地地址反推 ${MacText.mask(linkLocal ?: "推不出")}（这两个只记日志，不当 BSSID 下发）；" +
                "BSSID 用 ${macSource.label}",
        )
        if (reported.bssid != null) {
            log("系统回报热点 BSSID ${MacText.mask(reported.bssid)}" + if (hardwareText != null && !reported.bssid.equals(hardwareText, ignoreCase = true)) "，与网卡硬件地址不同：连接串里用系统回报的这个" else "，与网卡硬件地址一致")
        } else if (macSource == HotspotMacSource.REPORTED && measured != null) {
            log("系统回报里没有 BSSID（${reported.missingReason ?: "原因不明"}）：用系统扫描到的同名热点 MAC ${MacText.mask(measured.bssid)} 下发")
        } else {
            log("系统没给热点 BSSID（${reported.missingReason ?: "原因不明"}）：连接串用 ${macSource.label}" + if (macSource == HotspotMacSource.MANUAL) "，设置页手填的值生效" else "")
        }
        if (frequencySource == HotspotFrequencySource.LIVE) {
            // 实时值和配置信道不一致是常态（配置写第 3 信道、系统开在 5180），把两边都写清楚，别让人以为日志自相矛盾。
            log(
                "系统热点实时频率 $frequency MHz（信道 ${channelOf(frequency)}）：连接串按这个值下发" +
                    if (reported.frequencyMhz > 0 && reported.frequencyMhz != frequency) {
                        "；系统回调报的是 ${reported.frequencyMhz} MHz，以系统热点的实际值为准"
                    } else {
                        ""
                    },
            )
        } else if (reported.frequencyMhz > 0) {
            log("系统回报热点频率 ${reported.frequencyMhz} MHz（信道 ${channelOf(reported.frequencyMhz)}）")
        } else if (frequencySource == HotspotFrequencySource.MANUAL) {
            log("系统没给热点频率：按设置页手填的信道 ${settings.manualChannel} 报 $frequency MHz")
        } else if (measured != null && measured.frequencyMhz == frequency) {
            log("系统没给热点频率：用系统扫描到的同名热点频率 $frequency MHz（信道 ${channelOf(frequency)}）")
        } else {
            log("系统没给热点频率：用${frequencySource.label} $frequency MHz（信道 ${channelOf(frequency)}）")
        }
        val security = securityTruth(ShellHotspotHolder.cached())
        val hotspot = LocalHotspot(
            ip, settings.networkName, bssid, settings.passphrase, frequency, iface, macSource, frequencySource, security,
        )
        ready = hotspot
        log("车机自带热点就绪：$hotspot；频率：${frequencySource.label}")
        if (security != HotspotSecurity.OK) log("热点加密不是 WPA2/WPA3 混合（${security.label}）：连接串里只有一个 WPA2 口令，手机可能连不上这个热点")
        probe(hotspot)
        events.onReady(hotspot)
        handler.postDelayed(watch, WATCH_MS)
    }

    private fun watch() {
        val current = ready ?: return
        if (stopped) return
        val addresses = InterfaceAddresses.ipv4Snapshot()[current.interfaceName].orEmpty()
        if (current.localIp !in addresses) {
            stopped = true
            events.onLost("车机自带热点关了（网卡 ${current.interfaceName} 上没有地址了）")
            return
        }
        // 等手机加入、连端口这段时间里复查一次：手机有没有出现在热点上，日志进诊断包。
        // 手机加入的头半分钟每 2 秒看一次（要看它到底有没有出现、第几秒出现），之后每 10 秒一次，别刷满日志。
        watchTicks++
        // 关联站点只有 shell 通道读得到（应用域读不到）：每 [STATION_READ_MS] 让它异步读一次，
        // 这几次复盘用的是最近一次读到的结果，读的过程不占这一个线程。
        val nowAt = now()
        if (nowAt - stationReadAt >= STATION_READ_MS) {
            stationReadAt = nowAt
            ShellHotspotHolder.source?.prefetch()
        }
        if (watchTicks <= FAST_PROBE_TICKS || watchTicks % WATCH_PROBE_EVERY == 0) {
            val shell = ShellHotspotHolder.cached()
            val line = try {
                HotspotProbe.joinFact(
                    current.interfaceName,
                    shell?.stations.orEmpty(),
                    shell?.stationSource ?: "-",
                    shell?.liveClients ?: -1,
                    shell?.neighbors.orEmpty(),
                )
            } catch (e: Throwable) {
                "热点复盘没能做完（${e.message ?: e.javaClass.simpleName}）"
            }
            log(line)
        }
        handler.postDelayed(watch, WATCH_MS)
    }

    /** 就绪时做一次只读自检：每一行都进 logcat，随诊断包导出。 */
    private fun probe(hotspot: LocalHotspot) {
        val lines = try {
            HotspotProbe.report(
                app,
                hotspot.interfaceName,
                hotspot.networkName,
                hotspot.bssid,
                hotspot.frequencyMhz,
                hotspot.bssidSource,
                hotspot.frequencySource,
            )
        } catch (e: Throwable) {
            listOf("热点自检没能做完（${e.message ?: e.javaClass.simpleName}）")
        }
        lines.forEach(log)
    }

    /** 车机作为终端连着别的 WiFi 时的 IPv4：选热点网卡时排除它。 */
    @Suppress("DEPRECATION")
    private fun stationIpv4(): String? = try {
        val ip = (app.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.connectionInfo?.ipAddress ?: 0
        if (ip == 0) null else "${ip and 0xFF}.${ip ushr 8 and 0xFF}.${ip ushr 16 and 0xFF}.${ip ushr 24 and 0xFF}"
    } catch (e: RuntimeException) {
        null
    }

    /**
     * 连接串里只能带一个 WPA2 口令，热点加密方式直接决定手机连不连得上：shell 读到就如实报（只开 WPA3 必须让车主看见），
     * 读不到就按 [HotspotSecurity.OK]（WPA2 / WPA2+WPA3 混合）走——不因为读不到就拒绝连接。
     */
    private fun securityTruth(shell: ShellHotspot?): HotspotSecurity {
        val type = shell?.securityType ?: return HotspotSecurity.OK
        val security = LocalHotspotRules.securityOf(type)
        return if (security == HotspotSecurity.UNKNOWN) HotspotSecurity.OK else security
    }

    private fun now() = SystemClock.elapsedRealtime()

    /**
     * 让 shell 通道在后台读一次热点信息（不阻塞，读到的下次 [find] 就能用）。
     *
     * 两秒内不重复起：找热点是每 [POLL_MS] 轮一次，真让每一轮都打一次 ADB，等真值的几秒里会连着起好几次读取。
     * 通道自己也有「正在读就不重复起」的保护，这里只是再压一层。
     */
    private fun prefetchShell() {
        val at = now()
        if (at - shellPrefetchAt < SHELL_PREFETCH_GAP_MS) return
        shellPrefetchAt = at
        ShellHotspotHolder.source?.prefetch()
    }

    /**
     * 向系统要车机热点的真实信息（BSSID、频率）。挂上回调后系统会立刻把当前热点信息送一遍，
     * 所以这里最多等 [SYSTEM_INFO_WAIT_MS]。系统不给就返回只有原因的结果，调用方据此在日志里如实标出哪个字段没有系统真值。
     */
    private fun systemHotspotInfo(): ReportedHotspotInfo {
        val watcher = infoWatcher ?: return ReportedHotspotInfo(null, 0, "拿不到 WifiManager")
        watcher.reset()
        watcher.register()
        if (!watcher.registered) return ReportedHotspotInfo(null, 0, "系统不给挂热点信息回调（见上一行回调日志）")
        watcher.awaitInfo(SYSTEM_INFO_WAIT_MS)
        val bssid = watcher.bssid?.let { MacText.normalize(it) }
        val frequency = watcher.frequencyMhz
        if (bssid == null && frequency <= 0) {
            return ReportedHotspotInfo(null, 0, "回调挂上了，但 ${SYSTEM_INFO_WAIT_MS} 毫秒内系统没回报")
        }
        return ReportedHotspotInfo(bssid, frequency, null)
    }

    /** 频率换算信道号（2.4G 与 5G 两段）；算不出来给 0。 */
    private fun channelOf(frequencyMhz: Int): Int = when {
        frequencyMhz == 2484 -> 14
        frequencyMhz in 2412..2472 -> (frequencyMhz - 2407) / 5
        frequencyMhz in 5000..5900 -> (frequencyMhz - 5000) / 5
        else -> 0
    }

    /** 系统回报的热点真实信息；[missingReason] 是拿不到时给日志看的原因。 */
    private class ReportedHotspotInfo(val bssid: String?, val frequencyMhz: Int, val missingReason: String?)

    private companion object {
        /** 车主刚打开热点时网卡可能还没地址，最多等这么久。 */
        const val FIND_WAIT_MS = 5_000L
        const val POLL_MS = 500L
        const val WATCH_MS = 2_000L

        /** 等系统回报热点真实 BSSID/频率的时间（挂上回调后系统会立刻送一次，正常几十毫秒就到）。 */
        const val SYSTEM_INFO_WAIT_MS = 1_500L

        /** 热点网卡找到后最多再等这么久，等系统回报真实 BSSID/频率：等不到就报错，不下发推测值。 */
        const val TRUTH_WAIT_MS = 6_000L

        /** shell 通道两次后台读之间至少隔这么久：一次 ADB 往返要几秒，起太勤只会互相等。 */
        private const val SHELL_PREFETCH_GAP_MS = 2_000L

        /** 等手机加入期间，隔多久让 shell 通道读一次热点关联站点（读一次要一次 ADB 往返，别太勤）。 */
        private const val STATION_READ_MS = 6_000L

        /** 等真值时每重试这么多次打一行日志，别把日志刷满。 */
        private const val TRUTH_LOG_EVERY = 4

        /** 每复查这么多次（[WATCH_MS] × N）打一次热点复盘，别把日志刷满。 */
        private const val WATCH_PROBE_EVERY = 5

        /** 刚就绪的头半分钟（[WATCH_MS] × N ≈ 30 秒）每次都打复盘：要看手机第几秒出现、还是根本没出现。 */
        private const val FAST_PROBE_TICKS = 15
    }
}
