package com.pojianhuaidao.hc.platform.wifi

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.os.Build
import java.io.File
import java.security.MessageDigest

/**
 * 车机自带热点的只读自检：不改任何设置、不开不关热点，只为回答一个问题的不同分支——
 * 「手机没在时限内连上热点上的端口」到底是手机根本没加入这个 WiFi，还是加入后卡在地址或端口上。
 *
 * 查三件事，全部读不到就当没有（一律不抛异常）：
 * 1. 连接串里报给手机的名称和口令是不是"猜的"：只打长度、首末字符和 SHA-256 前 4 字节，
 *    车主可以拿它跟车机设置里显示的热点名对照，日志里不出现明文名称与口令。
 * 2. 热点网卡的内核状态（`/sys/class/net` 里的 flags / operstate / carrier）：内核不暴露 AP 模式位，
 *    只能看 UP、RUNNING 和有没有地址，用来排除"网卡没起来"这一类。
 * 3. `/proc/net/arp` 里这张网卡上的邻居：手机加入热点并拿到地址后才会出现条目，
 *    表里一直空空说明手机大概率没连上来；有条目则问题在 BSSID、端口或路由上。
 * 4. 系统缓存里的扫描结果：同名热点有几个、地址对不对得上、真实频率是多少。自己开着热点时
 *    系统常常不扫描，这时只能报"扫不到"，不做任何猜测。
 */
object HotspotProbe {

    /** 扫描到的一条 AP 里只留判断需要的字段。 */
    class MeasuredAp(val bssid: String, val frequencyMhz: Int, val level: Int)

    /** 名称/口令的指纹：长度、首末字符、SHA-256 前 4 字节（8 位十六进制）。空串返回「空」。 */
    fun nameFact(text: String): String {
        if (text.isEmpty()) return "空"
        return "长度 ${text.length}，首字「${text.first()}」，末字「${text.last()}」，指纹 ${digest(text)}"
    }

    /** SHA-256 前 4 字节的十六进制，日志里代替明文。 */
    fun digest(text: String): String = try {
        val bytes = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        (0 until 4).joinToString("") { "%02x".format(bytes[it].toInt() and 0xFF) }
    } catch (e: Exception) {
        "算不出"
    }

    /** 就绪时打一次的完整自检；返回的每一行直接进 log。 */
    fun report(
        context: Context,
        iface: String,
        ssid: String,
        bssid: String,
        frequencyMhz: Int,
        bssidSource: HotspotMacSource,
        frequencySource: HotspotFrequencySource,
    ): List<String> {
        val lines = ArrayList<String>(6)
        lines += "热点自检｜连接串名称：${nameFact(ssid)}"
        val bssidFact = when (bssidSource) {
            HotspotMacSource.SHELL -> "本机 ADB 以 shell 身份读的"
            HotspotMacSource.REPORTED -> "系统报的"
            HotspotMacSource.MANUAL -> "设置页手填的"
            HotspotMacSource.CONFIG, HotspotMacSource.INTERFACE, HotspotMacSource.LINK_LOCAL -> "按网卡地址算的"
            HotspotMacSource.PLACEHOLDER -> "占位值，手机找不到这个热点"
        }
        val frequency = when (frequencySource) {
            HotspotFrequencySource.LIVE -> "本机 ADB 读到的系统热点实时频率（热点现在真正开着的那个）"
            HotspotFrequencySource.SHELL -> "本机 ADB 读的信道换算的"
            HotspotFrequencySource.REPORTED, HotspotFrequencySource.CONFIGURED -> "系统报的"
            HotspotFrequencySource.MANUAL -> "按设置页手填的信道换算的"
            HotspotFrequencySource.ASSUMED_BAND, HotspotFrequencySource.ASSUMED_DEFAULT ->
                "推测的（手机得自己扫信道，报错了它仍可能连上）"
        }
        lines += "热点自检｜连接串地址 $bssid（$bssidFact），频率 $frequencyMhz MHz（$frequency）"
        lines += "热点自检｜${ifaceFact(iface)}"
        lines += "热点自检｜${arpFact(iface)}"
        val (results, error) = readScans(context)
        lines += "热点自检｜${scanFact(results, error, ssid, bssid)}"
        return lines
    }

