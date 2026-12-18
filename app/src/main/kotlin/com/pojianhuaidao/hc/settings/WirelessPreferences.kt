package com.pojianhuaidao.hc.settings

import android.content.Context
import androidx.core.content.edit
import com.pojianhuaidao.hc.platform.log.Log
import com.pojianhuaidao.hc.platform.wifi.CarHotspotSettings
import com.pojianhuaidao.hc.platform.wifi.DirectGroupRules
import com.pojianhuaidao.hc.platform.wifi.LocalHotspotOwner
import com.pojianhuaidao.hc.platform.wifi.ShellHotspotHolder
import com.pojianhuaidao.hc.platform.wifi.SoftApConfigReader
import com.pojianhuaidao.hc.platform.wifi.LocalHotspotRules
import com.pojianhuaidao.hc.platform.wifi.WifiBand
import com.pojianhuaidao.hc.platform.wifi.WifiStatus
import java.security.SecureRandom
import kotlin.random.asKotlinRandom

/**
 * 无线连接方式与自动连接手机的设置（单独一个 SharedPreferences 文件）。开关切换立即生效。
 * 任意线程可读写。
 */
class WirelessPreferences(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val directGroupRandom = SecureRandom().asKotlinRandom()

    /**
     * 只用数据线连接：**已写死为关**（「连接方式」设置项已移除，见 [wiredOff]）。旧版存下的开关值不再读取，
     * 写进来也不生效，所以无线始终可走。留着这个属性只为兼容原有判定（[wiredOff] 是它反过来的一面）。
     */
    var wiredOnly: Boolean
        get() = false
        set(@Suppress("UNUSED_PARAMETER") value) = Unit

    /**
     * 关闭有线（默认关，即有线照常检测）：开着时整个应用不再检测、不再开始有线——插线不移交、不判断是否真插线、
     * 不要求 VPN，只用无线（[wiredOnly] 是反过来的旧开关，设置在界面上已移除）。
     */
    var wiredOff: Boolean
        get() = prefs.getBoolean(KEY_WIRED_OFF, false)
        set(value) = prefs.edit { putBoolean(KEY_WIRED_OFF, value) }

    /**
     * 自动连接手机（默认开；存储的键沿用旧名「蓝牙连上自动连接」）：手机和车机的经典蓝牙一连上（打电话、听歌用的那种连接），
     * 或者打开本应用时（含开机自动打开），车机主动去拨用无线连成功过的手机（[knownPhones]）。本应用没在运行时由系统拉起来。
     */
    var connectOnBluetooth: Boolean
        get() = prefs.getBoolean(KEY_CONNECT_ON_BLUETOOTH, true)
        set(value) = prefs.edit { putBoolean(KEY_CONNECT_ON_BLUETOOTH, value) }

    /**
     * 无线方式：现在只有 WiFi 直连组一条路，读恒为 `true`。
     *
     * 直连组把「手机加入哪个网络」这一段换成官方 HiCar 的直连组方式：车机建组做组主，把组名、组主 MAC、口令、频率写进
     * 「直连：」格式的连接串发给手机，手机按直连组加入后再连车机的 TCP 端口。蓝牙认证、端口监听、连接串下发的时机都不变。
     *
     * 车机自带热点那条备选路已删：实车日志显示手机只认 P2P 组主（`AddPeerRoleGoAbility`、`LegacyConnectGroup`），
     * 备选走不通，留在设置里只会让车主选错。写入口保留（设置页不再提供切换），写进去也是 `true`。
     */
    /** 无线方式：自动判定（默认）/ 强制车机热点 / 强制直连组，设置页可以手动切。 */
    var routeMode: WirelessRouteMode
        get() = when (prefs.getString(ROUTE_MODE_KEY, null)) {
            WirelessRouteMode.HOTSPOT.key -> WirelessRouteMode.HOTSPOT
            WirelessRouteMode.DIRECT.key -> WirelessRouteMode.DIRECT
            else -> WirelessRouteMode.AUTO
        }
        set(value) = prefs.edit { putString(ROUTE_MODE_KEY, value.key) }

    /** 旧开关，等价于「手动选了直连组」。 */
    var directGroupMode: Boolean
        get() = routeMode == WirelessRouteMode.DIRECT
        set(value) {
            routeMode = if (value) WirelessRouteMode.DIRECT else WirelessRouteMode.AUTO
        }

    /** 走直连组时为 true。 */
    val wifiDirect: Boolean get() = routeMode == WirelessRouteMode.DIRECT

    /**
     * 这次连接走哪条无线方式，按现场状态判：
     * 1. 设置里手动选了直连组 / 车机热点，就按选择走；
     * 2. 自动：读得到车机热点就走车机热点（复用它的名称和密码，不改车机热点）；
     * 3. 热点读不到、车机 WiFi 开着，就走直连组（车机建组做组主）；
     * 4. 两个都没有，返回 [WirelessRoute.None]，上层直接提示，不乱连。
     *
     * 每次判定都往应用日志写一行「无线方式判定」，把结论和原因记下来。
     */
    fun resolveRoute(): WirelessRoute {
        val mode = routeMode
        if (mode == WirelessRouteMode.DIRECT) {
            logWirelessVerdict(direct = true, hotspotName = null, note = "手动选了直连组，不进热点判定")
            return WirelessRoute.Direct("设置里手动选了 WiFi 直连组")
        }
        // 0.3.54：热点路线卡在「手机没连上车机端口」后，本次连接内改用直连组重来一次。
        // 只在紧接着的那一次连接里生效，不落盘、不跨会话（见 [forceDirectNextRoute]）。
        // 标记不在这里清：判定会被界面刷新等地方反复调用（[usesWifiDirect]），在这里清会被提前吃掉，
        // 真正的连接反倒又走回热点。清标记由拿到路线的那一方做（[consumeForceDirectOnce]）。
        if (mode == WirelessRouteMode.AUTO && forceDirectOnce) {
            logWirelessVerdict(
                direct = true,
                hotspotName = null,
                note = "本次热点路线卡在手机没连车机端口，本次连接内改用直连组重来一次",
            )
            return WirelessRoute.Direct("本次热点路线没通（手机进了热点但不连车机端口），改用直连组重来一次")
        }
        val hotspot = detectCarHotspot()
        if (hotspot != null) {
            // 0.3.54：热点开着就优先复用现成热点——车主现场的选择优先。
            // 0.3.51 曾按「上一次热点没连通」自动改走直连组，但那个记号一旦写下就一直留着（0.3.52 又把
            // 熄火/锁车打断也算成热点不通），结果热点这条路被永久降级，跟车主「热点开着优先复用」的要求相反。
            // 现在改回：热点读得到就用热点；热点这次真没通，由本次连接内切直连组兜（见上面的 [forceDirectOnce]）。
            logWirelessVerdict(
                direct = false,
                hotspotName = hotspot.networkName,
                note = "读到车机热点，复用它的名称和密码",
            )
            return WirelessRoute.Hotspot(hotspot, "车机热点已开，复用它的名称和密码")
        }
        if (mode == WirelessRouteMode.HOTSPOT) {
            val problem = hotspotProblemDetail()
            logWirelessVerdict(
                direct = false,
                hotspotName = null,
                note = "手动选了车机热点，但读不到热点配置（$problem）",
            )
            CarHotspotAutoReader.warmUp(appContext, force = true)
            // 0.3.50：以前不管什么原因都只说「请先在车机上打开热点」，车机重启后「远程调试」被固件关掉也一样——
            // 车主照着开热点也没用。读热点走的是本机 5555，这里按真实原因说人话。
            val hint = ShellHotspotHolder.failureHint()
            return if (hint != null) {
                WirelessRoute.None("手动选了车机热点，但读不到热点配置：$hint")
            } else {
                WirelessRoute.None("手动选了车机热点，但读不到热点配置：请先在车机上打开热点")
            }
        }
        val wifiOn = runCatching { WifiStatus.read(appContext).wifiEnabled }.getOrDefault(false)
        return if (wifiOn) {
            logWirelessVerdict(direct = true, hotspotName = null, note = "热点没读到，车机 WiFi 开着，走直连组")
            WirelessRoute.Direct("热点没开、车机 WiFi 开着，走直连组")
        } else {
            // 0.3.53：热点和 WiFi 都关着时以前直接报「开一个就能连」，等于把动手的活推回给车主。自动模式下
            // 这里照样走直连组：建组前 WiFi 关着会自动打开（只动开关，写日志），车主点一下就行。
            // 真开不起来时，直连组会把原因说清楚（见 WifiDirectGroup.wifiOffMessage）。
            logWirelessVerdict(
                direct = true,
                hotspotName = null,
                note = "热点没读到、车机 WiFi 关着，走直连组（建组前自动打开 WiFi）",
            )
            WirelessRoute.Direct("热点没开、车机 WiFi 关着，走直连组（建组前自动打开 WiFi）")
        }
    }

    /** 走直连组时为 true：这时 [carHotspotSettings] 返回 null。 */
    val usesWifiDirect: Boolean get() = resolveRoute() is WirelessRoute.Direct

    /** 上一次打过的判定行：内容没变就不再重复写日志。 */
    @Volatile
    private var lastVerdictLine: String? = null

    /** 把「无线方式判定」四路输入与结论写进应用日志（进诊断文件，不用 logcat）。 */
    private fun logWirelessVerdict(direct: Boolean, hotspotName: String?, note: String) {
        val manual = manualCarHotspotSettings() != null
        val opened = openedHotspotSettings() != null
        val cached = CarHotspotAutoReader.cached()
        val cachedFact = when {
            cached == null -> "无"
            !cached.confident -> "不可信（${cached.source.label}）"
            cached.networkName.isEmpty() -> "名称空（${cached.source.label}）"
            else -> "可用（${cached.source.label}）"
        }
        val line = "无线方式判定：直连=$direct，手填热点=" + yesNo(manual) +
            "，本进程热点=" + yesNo(opened) + "，自动读取缓存=$cachedFact" +
            "，热点名=" + (hotspotName?.let { "有（${it.length} 字）" } ?: "无") + " → $note"
        if (line == lastVerdictLine) return
        lastVerdictLine = line
        Log.i(HOTSPOT_TAG, line)
    }

    /**
     * 0.3.49：手动选了车机热点却读不到配置时，把四路输入各自的状态压成一行写进诊断日志。
     *
     * 现场最怕的是「热点明明开着、App 只说读不到」：车主导出的诊断文件里没有能对上的证据，只能再连一次车机复现。
     * 这里把车机 WiFi 开关、手填是否齐、本进程自己开的热点、自动读取缓存来源、上次真读到的兜底值一次写清楚。
     */
    private fun hotspotProblemDetail(): String {
        val opened = runCatching { openedHotspotSettings() != null }.getOrDefault(false)
        val auto = CarHotspotAutoReader.cached()
        val autoFact = when {
            auto == null -> "无"
            !auto.confident -> "不可信（" + auto.source.label + "）"
            auto.networkName.isEmpty() -> "名称空（" + auto.source.label + "）"
            else -> "可用（" + auto.source.label + "）"
        }
        val wifi = runCatching { WifiStatus.read(appContext).wifiEnabled }.getOrDefault(false)
        val adbFact = ShellHotspotHolder.failureHint() ?: "上次没失败"
        return "车机WiFi=" + yesNo(wifi) +
            "，手填名称=" + yesNo(carHotspotName.isNotEmpty()) +
            "，手填口令=" + yesNo(carHotspotPassword.isNotEmpty()) +
            "，本进程热点=" + yesNo(opened) +
            "，自动读取=" + autoFact +
            "，网络ADB=" + adbFact +
            "，上次真读到的兜底=" + yesNo(CarHotspotAutoReader.usedLastGood())
    }

    private fun yesNo(value: Boolean) = if (value) "是" else "否"

    /** 无线方式是不是「车机自带热点」：走直连组时为 false。 */
    val carHotspot: Boolean get() = !usesWifiDirect

    /** 车机自带热点的名称（车主填的，原样）。 */
    var carHotspotName: String
        get() = prefs.getString(KEY_CAR_HOTSPOT_NAME, null).orEmpty()
        set(value) = prefs.edit { putString(KEY_CAR_HOTSPOT_NAME, value) }

    /** 车机自带热点的密码（车主填的，原样；不写日志）。 */
    var carHotspotPassword: String
        get() = prefs.getString(KEY_CAR_HOTSPOT_PASSWORD, null).orEmpty()
        set(value) = prefs.edit { putString(KEY_CAR_HOTSPOT_PASSWORD, value) }

    /** 车机自带热点开在 5 GHz（默认）还是 2.4 GHz：报给手机的频率按它推测。 */
    var carHotspotFiveGhz: Boolean
        get() = prefs.getBoolean(KEY_CAR_HOTSPOT_5G, true)
        set(value) = prefs.edit { putBoolean(KEY_CAR_HOTSPOT_5G, value) }

    /**
     * 车机自带热点的 BSSID（车主手填，原样存；不写日志）。保底用：系统回报得到真 BSSID 时以系统的为准，
     * 系统报不出来才用它。留空表示不填。
     */
    var carHotspotBssid: String
        get() = prefs.getString(KEY_CAR_HOTSPOT_BSSID, null).orEmpty()
        set(value) = prefs.edit { putString(KEY_CAR_HOTSPOT_BSSID, value) }

    /**
     * 车机自带热点的信道（车主手填，原样存）。保底用：系统回报得到真实频率时以系统的为准。
     * 留空表示不填。
     */
    var carHotspotChannel: String
        get() = prefs.getString(KEY_CAR_HOTSPOT_CHANNEL, null).orEmpty()
        set(value) = prefs.edit { putString(KEY_CAR_HOTSPOT_CHANNEL, value) }

    /**
     * 退出时按原配置重新打开车机热点（默认关）：设置页「启动」组里的「退出时重新打开车机热点」。
     *
     * 打开后，退出 HiCar（首页「退出」按钮、首页返回键、最近任务划掉）时先停连接，再经车机本机的网络 ADB 调系统的
     * `startTethering`，用系统里存着的名称、口令、频段把热点打开，名称和口令都不改、也不写日志；关着时只停连接，
     * 直接结束进程，不碰热点。
     *
     * 键名沿用旧版「连接前重开一次车机热点」那一个（车机上存过的值继续有效），语义改成退出时重开：连接前重开这一版本
     * 已经不再执行（`WirelessController` 里 `carHotspotRebuild` 恒为 false，与退出重开互不影响）。
     *
     * 重开一律静默执行，不申请 ADB 授权、不弹「允许调试吗」；车机没开网络 ADB 或没授权时只记日志，照样退出，不挡车主下车。
     */
    var carHotspotRebuild: Boolean
        get() = prefs.getBoolean(KEY_CAR_HOTSPOT_REBUILD, false)
        set(value) = prefs.edit { putBoolean(KEY_CAR_HOTSPOT_REBUILD, value) }

    /**
     * 下一次无线连接用的车机自带热点（照原版：车机热点是车机系统里本来就开着的那一个，这里只读、不改车机设置）。
     *
     * 名称和口令先用设置页手填的；手填的没填齐，就用系统里存的热点配置读出来的真值（[CarHotspotAutoReader]，
     * 走系统属性、配置文件、系统设置几层兜底，只读）。都拿不到就返回 null，这次仍按直连组走。
     */
    /** 本次连接要用的车机热点配置：走直连组时为 null（上层据此建直连组）。 */
    fun carHotspotSettings(): CarHotspotSettings? = (resolveRoute() as? WirelessRoute.Hotspot)?.settings

    /** 车机热点到底拿不拿得到（手填 → 系统里存的 → 本进程自己开好的），与本次走哪条路无关。 */
    private fun detectCarHotspot(): CarHotspotSettings? {
        val (manualBssid, manualChannel) = manualHotspotExtras()
        manualCarHotspotSettings()?.let {
            return CarHotspotSettings(it.networkName, it.passphrase, it.band, manualBssid, manualChannel)
        }
        openedHotspotSettings()?.let { return it }
        val auto = CarHotspotAutoReader.cached()
        if (auto == null || !auto.confident || auto.networkName.isEmpty()) {
            CarHotspotAutoReader.warmUp(appContext)
            return null
        }
        // 0.3.54：兜底值只证明「上次读到过车机热点」，不能证明这次热点开着。车主定的规则是
        // 「热点开着优先复用现成热点，热点没开走直连」，所以只凭兜底值不选热点路线 ——
        // 否则热点关着也照样走热点（0.3.53 第 1 次连接就是这样，WiFi 关着还去建热点组）。
        if (auto.source == SoftApConfigReader.Source.LAST_GOOD) {
            Log.i(HOTSPOT_TAG, "车机热点只有上次存下的兜底值（没有活证据说明这次开着），本次不选热点路线")
            CarHotspotAutoReader.warmUp(appContext)
            return null
        }
        return CarHotspotSettings(
            auto.networkName,
            auto.passphrase,
            auto.band ?: defaultHotspotBand(),
            manualBssid,
            manualChannel,
            auto.channel,
        )
    }

    /**
     * 0.3.34：本进程自己开好的热点真值（网络名 + 密码 + 频率）。
     *
     * 车机热点这条无线方式以前只认「手填」和「系统里存的热点配置」两路：热点是 HiCar 自己开的时候，
     * 系统根本没把网络名和密码写进配置文件，于是两路都空、只能退回直连组。热点开好时这里一定有值。
     */
    private fun openedHotspotSettings(): CarHotspotSettings? {
        val hotspot = LocalHotspotOwner.existing()?.lastReady ?: return null
        if (hotspot.networkName.isEmpty() || hotspot.passphrase.isEmpty()) return null
        val (manualBssid, manualChannel) = manualHotspotExtras()
        val band = if (hotspot.frequencyMhz >= 5000) WifiBand.GHZ_5 else WifiBand.GHZ_2
        return CarHotspotSettings(hotspot.networkName, hotspot.passphrase, band, manualBssid, manualChannel, 0)
    }

    /** 设置里手工填的车机热点；名称或密码没填都算没填（手填的按有密码的热点处理）。 */
    private fun manualCarHotspotSettings(): CarHotspotSettings? {
        val name = carHotspotName
        val password = carHotspotPassword
        if (name.isEmpty() || password.isEmpty()) return null
        return CarHotspotSettings(name, password, defaultHotspotBand())
    }

    /**
     * 设置页手填的热点 BSSID 和信道：格式合法才算填了（[LocalHotspotRules.manualBssid]、
     * [LocalHotspotRules.manualChannel]）；填错的不进连接串，只当没填。
     */
    private fun manualHotspotExtras(): Pair<String?, Int> =
        LocalHotspotRules.manualBssid(carHotspotBssid) to LocalHotspotRules.manualChannel(carHotspotChannel)

    private fun defaultHotspotBand(): WifiBand = if (carHotspotFiveGhz) WifiBand.GHZ_5 else WifiBand.GHZ_2

    /**
     * 直连组名与口令（照原版车机热点的做法：名称、密码是固定的一份，不每次连接都换）。
     *
     * 第一次要用时生成一份并写盘，之后每次建组都用这一份，手机记住的就是同一个组；换一份走
     * [resetDirectGroupIdentity]。Android 10 起系统才允许指定组名和口令，Android 6~9 由系统生成、建组后读回。
     */
    val directGroupName: String
        get() = storedDirectGroupValue(KEY_DIRECT_GROUP_NAME) { DirectGroupRules.networkName(directGroupRandom) }

    val directGroupPassphrase: String
        get() = storedDirectGroupValue(KEY_DIRECT_GROUP_PASS) { DirectGroupRules.passphrase(directGroupRandom) }

    /** 换一份新的组名和口令（旧的那份作废）。 */
    @Synchronized
    fun resetDirectGroupIdentity() {
        prefs.edit {
            putString(KEY_DIRECT_GROUP_NAME, DirectGroupRules.networkName(directGroupRandom))
            putString(KEY_DIRECT_GROUP_PASS, DirectGroupRules.passphrase(directGroupRandom))
        }
    }

    @Synchronized
    private fun storedDirectGroupValue(key: String, generate: () -> String): String {
        prefs.getString(key, null)?.takeIf { it.isNotEmpty() }?.let { return it }
        val value = generate()
        prefs.edit { putString(key, value) }
        return value
    }


    /**
     * 自动判定用的「热点这条路不通」记号（毫秒时间戳，0 = 没有）。
     *
     * 只在一种情况下记：走的是车机自带热点、结束原因是「手机加入 WiFi」这一步失败——也就是手机已经进了热点、
     * 却始终没连车机的数据端口（2026-12 三天实车日志全是这个形态）。同一天改走直连组能立刻投屏，
     * 说明这条路在本车固件上走不通，AUTO 不该每次都先撞一遍。
     */
    var hotspotJoinFailureAt: Long
        get() = prefs.getLong(KEY_HOTSPOT_JOIN_FAILED_AT, 0L)
        private set(value) = prefs.edit {
            if (value <= 0L) remove(KEY_HOTSPOT_JOIN_FAILED_AT) else putLong(KEY_HOTSPOT_JOIN_FAILED_AT, value)
        }

    /**
     * 上一次热点模式是不是卡在「手机没连车机端口」。
     *
     * 0.3.54 起只用于界面说明与诊断留痕：判定路由不再看它——热点开着就优先复用现成热点，
     * 热点这次真没通，由本次连接内的 [forceDirectNextRoute] 切直连组兜一次。
     */
    val hotspotModeKnownBroken: Boolean get() = hotspotJoinFailureAt > 0L

    /** 热点模式卡在「手机没连车机端口」：记下时间（只留痕，不再影响路由）。 */
    fun recordHotspotJoinFailure(nowMillis: Long = System.currentTimeMillis()) {
        hotspotJoinFailureAt = nowMillis
    }

    /** 0.3.54：本次连接内改用直连组重来一次的一次性开关：消费即失效，不落盘、不跨会话。 */
    @Volatile
    private var forceDirectOnce: Boolean = false

    /**
     * 0.3.54：让紧接着的那一次连接改走直连组。
     *
     * 用于「走的是车机热点、手机进了热点却始终没连上车机数据端口」：收尾后用直连组重来一次，
     * 车主点一下就能连上，不用自己切无线方式。与 [hotspotModeKnownBroken] 的区别是它只影响这一次，
     * 不会把热点这条路永久降级——下次开始连接，热点开着还是优先走热点。
     *
     * 车主在设置里手动钉死「车机自带热点」时不接受，返回 false。
     */
    fun forceDirectNextRoute(): Boolean {
        if (routeMode == WirelessRouteMode.HOTSPOT) return false
        forceDirectOnce = true
        return true
    }

    /**
     * 0.3.54：一次性直连已经被真正用掉了（拿到路线、真开始连的那一方调用）。
     *
     * [resolveRoute] 只读不清，界面刷新反复判定也不会把标记吃掉；清标记落在这里，见 [forceDirectOnce]。
     */
    fun consumeForceDirectOnce() {
        forceDirectOnce = false
    }

    /** 热点模式真投屏成功过：清掉记号，恢复「读得到热点就用热点」。 */
    fun clearHotspotJoinFailure() {
        hotspotJoinFailureAt = 0L
    }

    /** 用无线连成功过（投屏开始过）的手机的蓝牙地址（大写），最近连成功的在最后。「自动连接手机」只拨这些手机。 */
    val knownPhoneList: List<String>
        get() = prefs.getString(KEY_KNOWN_PHONES, null)?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()

    val knownPhones: Set<String> get() = knownPhoneList.toSet()

    /** 最近一次用无线连成功的手机（大写的蓝牙地址）：打开本应用时拨它。 */
    val lastPhone: String? get() = knownPhoneList.lastOrNull()

    /** 记下一台连成功的手机，当作最近那台；最多记 [MAX_KNOWN_PHONES] 台，多了丢掉最早的。返回这台手机是不是第一次记下。 */
    @Synchronized
    fun rememberPhone(address: String): Boolean {
        val key = address.trim().uppercase()
        val known = knownPhoneList
        val next = (known - key + key).takeLast(MAX_KNOWN_PHONES)
        prefs.edit { putString(KEY_KNOWN_PHONES, next.joinToString(",")) }
        return key !in known
    }

    /**
     * 旧设置「无线自动回连」：车机空闲时发 BLE 广播、开蓝牙监听，等手机自己连上来。已不再自动进入，设置页去掉了这一项，
     * 相关代码待删。
     */
    var autoReconnect: Boolean
        get() = prefs.getBoolean(KEY_AUTO_RECONNECT, true)
        set(value) = prefs.edit { putBoolean(KEY_AUTO_RECONNECT, value) }

    /**
     * 调试：每隔多少秒换一个序列号重新发布广播，0 表示不重发。默认 120 秒：手机把序列号变了的广播当成新的发现，
     * 第一次没连上时会再处理一次；代价是旁边没配对过的手机每次都会再弹一次「发现车机」。
     */
    var republishSeconds: Int
        get() = prefs.getInt(KEY_REPUBLISH_SECONDS, DEFAULT_REPUBLISH_SECONDS).coerceIn(0, MAX_REPUBLISH_SECONDS)
        set(value) = prefs.edit { putInt(KEY_REPUBLISH_SECONDS, value.coerceIn(0, MAX_REPUBLISH_SECONDS)) }

    /**
     * 调试：广播里声明「车机用随机地址广播」（默认关）。只在确认车机的广播发送地址不是真实蓝牙地址时试，
     * 手机看到它以后怎么找车机没有验证。
     */
    var declareRandomAddress: Boolean
        get() = prefs.getBoolean(KEY_RANDOM_ADDRESS, false)
        set(value) = prefs.edit { putBoolean(KEY_RANDOM_ADDRESS, value) }

    /** 调试：和广播一起挂 GATT 服务（默认开）。实测的手机回连不用它；关掉用来对照。 */
    var gattServer: Boolean
        get() = prefs.getBoolean(KEY_GATT, true)
        set(value) = prefs.edit { putBoolean(KEY_GATT, value) }

    /**
     * 用户点过「退出应用」：此后所有后台入口（界面自动扫码、手机蓝牙连上、开机静默连接、回到前台）都不再主动邀请手机，
     * 直到用户自己点「开始」或在设置里点「新增」。宏普达车机退出是休眠、进程被杀后系统又会把界面拉起来，
     * 只靠内存标记挡不住「锁车后手机还在收到 HiCar 连接邀请」。
     */
    var userExited: Boolean
        get() = prefs.getBoolean(KEY_USER_EXITED, false)
        set(value) = prefs.edit { putBoolean(KEY_USER_EXITED, value) }

    /**
     * 这台车机的「外部供电」信号靠不靠得住：见过一次 `BatteryManager.isCharging == true` 就记成 true。
     *
     * 宏普达这类整车供电、没有电池的车机常年报 false（12-09 07:00 那份日志就是开机瞬间被打成休眠），
     * 所以断电不能无条件当「熄火」；但另一些机器（12-11 21:19 那份日志里 21:14 报「有」、21:19 报「断了」）
     * 这个信号是真能翻转的，那时断电就该停播。只有先见过「有电」才信「断电」，两边都不误伤。
     */
    var powerSignalUsable: Boolean
        get() = prefs.getBoolean(KEY_POWER_SIGNAL_USABLE, false)
        set(value) = prefs.edit { putBoolean(KEY_POWER_SIGNAL_USABLE, value) }

    /**
     * 屏幕黑着、又没有手机连着，超过这么多分钟就自动停广播与重试（0 = 不停）。默认 [DEFAULT_SLEEP_STOP_MINUTES]：
     * 保守值，够车主下车锁车用，又不会在服务区临时熄火时把自动回连关掉。
     */
    var sleepStopMinutes: Int
        get() = prefs.getInt(KEY_SLEEP_STOP_MINUTES, DEFAULT_SLEEP_STOP_MINUTES).coerceIn(0, MAX_SLEEP_STOP_MINUTES)
        set(value) = prefs.edit { putInt(KEY_SLEEP_STOP_MINUTES, value.coerceIn(0, MAX_SLEEP_STOP_MINUTES)) }

    companion object {
        const val DEFAULT_REPUBLISH_SECONDS = 120
        const val MAX_REPUBLISH_SECONDS = 3600

        /** 设置页给的几个重新发布间隔（秒）。 */
        val REPUBLISH_CHOICES = intArrayOf(0, 30, 120, 600)

        /** 屏幕黑着又没有手机连着，默认这么久之后自动停广播与重试（分钟）：保守值。 */
        const val DEFAULT_SLEEP_STOP_MINUTES = 10
        const val MAX_SLEEP_STOP_MINUTES = 120

        /** 无线方式判定与热点读取共用的日志 tag（和 [CarHotspotAutoReader] 一致，诊断文件里一眼能串起来）。 */
        private const val HOTSPOT_TAG = "HiCar-Hotspot"

        private const val FILE = "hicar-wireless"
        private const val KEY_WIRED_ONLY = "wired_only"
        private const val KEY_WIRED_OFF = "wired_off"
        private const val KEY_WIFI_DIRECT = "wifi_direct"

        /** 无线方式：车机自带热点（默认）还是 WiFi 直连组（[directGroupMode]）。 */
        private const val KEY_DIRECT_GROUP = "direct_group_mode"
        private const val KEY_DIRECT_GROUP_NAME = "direct_group_name"
        private const val KEY_DIRECT_GROUP_PASS = "direct_group_pass"
        private const val KEY_CAR_HOTSPOT = "car_hotspot"
        private const val KEY_CAR_HOTSPOT_NAME = "car_hotspot_name"
        private const val KEY_CAR_HOTSPOT_PASSWORD = "car_hotspot_password"
        private const val KEY_CAR_HOTSPOT_5G = "car_hotspot_5g"
        private const val KEY_CAR_HOTSPOT_BSSID = "car_hotspot_bssid"
        private const val KEY_CAR_HOTSPOT_CHANNEL = "car_hotspot_channel"
        private const val KEY_CAR_HOTSPOT_REBUILD = "car_hotspot_rebuild"
        private const val KEY_CONNECT_ON_BLUETOOTH = "connect_on_bluetooth"
        private const val KEY_AUTO_RECONNECT = "auto_reconnect"

        /** 自动判定用的「热点模式卡在手机没连车机端口」记号（时间戳，0 或没有 = 没发生过）。 */
        private const val KEY_HOTSPOT_JOIN_FAILED_AT = "hotspot_join_failed_at"

        private const val KEY_KNOWN_PHONES = "known_phones"

        /** 「连成功过的手机」最多记几台。 */
        const val MAX_KNOWN_PHONES = 5

        /**
         * 系统支持「WiFi 直连」这种无线方式：要按指定频率建组。安卓 10 起有公开接口；安卓 6～9 靠系统内部的设信道接口，
         * 有的车机不认，建组时会明说（见 WifiDirectGroupOwner）。所以 HiCar 支持的系统（安卓 6 起）都算支持。
         */
        val wifiDirectSupported: Boolean get() = true
        private const val KEY_REPUBLISH_SECONDS = "debug_beacon_republish_seconds"
        private const val KEY_RANDOM_ADDRESS = "debug_beacon_random_address"
        private const val KEY_GATT = "debug_beacon_gatt"

        /** 用户点过退出应用（后台入口一律不再邀请手机）。 */
        private const val KEY_USER_EXITED = "user_exited"

        /** 这台车机的「外部供电」信号见过「有电」：之后断电才当熄火（见 [powerSignalUsable]）。 */
        private const val KEY_POWER_SIGNAL_USABLE = "power_signal_usable"

        /** 屏幕黑着又没手机连着，多少分钟后自动停广播与重试。 */
        private const val KEY_SLEEP_STOP_MINUTES = "sleep_stop_minutes"
    }
}

/** 无线方式的三种选择：自动判定 / 强制车机热点 / 强制直连组。 */
enum class WirelessRouteMode(val key: String) {
    AUTO("auto"),
    HOTSPOT("hotspot"),
    DIRECT("direct"),
}

/** 自动判定出来的实际路线。 */
sealed class WirelessRoute {
    /** 走车机自带热点：复用 [settings] 里的名称和密码，不改车机热点。 */
    data class Hotspot(val settings: CarHotspotSettings, val note: String) : WirelessRoute()

    /** 走 WiFi 直连组：车机建组做组主。 */
    data class Direct(val note: String) : WirelessRoute()

    /** 热点和 WiFi 都没有：给提示，不建立连接。 */
    data class None(val reason: String) : WirelessRoute()

    /** 这次判定的结果，写日志用。 */
    fun describe(): String = when (this) {
        is Hotspot -> "车机自带热点（${settings.networkName}）：$note"
        is Direct -> "WiFi 直连组：$note"
        is None -> "没有可用无线方式：$reason"
    }
}

/** 无线方式设置的存储键。 */
private const val ROUTE_MODE_KEY = "wireless_route_mode"
