package com.pojianhuaidao.hc.platform.wifi

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import java.io.File
import java.lang.reflect.InvocationTargetException

/**
 * 读车机自带热点（系统热点）现在的名称、密码和频段——车主在车机设置里开热点时填的那一套。
 *
 * 为什么要换读取方式：安卓 11 起 `WifiManager.getSoftApConfiguration()`（以及更早的 `getWifiApConfiguration()`）
 * 都要系统的「网络设置」（`NETWORK_SETTINGS`）签名权限，普通应用调用直接抛 [SecurityException]，
 * HiCar 装在这类车机上永远读不到，无线连接就卡在「读不到热点名称和密码」。所以改成按「谁真的能读到」的顺序试，
 * 系统签名接口只当其中一条普通通道，不再是唯一通道，也不再拿它当失败提示的理由。
 *
 * 读取顺序（前面的读到有效名称就用前面的）：
 * 1. [Source.ROM_PROPERTY]：车机系统属性。宏普达这类车机的出厂配置（刷机包 `config.txt` 那套 `persist.syu.*` /
 *    `persist.fyt.*` / `ro.fyt.*` 体系）里，热点名和密码经常挂在 OEM 属性上。跑 `/system/bin/getprop` 全量枚举，
 *    不需要任何权限；不知道确切键名也能按 key 语义命中。
 * 2. [Source.ROM_CONFIG_FILE]：车机热点配置文件（`WifiConfigStoreSoftAp.xml` / `softap.conf`）。系统把车主在车机设置里
 *    配好的热点落在这些文件里，能读就读。
 * 3. [Source.SYSTEM_SETTINGS]：`Settings.Secure` / `Settings.Global` 里的热点条目，普通应用可读，同样不要特权。
 * 4. [Source.SOFT_AP_CONFIGURATION] / [Source.LEGACY_CONFIGURATION]：系统热点接口（需要签名权限，读不到就算了，
 *    不影响上面几条）。
 * 全都没读到就返回 null，设置页提示车主把车机设置里显示的热点名和密码手填进来（[Source.ROM_BUILT_IN] 那对出厂默认值
 * 只在日志里留个指纹供比对，不再当配置返回：连过一次原厂 HiCar 之后它就一定是错的）。
 *
 * 名称和密码一律不打日志（[Result.toString] 也不带）。
 */
object SoftApConfigReader {
    private const val ANDROID_11 = 30

    /** `getprop` 一次调用的超时：车机开机初期属性服务可能很慢，但不能把界面卡住。 */
    private const val GETPROP_TIMEOUT_MS = 1_500L

    /**
     * 宏普达 7870（安卓 13）UI V3 261114 刷机包 `system` 分区里 `lsec` 那一族库（ELF 字符串表，
     * 镜像偏移 559157831 附近，与 `LSEC-LINK` / `SEC Electronic Co.,Ltd` 相邻）带的出厂默认热点。
     * 车主没在车机设置里改过热点时用的就是这一对；改过就以车机设置为准——所以它只做最后兜底。
     */
    private const val DEFAULT_NETWORK_NAME = "AndroidAP_2047"
    private const val DEFAULT_PASSPHRASE = "1abe1dfe77fc"

    /**
     * 配置是从哪条通道读到的（设置页、诊断日志用）。
     *
     * [confident] 为 false 表示这条配置是**猜的**：车主改过车机热点、或者连过一次原厂 HiCar（名和密码每次都换）之后，
     * 出厂默认值必然不对，拿它报给手机只会让手机去连一张不存在的网络，无线永远连不上。所以这种结果只能进日志
     * 供比对，不能拿去连接——设置页据此提示车主手填。
     */
    enum class Source(val label: String, val confident: Boolean = true) {
        ADB_SHELL("车机本机 ADB（shell 身份）"),
        ROM_PROPERTY("车机系统属性"),
        ROM_CONFIG_FILE("车机热点配置文件"),
        SYSTEM_SETTINGS("系统设置里的热点条目"),
        SOFT_AP_CONFIGURATION("系统热点配置（安卓 11 起）"),
        LEGACY_CONFIGURATION("系统热点配置（安卓 10 及以下）"),
        ROM_BUILT_IN("刷机包内置出厂默认值（猜的，不能用来连接）", confident = false),