    /**
     * 等手机加入期间每 10 秒复查一次：网卡状态、ARP，以及 shell 读到的关联站点。
     *
     * 关联站点是这轮唯一能一锤定音的证词：[stations] 非空就说明手机已经连上热点（问题在数据端口或手机自己退出），
     * 空且 [stationSource] 是读法名就说明手机真没连上来（口令/加密方式不符）。读不到就如实写读不到，不当成没连上。
     */
    fun joinFact(
        iface: String,
        stations: List<String> = emptyList(),
        stationSource: String = "-",
        liveClients: Int = -1,
        neighbors: List<String> = emptyList(),
    ): String =
        "热点复盘｜${ifaceFact(iface)}；${systemFact(liveClients)}；${neighFact(neighbors)}；${arpFact(iface)}；" +
            stationFact(stations, stationSource)

    /**
     * 内核邻居表（`ip neigh`，shell 身份读）里这张网卡上的条目及状态。
     *
     * 这台车机上没有 `iw`、debugfs 与 hostapd 日志，关联站点读不到，ARP 表在应用域还可能被挡；
     * 邻居表是唯一能直接回答「有没有设备真的进了这张网」的证词：REACHABLE / STALE / DELAY / PERMANENT
     * 说明那个地址确实在这张网里发过包（走完 DHCP 才会出现），FAILED / INCOMPLETE 只是发过探测没人应，不算连上。
     * 条目里的 MAC 已在 shell 侧打码（只留后 4 位），这里只负责并排手机自报的 MAC 做对照。
     */
    private fun neighFact(neighbors: List<String>): String {
        if (neighbors.isEmpty()) return "内核邻居表（ip neigh）读不到（shell 没给结果或这张网卡还没有条目）"
        val live = neighbors.count {
            it.contains("REACHABLE") || it.contains("STALE") || it.contains("DELAY") || it.contains("PERMANENT")
        }
        val table = "内核邻居表（ip neigh）${neighbors.joinToString("、")}"
        val tail4 = knownPhoneMac?.filter { it != ':' && it != '-' }?.takeLast(4)
        if (tail4 == null) return "$table；不知道手机 Mac，认不出哪条是手机"
        val tail = when {
            neighbors.any { it.filter { c -> c != ':' }.contains(tail4) } ->
                "手机蓝牙报的 MAC（后四位 $tail4）就在表里：手机确实进过这张网"
            live > 0 -> "手机蓝牙报的 MAC（后四位 $tail4）不在表里，但表里有 $live 条可用条目：" +
                "有设备确实在这张网上（手机连热点常用随机 MAC，对不上属正常）"
            else -> "手机蓝牙报的 MAC（后四位 $tail4）不在表里，表里也没有可用条目：" +
                "到现在没有任何设备真正进过这张网"
        }
        return "$table；$tail"
    }

    /**
     * 系统自己报的客户端数（`dumpsys wifi` 里最近一次热点事件）。
     *
     * 这条比关联站点更硬：手机连热点常用随机 MAC，用蓝牙地址去 ARP 里找必然对不上（2026-12 实车就是这么误判成
     * 「手机没上来」的）；而系统的客户端数只认「热点上挂了几个设备」，跟 MAC 是不是同一个无关。
     */
    private fun systemFact(liveClients: Int): String = when {
        liveClients > 0 -> "系统报热点上有 $liveClients 个客户端：手机已经连上热点"
        liveClients == 0 -> "系统报热点上 0 个客户端：手机还没连上来"
        else -> "系统报的客户端数读不到"
    }

