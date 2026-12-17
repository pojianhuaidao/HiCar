package com.pojianhuaidao.hc.platform.wifi

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.pojianhuaidao.hc.core.nearby.WifiChannels
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException
import java.security.SecureRandom
import java.util.Collections
import kotlin.random.asKotlinRandom

/** 建好的直连组，全部原样写进给手机的连接串。toString 带组名、口令只给位数（口令明文不进日志）。 */
class DirectGroup(
    /** 组主在直连网卡上的 IPv4（一般是 192.168.49.1），手机连它。 */
    val localIp: String,
    /** 组名（`DIRECT-` 开头）。 */
    val networkName: String,
    /** 组主 MAC，写进连接串 BSSID 的位置。 */
    val ownerMac: String,
    /** WPA2-PSK 口令。 */
    val passphrase: String,
    /** 组的频率：安卓 10 起是系统交回的真实值，安卓 6～9 是指定的信道（见 [frequencyReadBack]）。 */
    val frequencyMhz: Int,
    val interfaceName: String,
    val macSource: DirectMacSource,
    /** 按哪个频率申请的；null 表示没指定、由系统定。 */
    val requestedMhz: Int?,
    /** [frequencyMhz] 是系统交回的真实值；false 时是指定的信道（安卓 6～9 读不回组的频率）。 */
    val frequencyReadBack: Boolean = true,
) {
    /** 频率从哪来，一句话（日志用）。 */
    val frequencySource: String get() = if (frequencyReadBack) "系统交回的真实频率" else "指定的信道（这版系统读不回组的实际频率）"

    override fun toString() =
        "DirectGroup($localIp，$frequencyMhz MHz（申请 ${requestedMhz ?: "由系统定"}，$frequencySource），网卡 $interfaceName，" +
            "组主 MAC ${MacText.mask(ownerMac)}（${macSource.label}），组名 $networkName，口令 ${passphrase.length} 位"
}

/** 直连组的事件，都在 [WifiDirectGroupOwner] 的工作线程上回调。 */
interface DirectGroupEvents {
    /** 组建好了，[group] 是实际信息。 */
    fun onReady(group: DirectGroup)

    /** 没建成。 */
    fun onFailed(message: String)

    /** 建好以后组没了。 */
    fun onLost(message: String)
}

/**
 * 建直连组前把车机 WiFi 打开用的通道。
 *
 * 车机自带热点开着时，系统往往把 WiFi 关掉（网卡被热点占住）；直连组要 WiFi 开才能建。车主不想每次连接前自己去
 * 设置里点一次，所以由调用方给一个能打开开关的通道（车机上是本机 shell）。**只动 WiFi 开关**，不碰热点的名称、
 * 口令、频段——热点是车主开的，改配置会让他手机上存的密码失效。
 */
fun interface WifiSwitch {
    /**
     * 让系统打开 WiFi。返回 null 表示已经打开（调完用真值复查过，或至少命令跑通了）；否则返回给车主看的一句话，
     * 说明为什么打不开。
     */
    fun turnOn(): String?
}

/**
 * 车机建 WiFi 直连组、自己当组主。用法同 [LocalHotspotHandle]：[start] 开始建，[stop] 拆掉；每次连接新建一个，用完即弃。
 * 手机作为组成员加入，车机自己连着的 WiFi 不断。
 *
 * 手机要知道组在哪个频率，所以组的频率必须是确定的：
 * - 安卓 10 起：按公开接口指定组名、口令和频率建组，建好后读回实际频率。
 * - 安卓 6～9：没有公开的指定频率的接口，先用系统内部的「设直连信道」接口指定工作信道（见 [LegacyP2pChannels]），
 *   再按老接口建组，组名和口令由系统生成；这两个版本读不回组的频率，按指定的信道报给手机。有的车机系统不认这个接口，
 *   建组时明说没建成。指定的信道在拆组后设回不限制。
 *
 * - 建之前先拆掉残留的组（进程被杀后系统可能还留着上次的组），并确认拆干净；
 * - 依次试频率（安卓 10 起按 [DirectGroupRules.plan]，安卓 6～9 按 [DirectGroupRules.pinnedPlan]）：系统拒绝、
 *   或申请后 [GROUP_WAIT_MS] 内组没建好，就拆掉换下一个；
 * - 建好后从系统读回组名、口令、网卡名（安卓 10 起还有实际频率），再读网卡上的 IPv4 和硬件地址（组主 MAC）；
 * - 组在期间按住车机的蜂窝网络请求：有自带 4G 的车机，手机关热点时车机的默认网络会切到 4G，之后 4G 退到后台，
 *   30 秒后系统会清掉当时建的连接，直连上的投屏连接也在内；按住 4G 就不会退到后台（HC 助手在比亚迪车机上实测过）；
 * - 建好后每 [WATCH_MS] 查一次组还在不在，没了报 [DirectGroupEvents.onLost]。
 *
 * 权限：安卓 12 及以下要精确位置（无线本来就要），13 起要「附近的 WiFi 设备」，由调用方在开始前确认；没有时系统抛异常，
 * 按没建成报。
 * 线程：自己的工作线程；系统回调和 [DirectGroupEvents] 都在这条线程上。
 */