        /**
         * 本机存下来的「上一次真读到的车机热点」。
         *
         * 车机重启后网络 ADB 授权会失效，几路读取同时被拒（现场日志 08:45：属性、配置文件、系统设置、
         * 系统热点接口全空），热点明明还开着，连接却起不来。这时用上次存下的真值兜底，来源写清楚便于排查。
         */
        LAST_GOOD("本机存下的上次读到的车机热点（这次读不到，兜底）"),
    }

    /** 读到的车机热点配置。[band] 读不到时为 null，由调用方按自己的默认值推测报给手机的频率。 */
    data class Result(
        val networkName: String,
        val passphrase: String,
        val band: WifiBand?,
        val source: Source,
        /** 系统热点配置里的信道：0 = 由系统挑（或者没读到）。比频段字段可靠，用来换算报给手机的频率。 */
        val channel: Int = 0,
        /**
         * 系统热点配置里的加密方式编号（0 开放、1 WPA2、2 WPA2/WPA3 混合、3 只 WPA3、4/5 增强开放）；null = 读不到。
         *
         * 以前这条读到了也没往上带，诊断里只剩「频段 + 口令有没有」：万一车机热点只开了 WPA3，或者是开放热点，
         * 按单一 WPA2 口令去连必然失败，而诊断看不出这件事，现场只能靠再连一次 ADB 猜。带上它就能一次对上。
         */
        val securityType: Int? = null,
    ) {
        /** 这份配置是不是真从车机系统里读到的（false = 猜的，不能拿去连手机）。 */
        val confident: Boolean get() = source.confident

        override fun toString() = "Result(${source.label}，${band?.label ?: "频段未知"}，名称与密码不显示)"
    }

    /**
     * 读车机自带热点配置；一条通道都读不到返回 **null**。
     *
     * 出厂默认值不再当「读到的配置」返回：宏普达刷机包里那对 `AndroidAP_2047` 只在车主没动过热点时才对，
     * 连过一次原厂 HiCar（每次热点名和密码都换）之后它必然错，按它报给手机等于把手机引到一张不存在的网络上
     * ——之前无线连不上就是这么来的。所以读不到就返回 null，由设置页提示车主手填；[romBuiltIn] 只在日志里留个
     * 指纹，供车主拿车机设置里显示的热点名来比对。
     */
    fun read(
        context: Context,
        log: (String) -> Unit = {},
        allowBlockingShell: Boolean = false,
        askShellApproval: Boolean = false,
    ): Result? {
        val candidates = ArrayList<Result>(5)
        // 本机 ADB（shell 身份）读到的就是系统自己保存的那一份，最可靠，放第一位。
        adbShell(log, allowBlockingShell, askShellApproval)?.let { candidates += it }
        romProperty(log)?.let { candidates += it }
        romConfigFile(log)?.let { candidates += it }
        systemSettings(context, log)?.let { candidates += it }
        systemApi(context, log)?.let { candidates += it }

        if (candidates.isEmpty()) {
            log("读不到车机热点：属性、配置文件、系统设置、系统热点接口都没有给出名称")
            // 只写一行「出厂默认值长什么样」进日志（供比对），绝不返回它去连接。
            romBuiltIn(log)
            return null
        }
        if (candidates.size > 1) {
            log("车机热点有 ${candidates.size} 个来源给出结果：${candidates.joinToString("、") { it.source.label }}")
        }
        // 有密码的优先：只读到名称、读不到密码的多半是「热点开关」之类的属性，按开放热点连会失败。
        val chosen = candidates.firstOrNull { it.passphrase.isNotEmpty() } ?: candidates.first()
        if (chosen.passphrase.isEmpty()) {
            log("采用的热点配置没有密码（${chosen.source.label}）：按开放热点报给手机")
        }
        log("车机热点配置来源：${chosen.source.label}，${chosen.band?.label ?: "频段未知"}")
        return chosen
    }

    // ------------------------------------------------------------ 0. 本机 ADB（shell 身份）