    private fun stationFact(stations: List<String>, source: String): String = when {
        stations.isNotEmpty() ->
            "关联站点（$source）${stations.take(4).joinToString("、") { MacText.mask(it) }}：手机已经连上热点，" +
                "问题不在关联这一层，在它没连到数据端口（或连上后自己退了）"
        source != "-" -> "关联站点（$source）没有：手机没连上热点，先查热点口令与加密方式（只开 WPA3 时手机按 WPA2 连不上）"
        else -> "关联站点 读不到（iw 与 debugfs 都没给），只好按 ARP 看"
    }

    /**
     * 扫描结果里能不能读到这台车机自己的热点：地址对得上的那条最可信；只有一个同名热点时也认它。
     * 一个都对不上（或系统没给扫描结果）返回 null，调用方保持原来的推测值。
     */
    fun measuredAp(context: Context, ssid: String, bssid: String): MeasuredAp? {
        val (results, _) = readScans(context)
        val list = results ?: return null
        val same = list.filter { it.SSID == ssid }
        val hit = same.firstOrNull { bssidOf(it) == bssid.lowercase() } ?: same.singleOrNull() ?: return null
        val mac = bssidOf(hit)
        if (mac.isEmpty()) return null
        return MeasuredAp(mac, hit.frequency, hit.level)
    }

    // ------------------------------------------------------------ 网卡状态

    private fun ifaceFact(iface: String): String {
        val dir = File("/sys/class/net/$iface")
        if (!dir.isDirectory) return "网卡 $iface 不在 /sys/class/net 里（热点可能开在别的网卡上）"
        val operstate = readText(dir, "operstate").ifEmpty { "读不到" }
        val carrier = readText(dir, "carrier").ifEmpty { "读不到" }
        val flags = readText(dir, "flags").toIntOrNull(16)
        val tags = ArrayList<String>(3)
        if (flags != null) {
            if (flags and 0x1 != 0) tags += "UP"
            if (flags and 0x40 != 0) tags += "RUNNING"
            if (flags and 0x1000 != 0) tags += "MULTICAST"
        }
        val flagText = if (flags == null) "flags 读不到" else "flags 0x${flags.toString(16)}（${tags.joinToString("|").ifEmpty { "没起来" }}）"
        // 内核的 netdev flags 没有"AP 模式"这一位，所以这里只能看网卡起没起来，判不了是不是 AP。
        return "网卡 $iface：operstate $operstate，carrier $carrier，$flagText"
    }

    private fun readText(dir: File, name: String): String = try {
        File(dir, name).readText().trim()
    } catch (e: Exception) {
        ""
    }

    // ------------------------------------------------------------ ARP 表

    /**
     * 手机在蓝牙上自报的 WiFi MAC，用来在 ARP 表里认出是哪一条；不知道时为 null。
     * 注意手机连热点时可能用随机 MAC，与它蓝牙上报的不一定一致，所以比对不上也不能断定「手机没加入」。
     */
    @Volatile
    private var knownPhoneMac: String? = null

    /** 记下手机在蓝牙上自报的 WiFi MAC，之后每次 ARP 复盘都能指着它说是哪台。 */
    fun notePhoneMac(mac: String) {
        val text = mac.trim().lowercase()
        if (MAC_TEXT.matches(text)) knownPhoneMac = text
    }

    /** 热点关掉时清掉，别拿上一条连接的手机去认下一次。 */
    fun forgetPhoneMac() {
        knownPhoneMac = null
    }

