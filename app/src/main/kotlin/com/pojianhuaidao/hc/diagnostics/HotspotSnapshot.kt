package com.pojianhuaidao.hc.diagnostics

import android.content.Context
import com.pojianhuaidao.hc.wifi.LocalAdbShell

/**
 * 诊断里的「网络现场快照」：判断「热点在系统里到底开没开」「手机到底有没有连上热点」，普通应用身份两样都读不到
 * （关联站点、DHCP 租约、热点运行状态要么要签名权限、要么被 SELinux 挡住），只能借车机本机的网络 ADB
 * （127.0.0.1:5555）以 shell 身份跑一组只读命令，把原始输出附进诊断文件，省得每次靠猜。
 *
 * 只读：不启停热点、不改车机设置、不读含口令的文件（hostapd.conf 之类只列目录，不抄内容）。
 * ADB 没开或没授权这个应用调试时整段缺席，[Snapshot.summary] 如实写明，不做推断。
 */
internal object HotspotSnapshot {

    class Snapshot(val summary: String, val lines: List<String>)

    /**
     * @param full true 出整份（诊断包导出用）；false 只取「网卡/路由、热点网卡、DHCP 租约」三段，
     *   给连接过程中的自动取证用——那会儿热点马上要关，命令跑多了会把关键几行淹掉，也拖长日志。
     */
    fun collect(context: Context, full: Boolean = true): Snapshot {
        val shell = LocalAdbShell(context.applicationContext ?: context, TAG)
        val lines = ArrayList<String>()

        if (full) {
            shell.output(CMD_TOOLS, false)
                ?: return Snapshot("没取到（车机本机的网络 ADB 没开，或没授权这个应用调试）", listOf(MISSING))
        }

        val net = shell.output(CMD_NET, false)
            ?: return Snapshot("没取到（车机本机的网络 ADB 没开，或没授权这个应用调试）", listOf(MISSING))
        val interfaces = interfacesOf(net)
        val iw = shell.output(iwCommand(interfaces), false)
        val leases = shell.output(CMD_LEASES, false)
        val system = if (full) shell.output(CMD_SYSTEM, false) else null
        val logs = if (full) shell.output(CMD_LOGS, false) else null

        val perSection = if (full) MAX_LINES_PER_SECTION else MAX_LINES_PER_SECTION_BRIEF
        for (part in listOf(
            section("网卡与路由（ip）", net, perSection),
            section("热点网卡（iw；接口 ${if (interfaces.isEmpty()) "没认出来" else interfaces.joinToString("、")}）", iw, perSection),
            section("DHCP 租约（手机连上热点就会有它的地址）", leases, perSection),
            section("系统侧热点状态（cmd wifi status / dumpsys）", system, perSection),
            section("属性与 hostapd、wpa 日志", logs, perSection),
        )) {
            if (lines.size > (if (full) MAX_TOTAL_LINES else MAX_TOTAL_LINES_BRIEF)) {
                lines += "……（快照太长，后面的段没写进来）"
                break
            }
            lines += part
        }
        return Snapshot(summary(net, iw, leases, system), lines)
    }

    /** `SoftApInfo{bandwidth= 4, frequency= 5180,bssid=..., ...}` —— 系统自己说的热点当前状态。 */
    private val SOFTAP_FREQUENCY = Regex("""SoftApInfo\{[^}]*?frequency=\s*(\d{3,5})""")
    private val SOFTAP_CLIENTS = Regex("""num_connected_clients=\s*(\d+)""")

