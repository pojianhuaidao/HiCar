package com.pojianhuaidao.hc.platform.wifi

/**
 * 以 shell 身份（车机本机的网络 ADB：`127.0.0.1:5555`，由应用自己的 ADB 钥匙认证）读到的热点信息。
 *
 * 为什么需要这一层：安卓 11 起普通应用既读不到系统热点配置（`NETWORK_SETTINGS` 签名权限），也读不到网卡 MAC
 * （`WifiInfo` / `NetworkInterface` 都给 `02:00:00:00:00:00`，`/sys/class/net` 下各网卡的 `address` 对应用域 `permission denied`）。
 * 而 `shell` 身份两样都能读：`IWifiManager.getSoftApConfiguration()` 不报权限错，`/sys/class/net/<网卡>/address`
 * 也能直接读。车机本机的网络 ADB 默认开着（`init` 里 `setprop service.adb.tcp.port 5555`），所以这条路不 root 也能走。
 *
 * 只读，不改车机的任何设置；热点名和密码不打日志（[toString] 只写有/没有）。
 */
class ShellHotspot(
    val networkName: String? = null,
    val passphrase: String? = null,
    val bssid: String? = null,
    val interfaceName: String? = null,
    val band: WifiBand? = null,
    /** 系统热点配置里的信道：0 = 由系统挑（或者读不到）。信道比频段字段可靠，报频率时用它换算。 */
    val channel: Int = 0,
    /** 读到的通道（系统热点接口、热点配置文件、网卡、`dumpsys`），日志用。 */
    val source: String = "",
    /**
     * 系统热点配置里的加密方式编号（0 开放、1 WPA2、2 WPA2/WPA3 混合、3 只 WPA3、4/5 增强型开放）。
     *
     * null = 读不到。连接串只带一个 WPA2 口令，所以「只开了 WPA3」这件事必须如实报出来（[HotspotSecurity.WPA3_ONLY]）：
     * 2026-12 实车日志里手机一直没关联进热点，先要排除的就是它。
     */
    val securityType: Int? = null,
    /** shell 身份读到的关联站点 MAC（手机真连上热点就会有）：判定「手机到底有没有连上」的直接证据。 */
    val stations: List<String> = emptyList(),
    /** 关联站点是怎么读到的（`iw`、`debugfs`、`-` 表示没读到）。 */
    val stationSource: String = "",
    /**
     * 系统软热点**实际**开着的频率，单位 MHz；0 = 没读到。
     *
     * 与 [channel] 的区别是这条最重要的一条：`channel` 是系统热点配置里写的那个，车机开热点时会自己挑频段。
     * 2026-12 实车：配置第 3 信道（2422 MHz），系统实际开在 5180 MHz（36 信道）。连接串按配置信道写 2.4 GHz，
     * 手机就去找一个开在 5 GHz 的网，一直不上来。实时值来自 `dumpsys wifi` 的 `SoftApInfo`，下标写成 `live` 前缀。
     */
    val liveFrequencyMhz: Int = 0,
    /** 系统软热点实时的 BSSID（`SoftApInfo` 里那个），没读到 null。 */
    val liveBssid: String? = null,
    /** 系统报的最近一次热点状态变化后的客户端数：-1 = 没读到、0 = 一个都没有、>0 = 有手机连在热点上。 */
    val liveClients: Int = -1,
    /** 实时状态是怎么读到的（`dumpsys`、`-` 表示没读到）。 */
    val liveSource: String = "",
    /**
     * 热点网卡上的内核邻居（`ip neigh show dev <网卡>`），一条 `IP(打码 MAC,状态)`。
     *
     * 关联站点读不到时，这是判断「手机有没有真的进这张网」唯一的硬证词：有 REACHABLE / STALE 条目说明那个地址
     * 确实在这张网里发过包（走完 DHCP 才会有）。空列表表示没读到或这张网卡上确实还没有条目。
     */
    val neighbors: List<String> = emptyList(),
) {
    /** 什么都没读到。 */
    val isEmpty: Boolean get() = networkName == null && bssid == null && liveFrequencyMhz == 0

    override fun toString(): String = buildString {
        append("ShellHotspot(")
        append(source.ifEmpty { "未知通道" })
        append("，名称").append(if (networkName == null) "没有" else "有")
        append("，口令").append(if (passphrase.isNullOrEmpty()) "没有" else "有")
        append("，BSSID ").append(MacText.mask(bssid))
        interfaceName?.let { append("，网卡 ").append(it) }
        band?.let { append("，").append(it.label) }
        if (channel > 0) append("，第 ").append(channel).append(" 信道")
        if (liveFrequencyMhz > 0) append("，系统实际 ").append(liveFrequencyMhz).append(" MHz")
        if (liveClients >= 0) append("，热点上 ").append(liveClients).append(" 个客户端")
        append("，加密 ").append(LocalHotspotRules.securityOf(securityType).label)
        append("，关联站点 ").append(if (stations.isEmpty()) "没读到" else "${stations.size} 个（${stationSource}）")
        append("，邻居 ").append(if (neighbors.isEmpty()) "没读到" else neighbors.joinToString("、"))
        append(")")
    }
}

/**
 * shell 身份读热点信息的来源。实现在 `app` 模块（经本机网络 ADB 跑 [ShellHotspotProbe] 那个小程序），
 * 平台层只管用；没装实现（例如单元测试、或车主关掉了这条路）就是 null，一切照旧走原来的通道。
 */
interface ShellHotspotSource {
    /** 最近一次读到的结果，不阻塞（热点就绪要得急，不能在等 ADB 上卡住连接）。 */
    fun cached(): ShellHotspot?

    /** 现在读一次（会阻塞，几秒；车机还没授权时可能更久）。读不到返回 null。 */
    fun read(): ShellHotspot?

    /** 后台读一次更新 [cached]；已经在读就不重复起。 */
    fun prefetch() = Unit

    /**
     * 现读一次，并**允许车机弹「允许调试吗」**把这份授权给本应用（0.3.37 起车主已明确可以授权）。
     *
     * 只有车主在场、亲手触发的路径才调它（进设置页、点开始连接、导出诊断）；开机自动、后台预热一律走静默的
     * [read]，绝不能把授权框甩到车主脸上。会阻塞到车主点完或超时（默认实现里约 60 秒），**只能在后台线程调**。
     * 车主点了「拒绝」也算一次结果，返回 null，由实现方记下来别反复弹。
     */
    fun readAskingApproval(): ShellHotspot? = read()

    /**
     * 上一次读热点失败的原因，人话版（0.3.50 起）。
     *
     * 读不到热点时界面直接拿它说话：是 5555 端口没通（车机重启后「远程调试」被固件关掉）、还是钥匙没被认可、
     * 还是车机只收 TLS。为 null 表示上次没失败、或实现方不上报。
     */
    fun failureHint(): String? = null
}

/** 进程内唯一的 shell 读取来源，由 `HiCarApp` 在启动时装上。 */
object ShellHotspotHolder {
    @Volatile
    var source: ShellHotspotSource? = null

    /** 不阻塞地取最近一次结果；没装来源就是 null。 */
    fun cached(): ShellHotspot? = source?.cached()

    /** 上一次读热点失败的原因（人话版）；没失败过为 null。 */
    fun failureHint(): String? = source?.failureHint()
}