    /**
     * 经车机本机的网络 ADB、以 `shell` 身份读系统热点配置（实现在 app 模块，见 [ShellHotspotSource]）。
     *
     * 这是唯一「读到的就是系统自己保存的那一份」的通道：安卓 11 起的 `NETWORK_SETTINGS` 签名权限在 shell 身份下不拦，
     * 热点配置文件和网卡 MAC 对 shell 也都可读。默认只取上次读到的缓存，不在这里等 ADB（连接流程等不起）；
     * [allowBlocking] 为真时（后台预热、导出诊断日志）才现读一次。
     */
    private fun adbShell(log: (String) -> Unit, allowBlocking: Boolean, askApproval: Boolean): Result? {
        val source = ShellHotspotHolder.source ?: return null
        val shell = when {
            // 车主亲手触发的路径（进设置页、点开始连接、导出诊断）：让车机弹一次「允许调试吗」并等车主点完，
            // 点过允许这枚钥匙就留在车机里，往后的静默通道也读得到。会阻塞到车主点完或超时，只能在后台线程调。
            askApproval -> source.readAskingApproval() ?: source.cached()
            // 后台预热、开机自动：只现读一次，绝不弹授权框。
            allowBlocking -> {
                source.prefetch()
                source.read() ?: source.cached()
            }
            else -> source.cached()
        }
        if (shell == null) {
            if (askApproval) {
                log(
                    "本机 ADB：申请了调试授权还是没读到热点（车主没点「允许」，或者车机没开网络 ADB）。" +
                        "车机上点允许后重试一次就能读到；车机侧路径：设置 → 开发者选项 → 无线调试/网络 ADB",
                )
            } else if (allowBlocking) {
                log("本机 ADB：没读到热点配置（车机没开网络 ADB，或者没授权这个应用调试）")
            } else {
                log("本机 ADB：还没有读到过热点配置，后台读一次再说")
            }
            return null
        }
        val name = shell.networkName?.takeIf { plausibleName(it) }
        if (name == null) {
            log("本机 ADB：$shell（没有名称，按没读到处理）")
            return null
        }
        log("本机 ADB：读到热点配置（$shell）")
        // 加密方式要一路带到诊断里：热点只开 WPA3 时，按单一 WPA2 口令去连的手机永远关联不上，
        // 而「名称读到了、口令也读到了」看上去一切正常，之前只能靠再连一次 ADB 查。
        val security = shell.securityType
        if (LocalHotspotRules.securityOf(security) == HotspotSecurity.WPA3_ONLY) {
            log("本机 ADB：热点只开了 WPA3，手机按 WPA2 连会一直关联不上——把车机热点改成 WPA2/WPA3 混合或 WPA2")
        }
        return Result(
            networkName = name,
            passphrase = shell.passphrase?.takeIf { plausiblePassphrase(it) }.orEmpty(),
            band = shell.band,
            channel = shell.channel,
            source = Source.ADB_SHELL,
            securityType = security,
        )
    }

    // ------------------------------------------------------------ 1. 系统属性

    /** 属性名里带这些词，就当成「热点相关」。 */
    private val HOTSPOT_TOKENS = listOf("hotspot", "softap", "wifi_ap", "wifi.ap", "ap_ssid", "ap.ssid", "apname")

    /**
     * 原厂 HiCar（华为/鸿蒙车机互联）自己开的那张热点的属性命名空间：名和密码由系统应用 `com.huawei.hicar` 写，
     * 键名里带 `hicar` / `huawei`（`persist.huawei.hicar.hotspot.ssid` 这种）。
     *
     * 单独一组、不并进 [HOTSPOT_TOKENS]：这类命名空间下还有蓝牙名、产品名、型号一大堆属性，
     * 一律当热点名会把 `ro.huawei.product.name` 之类误当热点名，反而盖掉真正读到的配置。
     * 所以只有键名同时带 `ssid` 或密码词（见 [SECRET_TOKENS]）时才认。
     */
    private val HICAR_TOKENS = listOf("hicar", "hi_car", "huawei", "hisilicon")

    /** 属性名里带这些词，值是密码（不能让密码被当成名称）。 */
    private val SECRET_TOKENS = listOf("passphrase", "password", "passwd", "pwd", "psk", "pre_shared", "preshared", "secret")

