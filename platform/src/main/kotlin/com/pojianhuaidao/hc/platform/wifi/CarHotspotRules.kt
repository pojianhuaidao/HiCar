package com.pojianhuaidao.hc.platform.wifi

// 车机自带热点（CarHotspot）用到的纯逻辑：从网卡快照里认出热点网卡、BSSID 与频率的取舍。
// 本文件不引用安卓类，由 JVM 单元测试覆盖；接到系统接口上见 CarHotspot。

/** 认热点网卡、定 BSSID 和频率的纯逻辑。 */
object CarHotspotRules {
    /** 推测用的 2.4 GHz 频率：第 6 信道。 */
    const val DEFAULT_2G_MHZ = 2437

    /** 推测用的 5 GHz 频率：第 149 信道（协商时手机端最常见的共同信道）。 */
    const val DEFAULT_5G_MHZ = 5745

    /** 不会是热点的网卡（回环、隧道、蜂窝、USB 共享、WiFi 直连、有线等），按名字前缀排除。 */
    private val EXCLUDED_PREFIXES = listOf(
        "lo", "tun", "ppp", "rmnet", "r_rmnet", "rev_rmnet", "ccmni", "rndis", "usb", "ncm", "p2p", "dummy",
        "ip6tnl", "ip_vti", "sit", "ifb", "bt-pan", "clat", "v4-", "veth", "eth", "bond", "radio", "epdg", "seth", "mhi",
    )

    /** 热点常用的网卡名前缀（最像热点的排前面）。 */
    private val AP_PREFIXES = listOf("ap", "softap", "swlan", "uap")
    private val WLAN_PREFIXES = listOf("wlan", "wifi", "wl")

    /**
     * 从网卡快照（网卡名 → 上面的 IPv4）里认出热点网卡和车机在上面的地址。
     *
     * 1. 优先找开热点后**新出现**的地址：单射频车机开热点时自己的 WiFi 会断，热点地址常常出现在同一块网卡上，
     *    只看网卡名分不出来；
     * 2. 新地址有好几个时按网卡名排：ap / softap / swlan / uap 开头的最像，其次 wlan / wifi，其余最后；
     * 3. 没有新地址（热点在快照之前就开着）：在名字最像热点的网卡里找；只有 wlan 一类网卡时，
     *    只在恰好一个地址的情况下用它（[wlanFallback] 为 false 时这一条先不用）。
     * 车机自己作为终端连着 WiFi 时的地址（[stationIp]）一律不算：能一边连 WiFi 一边开热点的车机上，
     * 这个地址可能恰好在这时出现，被当成热点地址（有车主在安卓 13 车机上遇到，手机连不上车机的端口）。
     *
     * 返回 网卡名 to 地址；认不出返回 null。
     */
    fun pickInterface(
        before: Map<String, Set<String>>,
        after: Map<String, Set<String>>,
        stationIp: String? = null,
        wlanFallback: Boolean = true,
    ): Pair<String, String>? {
        val fresh = ArrayList<Triple<Int, String, String>>()
        for ((name, addresses) in after) {
            val rank = rankOf(name) ?: continue
            val old = before[name].orEmpty()
            for (ip in addresses) if (ip !in old && ip != stationIp && usableIpv4(ip)) fresh += Triple(rank, name, ip)
        }
        best(fresh)?.let { return it }
        val existing = ArrayList<Triple<Int, String, String>>()
        for ((name, addresses) in after) {
            val rank = rankOf(name) ?: continue
            for (ip in addresses) if (ip != stationIp && usableIpv4(ip)) existing += Triple(rank, name, ip)
        }
        best(existing.filter { it.first == RANK_AP })?.let { return it }
        if (!wlanFallback) return null
        val wlan = existing.filter { it.first == RANK_WLAN }
        return if (wlan.size == 1) wlan[0].second to wlan[0].third else null
    }

    private fun best(list: List<Triple<Int, String, String>>): Pair<String, String>? =
        list.sortedWith(compareBy<Triple<Int, String, String>>({ it.first }, { it.second }, { it.third }))
            .firstOrNull()?.let { it.second to it.third }

    /** 网卡名的排序（小的更像热点）；不可能是热点的返回 null。 */
    internal fun rankOf(name: String): Int? {
        val n = name.lowercase()
        if (n.isEmpty() || EXCLUDED_PREFIXES.any { n.startsWith(it) }) return null
        return when {
            AP_PREFIXES.any { n.startsWith(it) } -> RANK_AP
            WLAN_PREFIXES.any { n.startsWith(it) } -> RANK_WLAN
            else -> RANK_OTHER
        }
    }