    /**
     * 系统侧的热点事实：现在开在哪个频率、热点上挂了几台设备。
     *
     * 这两条是判断「手机到底连没连上」的硬证据：手机连热点常用随机 MAC，拿蓝牙地址去 ARP 里找必然对不上，
     * 但系统报的客户端数只认设备个数，跟 MAC 无关。
     */
    private fun softApFact(system: String?): String {
        val text = system ?: return "系统热点状态没取到"
        val frequency = SOFTAP_FREQUENCY.find(text)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }
        val clients = SOFTAP_CLIENTS.findAll(text).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()
        if (frequency == null && clients == null) return "系统热点状态没说频率和客户端数"
        val parts = ArrayList<String>()
        if (frequency != null) parts += "系统报热点实际开在 $frequency MHz"
        if (clients != null) parts += "热点上 $clients 个客户端"
        return parts.joinToString("，")
    }

    /** 一行结论，写在诊断开头的摘要里：取到没取到、热点网卡在什么模式、有没有关联站点与租约。 */
    private fun summary(net: String?, iw: String?, leases: String?, system: String? = null): String {
        if (net == null) return "已通 ADB，但网络状态没读回来"
        val parts = ArrayList<String>()
        val interfaces = interfacesOf(net)
        parts += if (interfaces.isEmpty()) "没认出 WiFi 网卡" else "网卡 " + interfaces.joinToString("、")
        val type = IW_TYPE.find(iw ?: "")?.groupValues?.get(1)
        parts += if (type == null) "运行模式读不到（没有 iw 或没给输出）" else "运行模式 $type"
        parts += softApFact(system)
        parts += "关联站点 " + stationCount(iw) + " 个"
        parts += "DHCP 租约 " + leaseCount(leases) + " 条"
        return parts.joinToString("，")
    }

    private fun stationCount(iw: String?): Int =
        (iw ?: "").lineSequence().count { it.trim().startsWith("Station ") }

    /** dnsmasq 租约的一行：`<到期时间戳> <MAC> <IP> [主机名]`。 */
    private val LEASE = Regex("""^\d+\s+[0-9a-fA-F]{2}(?::[0-9a-fA-F]{2}){5}\s+\d{1,3}(?:\.\d{1,3}){3}(\s+\S+)?$""")

    /**
     * 租约文件里的有效行，只认真正的租约行。
     *
     * 以前按「空格切出来 ≥3 段」数，`ls: /data/misc/...: Permission denied` 这种报错行也会被数成 1 条，
     * 于是诊断包里明明读不到租约，摘要却写「DHCP 租约 1 条」，把责任推给了租约。报错行一律不算。
     */
    private fun leaseCount(leases: String?): Int =
        (leases ?: "").lineSequence().count { LEASE.matches(it.trim()) }

    /** `ip -o link` 里的网卡名（`2: wlan0: <BROADCAST,...>`），只留可能是 WiFi 的那几个，热点网卡排前面。 */
    private fun interfacesOf(net: String): List<String> {
        val names = ArrayList<String>()
        for (match in LINK.findAll(net)) {
            val name = match.groupValues[1]
            val lower = name.lowercase()
            if (lower in NOT_WIFI) continue
            if (NOT_WIFI_ANY.any { lower.startsWith(it) }) continue
            if (lower.startsWith("ap") || lower.startsWith("softap") || lower.startsWith("swlan") ||
                lower.startsWith("uap") || lower.startsWith("wl") || lower.startsWith("wifi")
            ) {
                if (!names.contains(name)) names += name
            }
        }
        return names.take(MAX_INTERFACES)
    }

    /** 对认出来的每个网卡都问一遍：模式、频率、BSSID、关联站点（关联站点是「手机上来没有」的直接证据）。 */
    private fun iwCommand(interfaces: List<String>): String {
        if (interfaces.isEmpty()) return "iw dev 2>&1"
        val command = StringBuilder("iw dev 2>&1")
        for (name in interfaces) {
            command.append("\necho '@@ ").append(name).append(" info'")
            command.append("\niw dev ").append(name).append(" info 2>&1")
            command.append("\niw dev ").append(name).append(" station dump 2>&1")
            command.append("\ncat /sys/class/net/").append(name).append("/operstate 2>&1")
        }
        return command.toString()
    }

    private fun section(title: String, text: String?, max: Int): List<String> {
        val head = "@@ $title"
        if (text == null) return listOf(head, "（没取到）")
        val body = text.lineSequence().map { it.trimEnd() }.filter { it.isNotBlank() }.toList()
        if (body.isEmpty()) return listOf(head, "（空）")
        val kept = body.take(max)
        val lines = ArrayList<String>(kept.size + 2)
        lines += head
        lines += kept
        if (body.size > kept.size) lines += "……（后面还有 ${body.size - kept.size} 行，省略）"
        return lines
    }

    private const val TAG = "HiCar-Snapshot"

    private const val MISSING = "（没取到：车机本机的网络 ADB 没开，或没授权这个应用调试）"

    /** 每个网卡问一遍，最多认得几个（车机一般就一个 wlan0）。 */
    private const val MAX_INTERFACES = 3

    private const val MAX_LINES_PER_SECTION = 90
    private const val MAX_TOTAL_LINES = 600

    /** 连接过程中自动取证用：每段最多这么多行、总共这么多行（写进运行日志，别把日志刷爆）。 */
    private const val MAX_LINES_PER_SECTION_BRIEF = 30
    private const val MAX_TOTAL_LINES_BRIEF = 110

    private val LINK = Regex("""(?m)^\d+:\s+([^:@\s]+)""")

    private val IW_TYPE = Regex("""(?m)^\s*type\s+(\S+)""")

    /** 肯定不是 WiFi 的网卡（按整名排除）。 */
    private val NOT_WIFI = setOf("lo", "sit0", "ip6tnl0", "ip6_vti0", "dummy0", "ifb0", "ifb1")

    /** 肯定不是 WiFi 的网卡（按前缀排除）：虚拟、蜂窝、USB 网卡。 */
    private val NOT_WIFI_ANY = listOf(
        "p2p", "tun", "ppp", "rmnet", "ccmni", "rndis", "usb", "ncm", "eth", "bond", "veth", "br", "dummy",
    )

    /** 命令在不在（缺了要能从诊断里一眼看出来，别再怀疑是命令写错）。 */
    private val CMD_TOOLS = listOf(
        "ip", "iw", "toybox", "dumpsys", "cmd", "getprop", "logcat", "ss", "netstat", "hostapd", "dnsmasq",
    ).joinToString("\n") { "command -v " + it + " || echo " + it + ": missing" }

    private val CMD_NET = """
        echo '@@ ip -o link'
        ip -o link 2>&1
        echo '@@ ip -o -4 addr'
        ip -o -4 addr 2>&1
        echo '@@ ip route'
        ip route 2>&1
        echo '@@ ip neigh'
        ip neigh 2>&1
        echo '@@ /proc/net/arp'
        cat /proc/net/arp 2>&1
    """.trimIndent()

    /** 手机连上热点、从车机拿到地址，这里就会有它的租约——比 ARP 更能证明「手机真的上来了」。 */
    private val CMD_LEASES = """
        echo '@@ /data/misc/dhcp'
        ls -l /data/misc/dhcp 2>&1
        echo '@@ dnsmasq.leases'
        cat /data/misc/dhcp/dnsmasq.leases 2>&1
        echo '@@ dhcpd.leases'
        cat /data/misc/dhcp/dhcpd.leases 2>&1
        echo '@@ apexdata dhcp'
        ls -l /data/misc/apexdata/com.android.wifi/ 2>&1
        cat /data/misc/apexdata/com.android.wifi/dhcp/dnsmasq.leases 2>&1
    """.trimIndent()

    /** 系统侧热点状态：软热点有没有实例、开的哪个信道/频段、加密方式（WPA3 会让按 WPA2 来连的手机一直失败）。 */
    private val CMD_SYSTEM = """
        echo '@@ cmd wifi status'
        cmd wifi status 2>&1
        echo '@@ dumpsys wifi | SoftAp'
        dumpsys wifi 2>&1 | grep -iE 'SoftAp|apChannel|apBand|mApConfig|maxSupportedClients|Tethering|WIFI_AP|num_connected_clients|channel_frequency'
        echo '@@ dumpsys connectivity | TETHERING'
        dumpsys connectivity 2>&1 | grep -iE 'TETHERING|SoftAp|WIFI_AP|192\.168'
    """.trimIndent()

    /** 属性 + hostapd/wpa 日志：手机关联被拒、四次握手失败这类原因只会出现在这里。 */
    private val CMD_LOGS = """
        echo '@@ getprop | softap / wifi / tether'
        getprop 2>&1 | grep -iE 'softap|ap_|wifi.interface|tether'
        echo '@@ hostapd 配置目录（只列目录，不抄内容）'
        ls -l /data/misc/apexdata/com.android.wifi/ /data/vendor/wifi/ /data/vendor/wifi/hostapd/ 2>&1 | grep -iE 'hostapd|softap|conf' 
        echo '@@ logcat | hostapd / wpa_supplicant / 关联'
        logcat -d -t 800 2>&1 | grep -iE 'hostapd|wpa_supplicant|AP-STA|deauth|assoc|4-way|handshake|softap' | tail -n 120
    """.trimIndent()
}