    /** 名称属性的 key 里应该带这些词（`persist.syu.hotspot.enable=1` 这类开关不能被当成名称）。 */
    private val NAME_TOKENS = listOf("ssid", "name")

    /**
     * 已知的 OEM 热点属性名：宏普达/掌讯（`syu`、`fyt`）、`lsec` 这几套命名最常见。
     * 这些键不一定存在，命中就当最优先（键名最贴切），全都不在时靠下面的语义枚举。
     */
    private val KNOWN_PROPERTY_KEYS = listOf(
        "persist.syu.hotspot.ssid",
        "persist.syu.hotspot.pwd",
        "persist.syu.hotspot.password",
        "persist.syu.hotspot_ssid",
        "persist.syu.hotspot_pwd",
        "persist.syu.softap.ssid",
        "persist.syu.softap.pwd",
        "persist.syu.softap.password",
        "persist.fyt.hotspot.ssid",
        "persist.fyt.hotspot.pwd",
        "persist.fyt.softap.ssid",
        "persist.fyt.softap.pwd",
        "ro.fyt.hotspot.ssid",
        "ro.fyt.hotspot.pwd",
        "sys.fyt.hotspot.ssid",
        "sys.fyt.hotspot.pwd",
        "sys.syu.hotspot.ssid",
        "sys.syu.hotspot.pwd",
        "persist.lsec.hotspot.ssid",
        "persist.lsec.hotspot.pwd",
        "persist.lsec.softap.ssid",
        "persist.lsec.softap.pwd",
        // 原厂 HiCar（华为/鸿蒙）那套命名空间：这台车机上 HiCar 开着时热点名以 HiCar 开头，名和密码每次连都换。
        "persist.huawei.hicar.hotspot.ssid",
        "persist.huawei.hicar.hotspot.pwd",
        "persist.huawei.hotspot.ssid",
        "persist.huawei.hotspot.pwd",
        "persist.hicar.hotspot.ssid",
        "persist.hicar.hotspot.pwd",
        "ro.hicar.hotspot.ssid",
        "ro.hicar.hotspot.pwd",
    )

    /** 从系统属性里找热点名和密码。属性服务对普通应用开放，不需要权限。 */
    private fun romProperty(log: (String) -> Unit): Result? {
        val dump = propertyDump(log)
        if (dump.isEmpty()) {
            log("热点属性：getprop 没读到内容，跳过属性来源")
            return null
        }
        val names = LinkedHashMap<String, String>()
        val secrets = LinkedHashMap<String, String>()
        for ((key, value) in dump) {
            val lower = key.lowercase()
            val hotspotKey = HOTSPOT_TOKENS.any { lower.contains(it) }
            // HiCar/华为命名空间：键名还得同时带 ssid 或密码词，才算「这条是热点配置」（那套属性里蓝牙名、型号一大堆）。
            val hicarKey = !hotspotKey && HICAR_TOKENS.any { lower.contains(it) } &&
                (lower.contains("ssid") || SECRET_TOKENS.any { lower.contains(it) })
            if (!hotspotKey && !hicarKey) continue
            if (SECRET_TOKENS.any { lower.contains(it) }) {
                if (plausiblePassphrase(value)) secrets[key] = value
            } else if (NAME_TOKENS.any { lower.contains(it) } && plausibleName(value)) {
                names[key] = value
            }
        }
        if (names.isEmpty()) {
            log("热点属性：${dump.size} 条属性里没有热点名称")
            return null
        }
        val nameKey = KNOWN_PROPERTY_KEYS.firstOrNull { names.containsKey(it) } ?: names.keys.first()
        // 密码优先取和名称同前缀的同族属性（`persist.syu.hotspot.ssid` ↔ `persist.syu.hotspot.pwd`）。
        val family = nameKey.substringBeforeLast('.')
        val secretKey = secrets.keys.firstOrNull { it.substringBeforeLast('.') == family }
            ?: KNOWN_PROPERTY_KEYS.firstOrNull { secrets.containsKey(it) }
            ?: secrets.keys.firstOrNull()
        val band = dump.entries.firstOrNull { (key, value) ->
            val lower = key.lowercase()
            HOTSPOT_TOKENS.any { lower.contains(it) } && lower.contains("band") && bandOfText(value) != null
        }?.let { bandOfText(it.value) }
        log("热点属性：命中 $nameKey${secretKey?.let { "、$it" } ?: "（没找到密码属性）"}")
        return Result(
            networkName = names.getValue(nameKey),
            passphrase = secretKey?.let { secrets.getValue(it) }.orEmpty(),
            band = band,
            source = Source.ROM_PROPERTY,
        )
    }