    /**
     * 车机自己在热点地址上有没有监听这个端口。只读 /proc/net/tcp，不真连过去（真连会触发一次握手、把「手机连上了」判断搅乱）。
     * 安卓 10 起普通应用常读不到这两张表，读不到就如实说读不到。
     */
    fun portFact(ip: String, port: Int): String {
        val hexIp = ipv4Hex(ip)
        val rows = mutableListOf<List<String>>()
        var unreadable = 0
        for (name in TCP_TABLES) {
            try {
                rows += File(name).readLines().drop(1)
                    .map { row -> row.trim().split(WHITESPACE).filter { it.isNotEmpty() } }
                    .filter { it.size >= 4 }
            } catch (e: Exception) {
                unreadable++
            }
        }
        if (rows.isEmpty()) {
            val why = if (unreadable > 0) "系统不给读 /proc/net/tcp（安卓 10 起普通应用受限）" else "/proc/net/tcp 是空的"
            return "端口自检没做成：$why；没法从车机侧确认有没有在 $ip:$port 上监听"
        }
        val listening = rows.mapNotNull { row ->
            val local = row[1]
            val colon = local.lastIndexOf(':')
            if (colon <= 0) return@mapNotNull null
            val addr = local.substring(0, colon).uppercase()
            val number = local.substring(colon + 1).toIntOrNull(16) ?: return@mapNotNull null
            if (number != port || row[3] != "0A") return@mapNotNull null
            addr
        }
        val exact = hexIp != null && listening.any { it == hexIp }
        // /proc/net/tcp6 把 IPv4 映射地址写成 32 位十六进制：前 96 位全 0，然后 FFFF0000，再是 IPv4 的
        // 四字节小端写法。所以是 endsWith("FFFF0000" + 小端 hexIp)，不是 "FFFF" + hexIp。
        val mapped = hexIp != null && listening.any { it.endsWith("FFFF0000" + hexIp) }
        val wildcard = listening.any { it.all { c -> c == '0' } }
        val bound = listening.joinToString("、") { readableAddr(it) }
        return when {
            exact -> "端口自检：$ip:$port 在监听（只绑了这个地址），手机连 $ip:$port 能到车机"
            mapped -> "端口自检：$port 在监听（IPv6 双栈、IPv4 映射到 $ip），手机连 $ip:$port 能到车机"
            wildcard -> "端口自检：$port 在监听，绑在通配地址上（0.0.0.0），手机从热点网段也能连"
            listening.isNotEmpty() -> "端口自检：$port 有监听，但绑的地址不是 $ip（绑在 $bound）：手机照连接串里的 $ip 连不到"
            else -> "端口自检：现在没有 $port 的监听态（已建立的连接不算）：车机还没把端口守起来，手机这时连不上"
        }
    }

    /** 把 /proc/net/tcp(6) 里的地址写法还原成点分地址（认得 IPv4 映射）；认不出就原样返回。 */
    private fun readableAddr(text: String): String {
        val hex = text.uppercase()
        if (hex.length == 8) return ipv4Of(hex) ?: text
        if (hex.length == 32 && hex.startsWith(NET_TCP6_V4_PREFIX)) {
            val mapped = ipv4Of(hex.substring(24))
            if (mapped != null) return "$mapped（IPv4 映射）"
        }
        return text
    }

    /** 小端十六进制（8 位）转点分地址。 */
    private fun ipv4Of(hex: String): String? {
        if (hex.length != 8) return null
        val bytes = hex.chunked(2).map { it.toIntOrNull(16) ?: return null }
        if (bytes.size != 4) return null
        return bytes.reversed().joinToString(".")
    }

    /** IPv4 点分地址转成 /proc/net/tcp 里的写法（小端 hex）。 */
    private fun ipv4Hex(ip: String): String? {
        val parts = ip.split('.').map { it.toIntOrNull() ?: return null }
        if (parts.size != 4 || parts.any { it !in 0..255 }) return null
        return parts.reversed().joinToString("") { it.toString(16).uppercase().padStart(2, '0') }
    }