@SuppressLint("MissingPermission")
class WifiDirectGroupOwner(
    context: Context,
    private val events: DirectGroupEvents,
    /** 固定的组名：给了就每次建组都用它（不再每次连接重新生成）。null 表示随机生成。 */
    private val fixedName: String? = null,
    /** 固定的口令：与 [fixedName] 成对使用。null 表示随机生成。 */
    private val fixedPass: String? = null,
    /** WiFi 关着时自动打开它用的通道。null 表示不自动开，关着就照旧报错。 */
    private val wifiSwitch: WifiSwitch? = null,
    private val log: (String) -> Unit,
) : LocalHotspotHandle {
    private val app: Context = context.applicationContext ?: context
    private val thread = HandlerThread("HiCar-Direct").also { it.start() }
    private val handler = Handler(thread.looper)
    private val random = SecureRandom().asKotlinRandom()

    // ---------------------------------------------------------------- 以下只在工作线程上访问

    private enum class Stage { IDLE, CLEARING, CREATING, WAITING_GROUP, READY, ENDED }

    private var stage = Stage.IDLE
    private var stopped = false
    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var plan: List<Int?> = emptyList()
    private var index = 0
    private var requested: Int? = null
    private var name = ""
    private var pass = ""
    private var deadline = 0L

    /** 本次申请建组的等待时长（按第几个频率算，见 [groupWaitMs]），只用于日志与宽限判定。 */
    private var waitMs = 0L

    /** 本次申请已经给过「组出现了但还没就绪」的宽限。 */
    private var settled = false

    /** 安卓 6～9 上本次指定过直连信道，拆组后要设回不限制。 */
    private var pinned = false

    /** 已经试过自动打开 WiFi：只试一次，免得反复弹命令。 */
    private var wifiTurnTried = false

    /** 自动打开 WiFi 失败的原因，给车主看的一句话。 */
    private var wifiTurnProblem: String? = null

    /** 安卓 6～9：等系统回话的那次「指定信道」的序号；系统的直连没开时不回话，到点按没建成报。 */
    private var pinRequest = 0
    private var cellular: ConnectivityManager.NetworkCallback? = null
    private val poll = Runnable { pollGroup() }
    private val watch = Runnable { watchGroup() }

    /** 建好的组：盯组时读不到组信息，就按它的网卡和地址确认组还在不在。 */
    private var built: DirectGroup? = null

    /** 「读不到组信息、按网卡地址确认」已经记过一笔。 */
    private var hiddenInfoNoted = false

    /**
     * 系统定位开关关着时记下的那句提示（安卓 8～12 上建直连组要定位打开）。
     *
     * 不在这里直接判死：定位关着不一定每个 ROM 都拦，能连的不能因为这句提示就不连。但一路都建不起来时，
     * 这句话要进最后的失败原因，否则用户只看到「试过的频率都没建成」，最可能的原因反而藏在日志里。
     */
    private var locationHint: String? = null

    override fun start() {
        handler.post { begin() }
    }

    override fun stop() {
        handler.post { end() }
    }

    private fun begin() {
        if (stopped || stage != Stage.IDLE) return
        val m = app.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager ?: return fail("这台车机没有 WiFi 直连服务")
        val ch = try {
            m.initialize(app, thread.looper) { if (!stopped) lose("系统的 WiFi 直连服务断开了") }
        } catch (e: RuntimeException) {
            return fail("连不上系统的 WiFi 直连服务：${describe(e)}")
        } ?: return fail("连不上系统的 WiFi 直连服务")
        manager = m
        channel = ch
        deadline = now() + WIFI_ON_WAIT_MS
        waitWifiOn()
    }

    /**
     * 建组要车机 WiFi 开着。这台车开过本地热点后 WiFi 会被关掉、停热点一两秒后才回来，所以关着时先等一会儿；
     * 等不到就自己开（[wifiSwitch]）：车机自带热点开着时 WiFi 往往一直是关的，让车主每次手动去设置里点一次不现实。
     * 自动打开也只动开关，不改热点的名称、口令、频段。开也开不成才明说，不让每个频率挨个被拒。
     */
    private fun waitWifiOn() {
        if (stopped || stage != Stage.IDLE) return
        val on = wifiEnabled()
        if (!on) {
            if (now() < deadline) {
                handler.postDelayed({ waitWifiOn() }, POLL_MS)
                return
            }
            // 0.3.53：这里原来只等到点就 fail，实车 12-17 07:40 那次的直连组是车主自己手动开 WiFi 才建起来的，
            // 0.3.52 把它当成「直连组不依赖 WiFi 开关」，判断错了。现在改成自己开：只试一次，全程写日志。
            if (!wifiTurnTried && wifiSwitch != null) {
                turnWifiOn()
                return
            }
            return fail(wifiOffMessage())
        }
        checkLocation()
        val station = stationFrequency()
        plan = if (legacy) DirectGroupRules.pinnedPlan(station, fiveGhzSupported()) else DirectGroupRules.plan(station)
        log(
            "开始建直连组：车机 WiFi ${if (station > 0) "连在 $station MHz" else "没连"}，" +
                "依次试 ${plan.joinToString("、") { it?.let { mhz -> "$mhz" } ?: "由系统定" }}" +
                if (legacy) "（安卓 6～9：先用系统内部接口指定信道再建组）" else "",
        )
        stage = Stage.CLEARING
        groupInfo { group ->
            if (group == null) return@groupInfo attempt(0)
            log("先拆掉残留的直连组（${if (group.isGroupOwner) "本机是组主" else "本机是组成员"}）")
            deadline = now() + CLEAR_WAIT_MS
            removeGroup { waitCleared() }
        }
    }

    private fun waitCleared() {
        if (stopped || stage != Stage.CLEARING) return
        groupInfo { group ->
            when {
                group == null -> attempt(0)
                now() < deadline -> handler.postDelayed({ waitCleared() }, POLL_MS)
                else -> {
                    log("残留的直连组 ${CLEAR_WAIT_MS / 1000} 秒内没拆掉，照样试建")
                    attempt(0)
                }
            }
        }
    }

    /**
     * 让系统把 WiFi 打开。只试一次（[wifiTurnTried]），成功与否都写日志，改造了车主车机就要留下痕迹。
     * 打开以后不是立刻建组，而是回到 [waitWifiOn] 等 [WIFI_TURN_WAIT_MS]，以系统真值为准：命令回话成功不代表开关已翻。
     */
    private fun turnWifiOn() {
        wifiTurnTried = true
        val open = wifiSwitch ?: return fail(wifiOffMessage())
        log(
            "车机 WiFi 关着：等了 ${WIFI_ON_WAIT_MS / 1000} 秒没自己开，改为由本机打开 WiFi（只动开关，" +
                "不改车机热点的名称、口令、频段）",
        )
        val started = now()
        val problem = try {
            open.turnOn()
        } catch (e: RuntimeException) {
            describe(e)
        }
        val cost = now() - started
        deadline = now() + WIFI_TURN_WAIT_MS
        if (problem != null) {
            wifiTurnProblem = problem
            log("自动打开 WiFi 没成功（用时 $cost ms）：$problem")
            return fail(wifiOffMessage())
        }
        log("已让系统打开 WiFi（用时 $cost ms），等开关真的翻过来（最多 ${WIFI_TURN_WAIT_MS / 1000} 秒）")
        handler.postDelayed({ waitWifiOn() }, POLL_MS)
    }

    /** WiFi 关着时的失败话术：开也开不成就把真实原因带出来，别只说「没开」。 */
    private fun wifiOffMessage(): String {
        val tried = if (!wifiTurnTried || wifiSwitch == null) {
            "等了 ${WIFI_ON_WAIT_MS / 1000} 秒也没开"
        } else {
            "等了 ${WIFI_ON_WAIT_MS / 1000} 秒没开，自动打开也没成（${wifiTurnProblem ?: "开关没翻过来"}）"
        }
        return "车机 WiFi 关着，建不了直连组（$tried）。" +
            "车机自带热点开着时网卡被热点占住，WiFi 往往一直关着——把无线方式改成「车机自带热点」，" +
            "或先在车机设置里关掉热点再点一次开始"
    }

    /**
     * 安卓 8～12 上建直连组要求系统定位开关打开（这些版本上 WiFi 直连被当成位置相关能力）。开关关着时
     * 系统多数情况下只会让建组一路失败，不给明确原因，所以这里先记一句提示，一路失败时带进失败原因。
     *
     * 只记不拦：个别 ROM 关着定位也能建组，能连的不能因为这句提示就不连。
     * 安卓 13 起改为「附近的 WiFi 设备」权限，与定位开关无关，不再提示。
     */
    private fun checkLocation() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || Build.VERSION.SDK_INT > Build.VERSION_CODES.S_V2) return
        val enabled = WifiStatus.read(app).locationEnabled ?: return
        if (enabled) return
        locationHint = "系统定位开关关着（安卓 8～12 上建直连组要它打开）"
        log("$locationHint；先照常试，真要一路都建不起来，先去车机设置里把定位打开再点一次开始")
    }

    private fun attempt(i: Int) {
        if (stopped) return
        if (i >= plan.size) {
            return fail(
                "试过的频率都没建成直连组（经过见日志）" +
                    locationHint?.let { "；另外$it，可以先打开定位再点一次开始" }.orEmpty(),
            )
        }
        val m = manager ?: return fail("WiFi 直连服务没了")
        val ch = channel ?: return fail("WiFi 直连服务没了")
        index = i
        val frequency = plan[i]
        requested = frequency
        stage = Stage.CREATING
        if (legacy) {
            // 组名和口令由系统生成，建好后读回。
            name = ""
            pass = ""
            attemptPinned(m, ch, frequency)
        } else {
            name = fixedName?.takeIf { it.isNotEmpty() } ?: DirectGroupRules.networkName(random)
            pass = fixedPass?.takeIf { it.isNotEmpty() } ?: DirectGroupRules.passphrase(random)
            // 到底按哪个组名、几位口令去申请的，必须单独留一行：系统（尤其 unisoc 的 P2P 栈）可能不采纳
            // setNetworkName/setPassphrase，只有把「申请值」和建组后的「回读值」对上，才能判断固定身份到底生没生效。
            log(
                "按组名「$name」（${if (name == fixedName) "设置里固定的那个" else "每次随机"}）申请建组，" +
                    "${pass.length} 位口令（${if (pass == fixedPass) "固定的" else "随机的"}），口令本身不进日志",
            )
            attemptConfigured(m, ch, i, frequency)
        }
    }

    /** 安卓 10 起：按配置建组（指定组名、口令和频率；[frequency] 为 null 时交给系统定）。 */
    @TargetApi(Build.VERSION_CODES.Q)
    private fun attemptConfigured(m: WifiP2pManager, ch: WifiP2pManager.Channel, i: Int, frequency: Int?) {
        val listener = object : WifiP2pManager.ActionListener {
            override fun onSuccess() = onCreateAccepted()

            override fun onFailure(reason: Int) = onCreateRejected(reason)
        }
        try {
            if (frequency == null) {
                m.createGroup(ch, listener)
            } else {
                m.createGroup(ch, config(frequency), listener)
            }
        } catch (e: SecurityException) {
            fail("没有建直连组的权限（安卓 12 及以下要精确位置，13 起要附近的 WiFi 设备）：${describe(e)}")
        } catch (e: IllegalArgumentException) {
            log("按 ${label(frequency)} 的配置建不起来（${describe(e)}），换下一个")
            next()
        } catch (e: IllegalStateException) {
            log("按 ${label(frequency)} 的配置建不起来（${describe(e)}），换下一个")
            next()
        } catch (e: NoSuchMethodError) {
            // 有的系统少了按配置建组的接口：直接交给系统定。
            log("这台车机的系统不支持按指定频率建组（${describe(e)}），改为交给系统定")
            plan = plan.take(i) + listOf<Int?>(null)
            handler.post { attempt(i) }
        } catch (e: RuntimeException) {
            // 定制 ROM（6315/7862 这批 UMS512 车机常见）上按配置建组的接口不保证真实现：会抛
            // UnsupportedOperationException / NullPointerException 之类的运行时异常。以前这里只兜了
            // SecurityException / IllegalArgumentException / IllegalStateException，别的一路打穿工作线程，
            // 建组流程静默死掉，日志里连「换下一个」都没有，表现出来就是「点了开始连接一直连不上」。
            // 和安卓 6～9 那条老链路对齐：记一笔、换下一个频率。
            log("按 ${label(frequency)} 建组出错（${describe(e)}），换下一个")
            next()
        }
    }

    /**
     * 安卓 6～9：先指定工作信道，系统收下后再按老接口建组。指定不了（系统没有这个接口、调用出错）就不再试别的信道，
     * 直接按没建成报：换信道也是同一个接口。系统拒绝某个信道则换下一个。
     */
    private fun attemptPinned(m: WifiP2pManager, ch: WifiP2pManager.Channel, frequency: Int?) {
        val number = frequency?.let(WifiChannels::channelOf)
        if (number == null) {
            log("${label(frequency)} 换不成信道号，跳过")
            return next()
        }
        val request = ++pinRequest
        val problem = LegacyP2pChannels.set(
            m,
            ch,
            number,
            object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (stopped || stage != Stage.CREATING || request != pinRequest) return
                    pinRequest++
                    log("直连工作信道指定为 $number（${frequency} MHz）：系统收下了，建组")
                    createLegacy(m, ch)
                }

                override fun onFailure(reason: Int) {
                    if (stopped || stage != Stage.CREATING || request != pinRequest) return
                    pinRequest++
                    log("指定直连工作信道 $number（${frequency} MHz）被系统拒绝（${reasonText(reason)}），换下一个")
                    next()
                }
            },
        )
        if (problem != null) return fail("这台车机的系统不能指定直连信道（$problem），建不了直连组")
        // 设置已经发给系统：不论结果如何，收尾时都设回不限制。系统里直连没开时，这个设置不回话（成功失败都不回）。
        pinned = true
        handler.postDelayed({
            if (stopped || stage != Stage.CREATING || request != pinRequest) return@postDelayed
            pinRequest++
            fail("指定直连信道 ${PIN_WAIT_MS / 1000} 秒没有回话（车机的 WiFi 直连多半没开）：在车机设置里确认 WiFi 直连开着，再点一次开始")
        }, PIN_WAIT_MS)
    }

    private fun createLegacy(m: WifiP2pManager, ch: WifiP2pManager.Channel) {
        try {
            m.createGroup(
                ch,
                object : WifiP2pManager.ActionListener {
                    override fun onSuccess() = onCreateAccepted()

                    override fun onFailure(reason: Int) = onCreateRejected(reason)
                },
            )
        } catch (e: SecurityException) {
            fail("没有建直连组的权限：${describe(e)}")
        } catch (e: RuntimeException) {
            log("按 ${label(requested)} 建组出错（${describe(e)}），换下一个")
            next()
        }
    }

    /** 安卓 10 起：指定组名、口令和频率。 */
    @TargetApi(Build.VERSION_CODES.Q)
    private fun config(frequency: Int): WifiP2pConfig = WifiP2pConfig.Builder()
        .setNetworkName(name)
        .setPassphrase(pass)
        .setGroupOperatingFrequency(frequency)
        .build()

    private fun onCreateAccepted() {
        if (stopped || stage != Stage.CREATING) return
        log("按 ${label(requested)} 申请建组：系统收下了，等组建好")
        stage = Stage.WAITING_GROUP
        waitMs = groupWaitMs(index)
        settled = false
        deadline = now() + waitMs
        pollGroup()
    }

    private fun onCreateRejected(reason: Int) {
        if (stopped || stage != Stage.CREATING) return
        log("按 ${label(requested)} 建组被系统拒绝（${reasonText(reason)}），换下一个")
        next()
    }

    private fun next() {
        val nextIndex = index + 1
        handler.postDelayed({ attempt(nextIndex) }, RETRY_GAP_MS)
    }

    private fun pollGroup() {
        if (stopped || stage != Stage.WAITING_GROUP) return
        groupInfo { group ->
            if (stopped || stage != Stage.WAITING_GROUP) return@groupInfo
            val iface = group?.`interface`?.takeIf { it.isNotEmpty() }
            val ip = iface?.let(::ipv4Of)
            val frequency = if (legacy) requested ?: 0 else group?.let(::groupFrequency) ?: 0
            if (group != null && group.isGroupOwner && iface != null && ip != null && frequency > 0) {
                return@groupInfo ready(group, iface, ip, frequency)
            }
            if (now() < deadline) {
                handler.postDelayed(poll, POLL_MS)
                return@groupInfo
            }
            if (group != null && !settled) {
                // 组已经出现，只是网卡/地址/频率还没就绪：低端方案上这一段能拖好几秒，先别拆。
                settled = true
                deadline = now() + GROUP_SETTLE_MS
                log(
                    "按 ${label(requested)} 建组：组已经出现，网卡/地址/频率还没就绪，" +
                        "再等 ${GROUP_SETTLE_MS / 1000} 秒",
                )
                handler.postDelayed(poll, POLL_MS)
                return@groupInfo
            }
            log(
                "按 ${label(requested)} 申请后 ${waitMs / 1000} 秒内组没建好" +
                    "（组${if (group == null) "没出现" else "缺网卡、地址或频率"}），拆掉换下一个",
            )
            stage = Stage.CREATING
            removeGroup { next() }
        }
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private fun groupFrequency(group: WifiP2pGroup): Int = group.frequency

    private fun ready(group: WifiP2pGroup, iface: String, ip: String, frequency: Int) {
        val passphrase = group.passphrase?.takeIf { it.isNotEmpty() } ?: pass
        val networkName = group.networkName?.takeIf { it.isNotEmpty() } ?: name
        // 系统回读的组名是不是就等于申请值：不一样说明 setNetworkName 没被采纳（或系统又套了前缀），
        // 手机按我们写进连接串的组名去找网就永远找不到——这一行是「固定组名到底生效没」唯一能自证的地方。
        log(
            "组名核对：申请「$name」，系统回读「${group.networkName ?: "空"}」，" +
                (if (networkName == name) "一致" else "不一致（系统没采纳申请值）"),
        )
        log("口令核对：申请 ${pass.length} 位，系统回读 ${(group.passphrase ?: "").length} 位（口令本身不进日志）")
        if (passphrase.isEmpty() || networkName.isEmpty()) return fail("读不到直连组的组名或口令，手机加不进来")
        if (!LocalHotspotRules.isWifiChannelFrequency(frequency)) {
            return fail("直连组建在 $frequency MHz，不是 2.4 / 5 GHz 的信道，手机按这套连接方式连不上")
        }
        val interfaceMac = hardwareAddress(iface)
        val linkLocal = InterfaceAddresses.linkLocalMac(iface)
        val ownerAddress = group.owner?.deviceAddress
        val (mac, source) = DirectGroupRules.pickOwnerMac(interfaceMac, ownerAddress, linkLocal)
        log(
            "组主 MAC 的来源：直连网卡 $iface 的硬件地址 ${MacText.mask(MacText.of(interfaceMac) ?: "读不到")}，" +
                "由它的 IPv6 链路本地地址反推 ${MacText.mask(linkLocal ?: "推不出")}，" +
                "组信息里的组主地址 ${MacText.mask(MacText.normalize(ownerAddress) ?: ownerAddress ?: "读不到")}；用 ${source.label}",
        )
        InterfaceAddresses.crossCheck(MacText.of(interfaceMac), linkLocal)?.let(log)
        if (source == DirectMacSource.PLACEHOLDER) log("读不到直连网卡的真实 MAC，连接串里的组主 MAC 用占位值（手机认不出组，不会加入）")
        stage = Stage.READY
        holdCellular()
        val group = DirectGroup(ip, networkName, mac, passphrase, frequency, iface, source, requested, frequencyReadBack = !legacy)
        built = group
        log("直连组建好了：$group" + if (requested != null && requested != frequency) "；实际频率和申请的不一样" else "")
        if (!stopped) events.onReady(group)
        handler.postDelayed(watch, WATCH_MS)
    }

    private fun watchGroup() {
        if (stopped || stage != Stage.READY) return
        groupInfo { group ->
            if (stopped || stage != Stage.READY) return@groupInfo
            if (group != null || stillOnInterface()) handler.postDelayed(watch, WATCH_MS) else lose("直连组没了")
        }
    }

    /**
     * 读不到组信息时，组主的地址还在直连网卡上就当组还在。安卓 10 起读组信息要定位权限，定位是「仅使用期间允许」时，
     * 应用离开前台 30 秒后系统就不再给，读到的也是空，这时组其实还在（切到别的应用 30 秒左右就会遇到）。
     */
    private fun stillOnInterface(): Boolean {
        val group = built ?: return false
        if (ipv4Of(group.interfaceName) != group.localIp) return false
        if (!hiddenInfoNoted) {
            hiddenInfoNoted = true
            log("读不到直连组信息（应用在后台时系统不给），组主地址还在 ${group.interfaceName} 上，当作组还在")
        }
        return true
    }

    private fun end() {
        if (stopped) return
        stopped = true
        stage = Stage.ENDED
        handler.removeCallbacksAndMessages(null)
        releaseCellular()
        val m = manager
        val ch = channel
        if (m == null || ch == null) {
            thread.quitSafely()
            return
        }
        log("拆掉直连组")
        var finished = false
        // 系统回话和超时谁先到谁收尾，只收一次。
        val finish = Runnable {
            if (finished) return@Runnable
            finished = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                try {
                    ch.close()
                } catch (e: RuntimeException) {
                    // 关不掉也无妨：进程退出时系统会清掉。
                }
            }
            thread.quitSafely()
        }
        // 拆完组再把指定过的信道设回不限制（没指定过就直接收尾）。
        var removed = false
        val afterRemove = Runnable {
            if (removed) return@Runnable
            removed = true
            if (pinned) unpin(m, ch) { handler.post(finish) } else finish.run()
        }
        handler.postDelayed(finish, if (pinned) UNPIN_WAIT_MS else REMOVE_WAIT_MS)
        try {
            m.removeGroup(
                ch,
                object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        handler.post(afterRemove)
                    }

                    override fun onFailure(reason: Int) {
                        handler.post(afterRemove)
                    }
                },
            )
        } catch (e: RuntimeException) {
            afterRemove.run()
        }
    }

    /** 把安卓 6～9 上指定的直连工作信道设回 0（不限制），免得车机上别的直连功能只能用这一个信道。 */
    private fun unpin(m: WifiP2pManager, ch: WifiP2pManager.Channel, then: () -> Unit) {
        pinned = false
        val problem = LegacyP2pChannels.set(
            m,
            ch,
            0,
            object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    log("直连工作信道已设回不限制")
                    then()
                }

                override fun onFailure(reason: Int) {
                    log("直连工作信道没能设回不限制（${reasonText(reason)}）：车机 WiFi 重开后会恢复")
                    then()
                }
            },
        )
        if (problem != null) {
            log("直连工作信道没能设回不限制（$problem）：车机 WiFi 重开后会恢复")
            then()
        }
    }

    private fun fail(message: String) {
        if (stage == Stage.ENDED) return
        // 0.3.46：只要建组请求已经发出（或组已经建起来），失败就得把它拆掉。
        // 以前这里只记日志、不拆组：直连组留在车机上一直占着 WiFi/P2P，车主看到的就是
        // 「咱们连不上，原厂 HiCar 也连不上，重启车机才恢复」。
        val mayHaveGroup = stage == Stage.CREATING || stage == Stage.WAITING_GROUP || stage == Stage.READY
        stage = Stage.ENDED
        handler.removeCallbacks(poll)
        handler.removeCallbacks(watch)
        log("直连组没建成：$message")
        if (mayHaveGroup) cleanupGroupAfterFailure()
        if (!stopped) events.onFailed(message)
    }

    private fun lose(message: String) {
        if (stage != Stage.READY) return fail(message)
        stage = Stage.ENDED
        handler.removeCallbacks(watch)
        log(message)
        cleanupGroupAfterFailure()
        if (!stopped) events.onLost(message)
    }

    /**
     * 0.3.46：失败 / 丢失后把本机建的直连组拆掉，尽力而为（拆不掉也只写日志）。
     * 不拆的话组会一直占着 WiFi 和 P2P：车机自己的热点、原厂 HiCar 都连不上，只能重启车机。
     */
    private fun cleanupGroupAfterFailure() {
        log("收拾现场：把车机上残留的直连组拆掉，别让 WiFi/P2P 一直被占着")
        removeGroup { log("收拾现场：残留直连组的拆除请求已发出") }
    }

    // ---------------------------------------------------------------- 系统调用的小包装

    private fun groupInfo(then: (WifiP2pGroup?) -> Unit) {
        val m = manager ?: return then(null)
        val ch = channel ?: return then(null)
        try {
            m.requestGroupInfo(ch) { group -> then(group) }
        } catch (e: SecurityException) {
            fail("没有读直连组信息的权限：${describe(e)}")
        } catch (e: RuntimeException) {
            fail("读不到直连组信息：${describe(e)}")
        }
    }

    private fun removeGroup(then: () -> Unit) {
        val m = manager ?: return then()
        val ch = channel ?: return then()
        try {
            m.removeGroup(
                ch,
                object : WifiP2pManager.ActionListener {
                    override fun onSuccess() = then()

                    override fun onFailure(reason: Int) = then()
                },
            )
        } catch (e: RuntimeException) {
            then()
        }
    }

    /**
     * 按住车机的蜂窝网络请求，直到组拆掉。没有蜂窝网络的车机上请求一直等着，不影响什么。
     * 要「改网络状态」权限（普通权限，清单里声明即可）。
     */
    private fun holdCellular() {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {}
        try {
            cm.requestNetwork(
                NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(),
                callback,
            )
            cellular = callback
            log("按住车机的蜂窝网络（免得 4G 退到后台后系统清掉直连上的连接）")
        } catch (e: SecurityException) {
            log("按不住车机的蜂窝网络（${describe(e)}）：有自带 4G 的车机上，直连可能在手机关热点约 30 秒后断开")
        } catch (e: RuntimeException) {
            log("按不住车机的蜂窝网络（${describe(e)}）")
        }
    }

    private fun releaseCellular() {
        val callback = cellular ?: return
        cellular = null
        try {
            (app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)?.unregisterNetworkCallback(callback)
        } catch (e: RuntimeException) {
            // 放不掉也无妨：进程退出时系统会清掉。
        }
    }

    private fun fiveGhzSupported(): Boolean = try {
        (app.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.is5GHzBandSupported == true
    } catch (e: RuntimeException) {
        false
    }

    private fun wifiEnabled(): Boolean = try {
        (app.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.isWifiEnabled == true
    } catch (e: RuntimeException) {
        false
    }

    /** 车机作为终端正连着的 WiFi 的频率，没连为 0。 */
    @Suppress("DEPRECATION")
    private fun stationFrequency(): Int = try {
        val info = (app.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.connectionInfo
        if (info == null || info.ipAddress == 0) 0 else info.frequency.coerceAtLeast(0)
    } catch (e: RuntimeException) {
        0
    }

    private fun ipv4Of(name: String): String? = try {
        NetworkInterface.getByName(name)?.inetAddresses?.let { Collections.list(it) }
            ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }
            ?.hostAddress
    } catch (e: SocketException) {
        null
    } catch (e: RuntimeException) {
        null
    }

    private fun hardwareAddress(name: String): ByteArray? = try {
        NetworkInterface.getByName(name)?.hardwareAddress
    } catch (e: SocketException) {
        null
    } catch (e: RuntimeException) {
        null
    }

    private fun label(frequency: Int?): String = frequency?.let { "$it MHz" } ?: "系统定的频率"

    private fun reasonText(reason: Int): String = when (reason) {
        WifiP2pManager.ERROR -> "内部错误"
        WifiP2pManager.P2P_UNSUPPORTED -> "不支持 WiFi 直连"
        WifiP2pManager.BUSY -> "忙"
        WifiP2pManager.NO_SERVICE_REQUESTS -> "没有服务请求"
        else -> "原因 $reason"
    }

    private fun describe(e: Throwable): String = e.javaClass.simpleName + (e.message?.let { "：$it" } ?: "")

    /**
     * 第 [i] 个频率的建组等待时长：第一个按 [GROUP_WAIT_MS] 打底，往后每个多加 [GROUP_WAIT_STEP_MS]，
     * 封顶 [GROUP_WAIT_MAX_MS]。
     *
     * 换到后面的频率本身就说明前面慢了（低端方案建组慢、系统还在收拾上一轮），越往后越该多等一会儿，
     * 而不是用同一个 5 秒把每个频率都判死。
     */
    private fun groupWaitMs(i: Int): Long {
        val extra = GROUP_WAIT_STEP_MS * i.coerceAtLeast(0)
        return (GROUP_WAIT_MS + extra).coerceAtMost(GROUP_WAIT_MAX_MS)
    }

    private fun now() = SystemClock.elapsedRealtime()

    private companion object {
        /** 安卓 6～9：组的频率只能靠指定信道定下来，读不回。 */
        val legacy: Boolean get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q

        /** 车机 WiFi 关着时等它开的上限（停本地热点后一两秒才回来）。 */
        const val WIFI_ON_WAIT_MS = 3_000L

        /**
         * 自动打开 WiFi 后等开关真的翻过来的上限。系统把 WiFi 从关到开要重新起 supplicant、扫一遍信道，
         * 车机上实测一两秒到六七秒都有，给 10 秒；到点还没开就按失败报，不无限等。
         */
        const val WIFI_TURN_WAIT_MS = 10_000L

        /** 拆残留组后等它真的没了的上限。 */
        const val CLEAR_WAIT_MS = 3_000L

        /**
         * 申请建组后等组建好（有网卡、地址、频率）的时长：第一个频率按这个打底，每换下一个频率再加
         * [GROUP_WAIT_STEP_MS]，最多 [GROUP_WAIT_MAX_MS]。
         *
         * 低端方案（6315/7862 这类 UMS512 车机）建组明显比 7870 慢：固定 5 秒会把「快好了」的组当成没建成，
         * 拆掉换频率，于是每个频率都只等到 5 秒，一路拆到底也连不上。7870 在 5 秒内就成组，放宽不影响它。
         */
        const val GROUP_WAIT_MS = 8_000L
        const val GROUP_WAIT_STEP_MS = 4_000L
        const val GROUP_WAIT_MAX_MS = 20_000L

        /** 组已经出现、只差网卡/地址/频率时，拆组之前再等的宽限（每个频率只给一次）。 */
        const val GROUP_SETTLE_MS = 6_000L

        const val POLL_MS = 200L

        /** 两次申请之间的间隔。 */
        const val RETRY_GAP_MS = 300L

        /** 建好后查组还在不在的间隔。 */
        const val WATCH_MS = 3_000L

        /** 拆组时等系统回话的上限，到点照样收尾。 */
        const val REMOVE_WAIT_MS = 1_500L

        /** 拆组再设回信道时等系统回话的上限。 */
        const val UNPIN_WAIT_MS = 3_000L

        /**
         * 安卓 6～9 指定信道时等系统回话的上限。
         *
         * 低端方案上系统的直连服务起来得慢，3 秒常常等不到回话，被当成「直连没开」直接判死；
         * 放宽到 5 秒，7870 上系统一秒内就回，不受影响。
         */
        const val PIN_WAIT_MS = 5_000L
    }
}

/**
 * 安卓 6～9 指定直连组的工作信道。系统有「设直连监听信道和工作信道」的接口但没公开（安卓 10 起有公开的按频率建组），
 * 只能按名字找；设了工作信道后，之后建的组只建在这个信道上，设成 0 是不限制。
 *
 * 接口同时要监听信道（直连设备互相发现时用），给 0 表示不动它，只改工作信道。
 */
private object LegacyP2pChannels {
    const val LISTEN_CHANNEL = 0

    private val method: Method? by lazy {
        try {
            WifiP2pManager::class.java.getMethod(
                "setWifiP2pChannels",
                WifiP2pManager.Channel::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                WifiP2pManager.ActionListener::class.java,
            )
        } catch (e: NoSuchMethodException) {
            null
        } catch (e: SecurityException) {
            null
        }
    }

    /** 发出设置，结果交给 [listener]（在建 [channel] 时给的线程上）。发不出去时返回原因，[listener] 不会被调用。 */
    fun set(manager: WifiP2pManager, channel: WifiP2pManager.Channel, operatingChannel: Int, listener: WifiP2pManager.ActionListener): String? {
        val m = method ?: return "系统里找不到设直连信道的接口"
        return try {
            m.invoke(manager, channel, LISTEN_CHANNEL, operatingChannel, listener)
            null
        } catch (e: InvocationTargetException) {
            val cause = e.targetException ?: e
            cause.javaClass.simpleName + (cause.message?.let { "：$it" } ?: "")
        } catch (e: IllegalAccessException) {
            "调用被拒绝：${e.message}"
        } catch (e: IllegalArgumentException) {
            "调用出错：${e.message}"
        }
    }
}