    /** 全量 `getprop`：`/system/bin/getprop` 对普通应用可执行，不要权限。 */
    private fun propertyDump(log: (String) -> Unit): Map<String, String> {
        val output = runGetprop() ?: run {
            log("热点属性：跑不了 /system/bin/getprop，跳过属性来源")
            return emptyMap()
        }
        val dump = LinkedHashMap<String, String>()
        for (line in output.lineSequence()) {
            val text = line.trim()
            if (text.isEmpty()) continue
            val key: String
            val value: String
            if (text.startsWith("[") && text.contains("]: [")) {
                key = text.substringAfter('[').substringBefore(']')
                value = text.substringAfter("]: [").substringBeforeLast(']')
            } else {
                val separator = text.indexOf('=')
                if (separator <= 0) continue
                key = text.substring(0, separator).trim()
                value = text.substring(separator + 1).trim()
            }
            if (key.isNotEmpty()) dump[key] = value
        }
        return dump
    }

    /** 带超时跑 `getprop`；起不来或超时返回 null。工作线程 + join 是为了照顾 minSdk（`waitFor(timeout)` 要 26）。 */
    private fun runGetprop(): String? {
        val process = try {
            ProcessBuilder(listOf("/system/bin/getprop")).redirectErrorStream(true).start()
        } catch (e: Exception) {
            return null
        }
        val output = StringBuilder()
        val collector = Thread {
            try {
                process.inputStream.bufferedReader().use { reader -> output.append(reader.readText()) }
            } catch (e: Exception) {
                // 忽略：按读不到处理。
            }
        }
        collector.isDaemon = true
        collector.start()
        try {
            collector.join(GETPROP_TIMEOUT_MS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        val timedOut = collector.isAlive
        process.destroy()
        return if (timedOut) null else output.toString()
    }

    // ------------------------------------------------------------ 2. 热点配置文件

    /**
     * 系统把车主配好的热点落在这几个文件里（安卓 11 起走了 apex，老系统还在 `/data/misc/wifi`）。
     *
     * 后三条是 2026-12 补的：方易通 7870 这台车机上前六条全读不到，但热点开着时 `hostapd.conf` 里一定有
     * `ssid=` 和 `wpa_passphrase=` 这两行明文（hostapd 就是按它起的热点），只要读文件的身份够（本机 ADB 的 shell、
     * root），这条比配置文件更接近「真正在用的那一份」。普通应用身份读不到时只会多一行「读不了」的日志，不影响别的来源。
     */
    private val CONFIG_FILES = listOf(
        "/data/misc/apexdata/com.android.wifi/WifiConfigStoreSoftAp.xml",
        "/data/misc/wifi/WifiConfigStoreSoftAp.xml",
        "/data/misc/apexdata/com.android.wifi/softap.conf",
        "/data/misc/wifi/softap.conf",
        "/data/vendor/wifi/softap.conf",
        "/vendor/etc/wifi/softap.conf",
        "/data/vendor/wifi/hostapd/hostapd.conf",
        "/data/vendor/wifi/hostapd.conf",
        "/data/misc/wifi/hostapd.conf",
    )

    private val XML_STRING = Regex("""<string name="([^"]+)">([^<]*)</string>""")
    private val XML_INT = Regex("""<(?:int|long) name="([^"]+)" value="([^"]*)"\s*/>""")

    /**
     * 从车机热点配置文件里找热点名和密码。文件读不了（权限、不存在）就跳过。
     *
     * 每一路都要留一行日志：全都没读到时，诊断里得能看出是「文件不存在」「权限不够」还是「文件读到了但没有名称」，
     * 否则只看一句「配置文件没读到」，现场没法判断该补哪条来源（2026-12 车机热点一直读不到，就是因为这一步没有逐条打点）。
     */
    private fun romConfigFile(log: (String) -> Unit): Result? {
        var found = 0
        var readable = 0
        for (path in CONFIG_FILES) {
            val text = try {
                val file = File(path)
                if (!file.isFile) continue
                found++
                file.readText()
            } catch (e: Exception) {
                log("热点配置文件 $path 读不了（${e.javaClass.simpleName}）")
                continue
            }
            readable++
            val strings = LinkedHashMap<String, String>()
            XML_STRING.findAll(text).forEach { strings[it.groupValues[1]] = it.groupValues[2] }
            // 频段在 xml 里是 `<int name="Band" value="1" />`，跟字符串字段放进同一张表，取值时不用再分。
            // 不用 putIfAbsent：minSdk 23 上它是 API 24 才有的方法，Lint 会拦。
            XML_INT.findAll(text).forEach { match ->
                val key = match.groupValues[1]
                if (!strings.containsKey(key)) strings[key] = match.groupValues[2]
            }
            if (strings.isEmpty()) {
                // softap.conf 那种 `key=value` 的写法。
                for (line in text.lineSequence()) {
                    val trimmed = line.trim()
                    if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                    val separator = trimmed.indexOf('=')
                    if (separator <= 0) continue
                    strings[trimmed.substring(0, separator).trim()] = trimmed.substring(separator + 1).trim()
                }
            }
            val name = listOf("SSID", "ssid", "WifiApSsid", "ApSsid")
                .firstNotNullOfOrNull { key -> strings[key]?.takeIf { plausibleName(it) } }
            if (name == null) {
                log("热点配置文件：$path 读到了（${strings.size} 个字段），但没有像热点名的字段")
                continue
            }
            val passphrase = listOf("Passphrase", "passphrase", "PreSharedKey", "PresharedKey", "wpa_passphrase", "wpa_psk")
                .firstNotNullOfOrNull { key -> strings[key]?.takeIf { plausiblePassphrase(it) } }
                .orEmpty()
            val bandValue = listOf("Band", "band", "ApBand")
                .firstNotNullOfOrNull { key -> strings[key] }
            log("热点配置文件：$path 命中（名称${if (passphrase.isEmpty()) "有、密码没有" else "和密码都有"}）")
            return Result(name, passphrase, bandOfSoftAp(bandValue), Source.ROM_CONFIG_FILE)
        }
        // 这几个文件本来就只有系统身份读得到：普通应用跑出来是「一个都不存在」，别当成没找过。
        if (readable == 0) log("热点配置文件：试了 ${CONFIG_FILES.size} 个路径（存在 $found 个），都没有读到内容")
        return null
    }

    // ------------------------------------------------------------ 3. Settings 里的热点条目

    private val SETTINGS_NAME_KEYS = listOf(
        "soft_ap_ssid", "wifi_ap_ssid", "softap_ssid", "hotspot_ssid",
        // 车机厂商常自己起名（方易通这类 ROM 尤其爱用后三种写法），键名猜不全就干脆多列几个。
        "hotspot_name", "wifi_hotspot_ssid", "ap_ssid", "wifi_ap_name", "softap_name",
    )
    private val SETTINGS_SECRET_KEYS = listOf(
        "soft_ap_passphrase", "wifi_ap_passphrase", "soft_ap_password", "wifi_ap_password",
        "hotspot_password", "hotspot_passphrase", "soft_ap_pwd", "wifi_ap_pwd", "ap_password",
    )

    /** `Settings.Secure` / `Settings.Global` 里的热点条目：普通应用可读，不需要特权。 */
    private fun systemSettings(context: Context, log: (String) -> Unit): Result? {
        val resolver = runCatching { context.applicationContext.contentResolver }.getOrNull() ?: return null
        for (name in SETTINGS_NAME_KEYS) {
            val value = settingValue(resolver, name)?.takeIf { plausibleName(it) } ?: continue
            val secret = SETTINGS_SECRET_KEYS.firstNotNullOfOrNull { key ->
                settingValue(resolver, key)?.takeIf { plausiblePassphrase(it) }
            }.orEmpty()
            log("系统设置：命中 Settings 的 $name")
            return Result(value, secret, null, Source.SYSTEM_SETTINGS)
        }
        log("系统设置：Secure/Global 里试了 ${SETTINGS_NAME_KEYS.size} 个名字键，都没有热点名")
        return null
    }

    /** 先查 `Settings.Secure`，再查 `Settings.Global`；两张表都没有就是 null（读不了也按没有处理）。 */
    private fun settingValue(resolver: android.content.ContentResolver, key: String): String? = try {
        Settings.Secure.getString(resolver, key)?.takeIf { it.isNotBlank() }
            ?: Settings.Global.getString(resolver, key)?.takeIf { it.isNotBlank() }
    } catch (e: Exception) {
        null
    }

    // ------------------------------------------------------------ 4. 系统热点接口（要签名权限）

    /** 系统热点接口：安卓 11 起走 `getSoftApConfiguration()`，更早走 `getWifiApConfiguration()`。读不到就算了。 */
    private fun systemApi(context: Context, log: (String) -> Unit): Result? {
        val manager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (manager == null) {
            log("系统热点接口：没有 WiFi 服务")
            return null
        }
        if (Build.VERSION.SDK_INT >= ANDROID_11) {
            modern(manager, log)?.let { return it }
        }
        return legacy(manager, log)
    }

    /** 安卓 11 起：`getSoftApConfiguration()`（反射调用，与旧接口保持同一风格）。 */
    @SuppressLint("MissingPermission")
    private fun modern(manager: WifiManager, log: (String) -> Unit): Result? = try {
        val configuration = invoke(manager, "getSoftApConfiguration")
        val name = configuration?.let { invokeString(it, "getSsid") }
        if (name.isNullOrEmpty()) {
            log("系统热点接口：配置里没有名称")
            null
        } else {
            val band = configuration?.let { invokeInt(it, "getBand") }
            Result(
                networkName = name,
                passphrase = configuration?.let { invokeString(it, "getPassphrase") }.orEmpty(),
                band = band?.let { bandOf(it) },
                source = Source.SOFT_AP_CONFIGURATION,
            )
        }
    } catch (e: SecurityException) {
        log("系统热点接口：没有 NETWORK_SETTINGS 签名权限（正常，不是失败）")
        null
    } catch (e: NoSuchMethodException) {
        log("系统热点接口：这台车机没有 getSoftApConfiguration")
        null
    } catch (e: ReflectiveOperationException) {
        if (e is InvocationTargetException && e.targetException is SecurityException) {
            log("系统热点接口：没有 NETWORK_SETTINGS 签名权限（正常，不是失败）")
        } else {
            log("系统热点接口：${e.javaClass.simpleName}")
        }
        null
    } catch (e: RuntimeException) {
        log("系统热点接口：${e.javaClass.simpleName}")
        null
    }

    private fun invoke(target: Any, method: String): Any? =
        target.javaClass.getMethod(method).invoke(target)

    private fun invokeString(target: Any, method: String): String? = invoke(target, method) as? String

    private fun invokeInt(target: Any, method: String): Int? = invoke(target, method) as? Int

    /** 安卓 10 及以下：`getWifiApConfiguration()`（隐藏接口，反射）。 */
    @Suppress("DEPRECATION")
    private fun legacy(manager: WifiManager, log: (String) -> Unit): Result? = try {
        val method = WifiManager::class.java.getMethod("getWifiApConfiguration")
        val configuration = method.invoke(manager) as? WifiConfiguration
        val name = configuration?.SSID?.trim('"')
        if (name.isNullOrEmpty()) {
            log("系统热点接口（旧）：配置里没有名称")
            null
        } else {
            Result(
                networkName = name,
                passphrase = configuration.preSharedKey?.trim('"').orEmpty(),
                band = legacyBand(configuration),
                source = Source.LEGACY_CONFIGURATION,
            )
        }
    } catch (e: NoSuchMethodException) {
        log("系统热点接口（旧）：这台车机没有 getWifiApConfiguration")
        null
    } catch (e: SecurityException) {
        log("系统热点接口（旧）：没有 NETWORK_SETTINGS 签名权限（正常，不是失败）")
        null
    } catch (e: ReflectiveOperationException) {
        log("系统热点接口（旧）：${e.javaClass.simpleName}")
        null
    } catch (e: RuntimeException) {
        log("系统热点接口（旧）：${e.javaClass.simpleName}")
        null
    }

    /** 旧接口把频段放在隐藏字段 `apBand` 里（0 = 2.4 GHz，1 = 5 GHz）；读不到就是 null。 */
    private fun legacyBand(configuration: WifiConfiguration): WifiBand? = try {
        val field = configuration.javaClass.getField("apBand")
        if (field.getInt(configuration) == 1) WifiBand.GHZ_5 else WifiBand.GHZ_2
    } catch (e: ReflectiveOperationException) {
        null
    } catch (e: RuntimeException) {
        null
    }

    /** `SoftApConfiguration` 的频段常量：1 = 2.4 GHz，2 = 5 GHz，3 = 6 GHz，4 = 60 GHz。 */
    private fun bandOf(band: Int): WifiBand? = when (band) {
        1 -> WifiBand.GHZ_2
        2 -> WifiBand.GHZ_5
        // 6 GHz、60 GHz 手机连不上，按 5 GHz 报（只是给手机看一个大概频率，不影响连接）。
        3, 4 -> WifiBand.GHZ_5
        else -> null
    }

    /** 配置文件里的频段写法和系统常量一致（1 = 2.4 GHz，2 = 5 GHz），也兼容直接写 `2.4` / `5`。 */
    private fun bandOfSoftAp(value: String?): WifiBand? = when (value?.trim()?.lowercase()) {
        "1", "0", "2.4", "2.4g", "2g", "24" -> WifiBand.GHZ_2
        "2", "5", "5g", "5ghz", "50", "52" -> WifiBand.GHZ_5
        "3", "4" -> WifiBand.GHZ_5
        else -> null
    }

    /** 属性里写的频段：`2.4` / `2.4G` / `5` / `5G` / `GHZ_5` 之类。 */
    private fun bandOfText(value: String?): WifiBand? {
        val text = value?.trim()?.lowercase() ?: return null
        if (text.isEmpty()) return null
        return when {
            text.contains("5") && (text.contains("g") || text == "5" || text.contains("ghz")) -> WifiBand.GHZ_5
            text.contains("2") && (text.contains("4") || text.contains("g") || text == "2") -> WifiBand.GHZ_2
            else -> null
        }
    }

    // ------------------------------------------------------------ 5. 出厂默认值兜底

    /**
     * 前面几条都读不到时只留一行日志：刷机包内置的出厂默认热点长什么样（见 [DEFAULT_NETWORK_NAME] 的注释）。
     *
     * **不返回**这份配置：它只在车主没动过热点时才对，连过一次原厂 HiCar 之后名和密码都换过，按它连接一定失败。
     * 日志只给名称指纹和口令指纹，车主拿车机设置里显示的「热点名称」跟指纹对一下就知道兜底值对不对，
     * 对不上就在设置里手填。
     */
    private fun romBuiltIn(log: (String) -> Unit) {
        log(
            "读不到热点配置，设置页会提示车主手填。刷机包内置出厂默认值仅作比对参考（不用于连接）：" +
                "名称 ${HotspotProbe.nameFact(DEFAULT_NETWORK_NAME)}，口令长度 ${DEFAULT_PASSPHRASE.length}、" +
                "指纹 ${HotspotProbe.digest(DEFAULT_PASSPHRASE)}",
        )
    }

    // ------------------------------------------------------------ 值校验

    /** 像不像一个热点名称：1..32 个字符，且不是 0/1/true 这类开关值。 */
    private fun plausibleName(value: String): Boolean {
        val text = value.trim()
        if (text.isEmpty() || text.length > 32) return false
        if (text.lowercase() in NOT_A_NAME) return false
        return text.any { it.isLetterOrDigit() }
    }

    /** 像不像一个热点密码：WPA2 口令 8..63 个字符，或 64 位十六进制。 */
    private fun plausiblePassphrase(value: String): Boolean {
        val text = value.trim()
        if (text.lowercase() in NOT_A_SECRET) return false
        if (text.length in 8..63) return true
        return text.length == 64 && text.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
    }

    private val NOT_A_NAME = setOf("0", "1", "true", "false", "on", "off", "enable", "disable", "null", "none", "unknown")
    private val NOT_A_SECRET = setOf("none", "null", "disabled", "unknown", "n/a")
}