    private fun arpFact(iface: String): String {
        val rows = try {
            File("/proc/net/arp").readLines()
        } catch (e: Exception) {
            return "ARP 表读不到（${describe(e)}）"
        }
        if (rows.size <= 1) return "ARP 表是空的：到现在没有任何设备在这张网卡上有过 ARP 往来"
        val matched = rows.drop(1)
            .map { row -> row.trim().split(WHITESPACE).filter { it.isNotEmpty() } }
            .filter { it.size >= 6 && it[5] == iface }
        if (matched.isEmpty()) return "ARP 表里没有 $iface 上的邻居条目（只陈述这条事实：手机连热点若用随机 MAC，或内核早清了邻居缓存，这里都不会留下手机条目）"
        // 全零 MAC 的条目是内核占位（没通或以前留下的），不能当「有设备连上」；只有真邻居才算。
        val real = matched.filter { it[3].uppercase() != UNSET_MAC }
        val unset = matched.size - real.size
        val complete = real.count { it[2] == "0x2" }
        val brief = matched.take(MAX_ARP_BRIEF).joinToString("；") { "${it[0]}（${it[3]}，flags ${it[2]}）" }
        val more = if (matched.size > MAX_ARP_BRIEF) "，另有 ${matched.size - MAX_ARP_BRIEF} 条未列" else ""
        val head = "ARP 表里 $iface 上 ${matched.size} 条（全零 MAC 的占位 $unset 条；真邻居 ${real.size} 条，其中完整 $complete 条）：$brief$more"
        val phone = knownPhoneMac
        val hit = if (phone == null) null else real.firstOrNull { it[3].lowercase() == phone }
        return when {
            hit != null -> "$head；手机 MAC $phone 在表里（${hit[0]}，flags ${hit[2]}）：手机在热点网卡上有真实 ARP 记录"
            phone != null && real.isEmpty() -> "$head；手机 MAC $phone 还没出现，表里只有占位条目：到现在没看到手机的 ARP 往来"
            phone != null -> "$head；手机 MAC $phone 没出现：这些条目不是手机（内核残留、别的设备，或手机连热点时用了随机 MAC），不能据此认为手机连上了"
            else -> "$head；不知道手机 MAC，判不了这些条目里有没有手机"
        }
    }

    // ------------------------------------------------------------ 扫描核对

    @SuppressLint("MissingPermission") // 调前已自查权限，缺权限时直接给结论，不扫
    private fun readScans(context: Context): Pair<List<ScanResult>?, String?> {
        val manager = try {
            context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        } catch (e: Exception) {
            null
        } ?: return null to "拿不到 WifiManager，跳过扫描核对"
        if (!scanAllowed(context)) return null to "缺附近设备/定位权限，系统不给扫描结果"
        return try {
            // 自己开着热点时系统多半不让扫，这里只是尽量刷一下，拿到的多半是缓存。
            try {
                manager.startScan()
            } catch (e: Exception) {
                // 扫不动就用缓存
            }
            val raw: List<ScanResult>? = manager.scanResults
            (raw ?: emptyList()) to null
        } catch (e: SecurityException) {
            null to "系统不给扫描结果（${describe(e)}）"
        } catch (e: Exception) {
            null to "读扫描结果失败（${describe(e)}）"
        }
    }

    private fun scanAllowed(context: Context): Boolean = try {
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    } catch (e: Exception) {
        false
    }

    private fun scanFact(results: List<ScanResult>?, error: String?, ssid: String, bssid: String): String {
        if (results == null) return "扫描核对：$error"
        if (results.isEmpty()) return "扫描核对：系统一个热点都没给（自己开着热点时系统通常不扫描），只能拿车机设置里显示的名称跟上面的指纹对"
        val wantBssid = bssid.lowercase()
        val same = results.filter { it.SSID == ssid }
        if (same.isEmpty()) {
            val byAddress = results.firstOrNull { bssidOf(it) == wantBssid }
            return if (byAddress != null) {
                "扫描核对：扫到 ${results.size} 个热点，地址 $wantBssid 上的名字是「${byAddress.SSID}」，跟连接串里的名称不一样：手机按名字找不到"
            } else {
                "扫描核对：扫到 ${results.size} 个热点，没有一个的名字跟连接串一致：手机大概搜不到这台车机的热点"
            }
        }
        val exact = same.any { bssidOf(it) == wantBssid }
        val brief = same.take(3).joinToString("；") { "地址 ${bssidOf(it).ifEmpty { "读不到" }}，${it.frequency} MHz，信号 ${it.level} dBm" }
        val addressFact = if (exact) "连接串里的地址就是其中之一" else "连接串里的地址不在其中（手机按地址过滤会找不到）"
        return "扫描核对：扫到 ${results.size} 个热点，同名的 ${same.size} 个（$brief）；$addressFact"
    }