    /** 点分十进制、不是全 0、回环、链路本地、组播或广播的 IPv4。 */
    fun usableIpv4(text: String): Boolean {
        val parts = text.split('.')
        if (parts.size != 4) return false
        val bytes = parts.map { p -> if (p.isEmpty() || p.length > 3 || p.any { it !in '0'..'9' }) return false else p.toInt() }
        if (bytes.any { it > 255 }) return false
        val a = bytes[0]
        val b = bytes[1]
        return a != 0 && a != 127 && !(a == 169 && b == 254) && a < 224
    }

    /**
     * 报给手机的频率。普通应用读不到车机热点实际开在哪个信道（只有系统接口给得出），所以多数时候是推测：
     * - 提示里写明了信道（车机自带热点由车主选定频段，一般是 0 = 没指定）：用它；
     * - 只知道频段：2.4 GHz 报第 6 信道、5 GHz 报第 149 信道；
     * - 什么都不知道：按 2.4 GHz 第 6 信道。
     * 系统回报了实际频率（安卓 13 起的热点信息回调，[reportedMhz]，2.4 / 5 GHz 才算）就用它，不再推测。
     *
     * 频段对、信道不对时手机照样能找到网，只是慢两三秒；频段报错了没有实测。
     */
    fun estimateFrequency(hint: HotspotBandHint?, reportedMhz: Int = 0): Pair<Int, HotspotFrequencySource> {
        if (isWifiChannelFrequency(reportedMhz)) return reportedMhz to HotspotFrequencySource.REPORTED
        val band = hint?.band
        if (hint != null && band != null && hint.channel > 0) {
            val mhz = frequencyOf(hint.channel, band)
            if (mhz != null) return mhz to HotspotFrequencySource.CONFIGURED
        }
        return when (band) {
            WifiBand.GHZ_5 -> DEFAULT_5G_MHZ to HotspotFrequencySource.ASSUMED_BAND
            WifiBand.GHZ_2 -> DEFAULT_2G_MHZ to HotspotFrequencySource.ASSUMED_BAND
            null -> DEFAULT_2G_MHZ to HotspotFrequencySource.ASSUMED_DEFAULT
        }
    }

    /** 2.4 GHz 或 5 GHz 的信道中心频率（连接串只认这两个频段）。 */
    fun isWifiChannelFrequency(mhz: Int): Boolean = mhz == 2484 || (mhz in 2412..2472 && (mhz - 2407) % 5 == 0) ||
        (mhz in 5160..5885 && (mhz - 5000) % 5 == 0)

    /** 信道号在给定频段里的中心频率；不是该频段的信道返回 null。 */
    private fun frequencyOf(channel: Int, band: WifiBand): Int? = when (band) {
        WifiBand.GHZ_2 -> when (channel) {
            in 1..13 -> 2407 + 5 * channel
            14 -> 2484
            else -> null
        }
        WifiBand.GHZ_5 -> if (channel in 32..177) 5000 + 5 * channel else null
    }

    /**
     * 写进连接串的 BSSID：系统热点配置里给了就用（多数系统不给），其次系统回报的热点信息（安卓 13 起，[reportedBssid]），
     * 再次热点网卡的硬件地址（新系统对普通应用常常给不出），再次由热点网卡 IPv6 链路本地地址反推的（[linkLocalMac]）；
     * 都没有用占位值 [MacText.PLACEHOLDER]。
     * 有车主在安卓 13 车机上实测：手机按 BSSID 精确找网，占位值找不到。
     */
    fun pickBssid(
        configBssid: String?,
        interfaceMac: ByteArray?,
        reportedBssid: String? = null,
        linkLocalMac: String? = null,
    ): Pair<String, HotspotMacSource> {
        MacText.normalize(configBssid)?.let { return it to HotspotMacSource.CONFIG }
        MacText.normalize(reportedBssid)?.let { return it to HotspotMacSource.REPORTED }
        MacText.of(interfaceMac)?.let { return it to HotspotMacSource.INTERFACE }
        MacText.normalize(linkLocalMac)?.let { return it to HotspotMacSource.LINK_LOCAL }
        return MacText.PLACEHOLDER to HotspotMacSource.PLACEHOLDER
    }

    private const val RANK_AP = 0
    private const val RANK_WLAN = 1
    private const val RANK_OTHER = 2
}