    // ------------------------------------------------------------ B 路线（车机自己开热点）

    /**
     * B 路线（不走车机自带热点，让本应用自己开一张本地热点给手机连）现在能不能走：**只读判定，不真开热点**。
     *
     * 为什么不直接调一次 `startLocalOnlyHotspot` 记返回码：那会真把热点开起来——单射频车机上会把车机正连着的 WiFi 顶掉，
     * 原厂 HiCar 正占着 AP 模式时还会在系统里留一条申请记录（本应用下一次开热点得等上一笔了结），
     * 等于用一次真实连接去换一个返回码。所以这里只报三件能静态判断的事，真要试由车主切到「车机开热点」方式点一次开始，
     * 日志里自然会打出系统的返回码。
     */
    fun planBFact(context: Context): String {
        val tags = ArrayList<String>(4)
        tags += if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && hasLocalOnlyHotspot()) {
            "系统有本地热点接口（安卓 8.0 起）"
        } else {
            "系统没有本地热点接口（安卓 8.0 以下），B 路线走不通"
        }
        tags += if (scanAllowed(context)) "热点权限在" else "缺定位/附近设备权限，这时申请开热点会被系统拒"
        apOwnerFact()?.let { tags += it }
        stationFact(context)?.let { tags += it }
        return "B 路线（车机自己开热点）静态判定：${tags.joinToString("；")}，" +
            "真要试就切到「车机开热点」方式点一次开始，日志里会有系统的返回码"
    }

    private fun hasLocalOnlyHotspot(): Boolean = try {
        WifiManager::class.java.methods.any { it.name == "startLocalOnlyHotspot" }
    } catch (e: Exception) {
        false
    }

    /**
     * 网卡上已经有形如 x.x.x.1 的地址：车机自己多半正开着热点（AP 模式被占，再开一个会回 ERROR_INCOMPATIBLE_MODE）。
     * 只读 [InterfaceAddresses]，不改任何网络状态。
     */
    private fun apOwnerFact(): String? = try {
        val gateway = InterfaceAddresses.ipv4Snapshot()
            .flatMap { (iface, ips) -> ips.map { iface to it } }
            .firstOrNull { it.second.endsWith(".1") && (it.first.startsWith("wlan") || it.first.startsWith("ap")) }
        if (gateway == null) {
            "网卡上没有热点网关地址，AP 模式大概空着"
        } else {
            "网卡 ${gateway.first} 上已有地址 ${gateway.second}，车机自己多半正开着热点（这时再开一个会被系统拒）"
        }
    } catch (e: Exception) {
        null
    }

    /** 车机自己连不连着 WiFi：单射频车机开热点时会把这条连接断掉。 */
    @Suppress("DEPRECATION")
    private fun stationFact(context: Context): String? = try {
        val manager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val info = manager?.connectionInfo
        if (info != null && info.networkId != -1) "车机自己连着 WiFi（单射频车机开热点时会断）" else null
    } catch (e: Exception) {
        null
    }

    private fun bssidOf(result: ScanResult): String = (result.BSSID ?: "").lowercase()

    private fun describe(e: Throwable): String = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName

    private val WHITESPACE = Regex("\\s+")

    /** ARP 表里「没通」的地址。 */
    private val UNSET_MAC = "00:00:00:00:00:00"

    /** 手机 MAC 的格式（小写、冒号分隔）。 */
    private val MAC_TEXT = Regex("[0-9a-f]{2}(:[0-9a-f]{2}){5}")

    /** ARP 复盘最多列这么多条，多了只报总数。 */
    private const val MAX_ARP_BRIEF = 8

    /** 看监听态用的两张表：v4 与 v6（双栈时 v4 连接可能落在 v6 表里）。 */
    private val TCP_TABLES = listOf("/proc/net/tcp", "/proc/net/tcp6")

    /** /proc/net/tcp6 里 IPv4 映射地址的前 96 位（::ffff:0:0/96）。 */
    private const val NET_TCP6_V4_PREFIX = "0000000000000000FFFF0000"
}
