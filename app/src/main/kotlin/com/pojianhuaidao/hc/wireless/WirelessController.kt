package com.pojianhuaidao.hc.wireless

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.pojianhuaidao.hc.BuildConfig
import com.pojianhuaidao.hc.IdentityLoader
import com.pojianhuaidao.hc.core.auth.hichain.StsProofVariants
import com.pojianhuaidao.hc.HiCarApp
import com.pojianhuaidao.hc.audio.AudioOutput
import com.pojianhuaidao.hc.audio.MicPermission
import com.pojianhuaidao.hc.connection.BluetoothAddressPolicy
import com.pojianhuaidao.hc.connection.BluetoothSource
import com.pojianhuaidao.hc.connection.CarHome
import com.pojianhuaidao.hc.connection.CarName
import com.pojianhuaidao.hc.connection.DeviceInfo
import com.pojianhuaidao.hc.connection.DisplayPlan
import com.pojianhuaidao.hc.connection.VideoClarity
import com.pojianhuaidao.hc.connection.withClarity
import com.pojianhuaidao.hc.core.auth.AuthFailure
import com.pojianhuaidao.hc.core.auth.AuthMode
import com.pojianhuaidao.hc.core.auth.isPeerProofRejected
import com.pojianhuaidao.hc.core.auth.isStalePairingRejected
import com.pojianhuaidao.hc.core.common.identity.HostIdentity
import com.pojianhuaidao.hc.core.hisight.AccessUnit
import com.pojianhuaidao.hc.core.hisight.AccessUnitSink
import com.pojianhuaidao.hc.core.hisight.HiSightInput
import com.pojianhuaidao.hc.core.nearby.BleAdvertisement
import com.pojianhuaidao.hc.core.session.SessionEvent
import com.pojianhuaidao.hc.core.session.SocketRunner
import com.pojianhuaidao.hc.core.session.VideoParameters
import com.pojianhuaidao.hc.core.session.WirelessEndReason
import com.pojianhuaidao.hc.core.session.WirelessEvent
import com.pojianhuaidao.hc.core.session.WirelessReceiverConfig
import com.pojianhuaidao.hc.core.session.WirelessReceiverSession
import com.pojianhuaidao.hc.core.session.WirelessRunnerBridge
import com.pojianhuaidao.hc.core.session.WirelessStep
import com.pojianhuaidao.hc.diagnostics.HotspotSnapshot
import com.pojianhuaidao.hc.input.MediaKeys
import com.pojianhuaidao.hc.platform.bluetooth.BleBeacon
import com.pojianhuaidao.hc.platform.bluetooth.BluetoothStatus
import com.pojianhuaidao.hc.platform.bluetooth.RfcommClient
import com.pojianhuaidao.hc.platform.bluetooth.RfcommServer
import com.pojianhuaidao.hc.platform.log.Log
import com.pojianhuaidao.hc.platform.media.VideoDecoder
import com.pojianhuaidao.hc.platform.wifi.CarHotspot
import com.pojianhuaidao.hc.platform.wifi.CarHotspotRebuild
import com.pojianhuaidao.hc.platform.wifi.CarHotspotSettings
import com.pojianhuaidao.hc.platform.wifi.CarHotspotSwitch
import com.pojianhuaidao.hc.platform.wifi.LocalHotspotHandle
import com.pojianhuaidao.hc.platform.wifi.LocalHotspotOwner
import com.pojianhuaidao.hc.platform.wifi.MacText
import com.pojianhuaidao.hc.platform.wifi.WifiDirectGroupOwner
import com.pojianhuaidao.hc.platform.wifi.WifiStatus
import com.pojianhuaidao.hc.settings.AppSettings
import com.pojianhuaidao.hc.settings.AudioPreferences
import com.pojianhuaidao.hc.settings.ClarityPreferences
import com.pojianhuaidao.hc.settings.MediaKeyPreferences
import com.pojianhuaidao.hc.settings.WirelessNetworkPreferences
import com.pojianhuaidao.hc.settings.WirelessPreferences
import com.pojianhuaidao.hc.settings.WirelessRoute
import com.pojianhuaidao.hc.settings.WirelessRouteMode
import com.pojianhuaidao.hc.startup.BootStart
import com.pojianhuaidao.hc.startup.BootStartPolicy
import com.pojianhuaidao.hc.trust.FileTrustStore
import com.pojianhuaidao.hc.trust.PeerRecord
import com.pojianhuaidao.hc.trust.TrustStoreCorruptException
import com.pojianhuaidao.hc.wifi.CarHotspotAuto
import com.pojianhuaidao.hc.wifi.CarHotspotAutoPreferences
import com.pojianhuaidao.hc.wifi.ScanPause
import com.pojianhuaidao.hc.wifi.ShellSoftApRebuild
import com.pojianhuaidao.hc.wifi.ShellWifiSwitch
import com.pojianhuaidao.hc.wifi.hotspotOpenFailure
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import com.pojianhuaidao.hc.settings.CarHotspotAutoReader

/**
 * 无线投屏（扫码 → 蓝牙 → 车机开热点 → 投屏）的总调度。进程内唯一（应用对象持有），有连接期间由前台服务
 * [WirelessService] 保活。和有线的 [com.pojianhuaidao.hc.connection.ConnectionController] 互斥：同时只能有一种连接。
 *
 * 一次连接的接线：
 * 1. 检查条件（系统能开本地热点、身份资产、车机真实蓝牙地址、蓝牙开着、运行时权限、信任库、画布），
 *    建 [WirelessReceiverConfig]（声明接受触摸、声音按设置）；
 * 2. 起前台服务；[SocketRunner] 经 [WirelessRunnerBridge] 跑 [WirelessReceiverSession]：TCP 部分由执行器做，蓝牙、WiFi 动作
 *    交给 [WirelessPlatformExecutor] 接到平台层；
 * 3. 会话事件、无线事件归并成 [state]：PairingReady 时显示二维码和连接码；VideoNegotiated 时在协议线程上建 [VideoDecoder]，
 *    之后每帧同步送进解码器；声音沿用有线的 [AudioOutput]。
 *
 * 收尾：会话结束（WirelessEvent.Ended）或用户停止 → 执行器 close（会话按顺序发 TEARDOWN、关蓝牙、关热点）→ 声音、解码器关掉
 * → 平台资源兜底关闭 → 回到空闲，显示原因。和有线不同，没有「拔线重插」：结束后点开始就能再来一次（会出新的二维码）。
 *
 * 自动连接手机（设置「自动连接手机」，默认开；规则在 [ReconnectPolicy]、[ReconnectTriggers]）：只拨用无线连成功过的手机，
 * 由车机主动拨（车机当蓝牙客户端发起，[startReconnect][com.pojianhuaidao.hc.core.session.WirelessReceiverSession.startReconnect]），
 * 手机热点关着时手机不弹框直接连。两个触发点：
 * - 手机的经典蓝牙连上车机（[onPhoneBluetooth]，系统广播经 [BluetoothConnectionReceiver] 转来，本应用没在运行时由系统拉起）；
 * - 界面回到前台（[onAppForeground]，含开机自动打开）：拨最近连成功的那台。一次蓝牙连接只拨一次，用户点了停止也不重拨。
 * 界面不在前台时先把它带到前台再拨（[surfaceUi]）：车主要看到投屏；而且安卓 10 起定位权限只在界面在前台时算数，否则开不了热点。
 * 有线在等插线时，认识的手机蓝牙连上就请有线停下、改走无线。拨号没成就回到空闲，界面上一行说明，不再等。
 * 用户点「开始无线连接」是扫码连接（新手机配对，配对过的手机扫码免输码）。被动等手机回连（「等已配对的手机回连」、BLE 广播）
 * 已不再自动进入，相关代码待删。
 *
 * WiFi（规则在 [WirelessNetworkPlan]）：车机开本地热点（[LocalHotspotOwner]，安卓 8.0 起才有，更早的车机用不了无线）。
 * 有连接在进行时就先把热点开好留着（车机主动回连要等车机连上手机的蓝牙控制通道之后才开，手机不在时不碰车机 WiFi），
 * 手机认证通过后直接用；连接结束就关（[syncHotspotStandby]），这期间车机自己的 WiFi 会被热点顶掉。
 * 「退出后恢复车机 WiFi」开着时，热点关掉后由 [wifiRestore] 把车机 WiFi 开回来（安卓 10 起改为提示车主）。
 *
 * 另一个设置：「只用数据线连接」开着时完全不做无线（不拨手机、开始不了，手机还没连上的扫码等待立刻停）。
 *
 * 线程：调度在自己的 [HandlerThread] 上串行执行，公开方法可以在任意线程调用（[sendInput] 在主线程，直接投到协议线程）。
 * 日志标签 `HiCar-Wireless`。
 */
class WirelessController(
    context: Context,
    private val wiredActive: () -> Boolean,
    /** 有线只是在等插线（手机还没插上）。 */
    private val wiredWaitingForPhone: () -> Boolean = { false },
    /** 请有线停下等插线（认识的手机蓝牙连上、要改走无线时）。 */
    private val stopWiredWaiting: () -> Unit = {},
    /** 让有线回到等插线（为无线让路之后，无线没拨成或连接结束时）。 */
    private val resumeWiredWaiting: () -> Unit = {},
    /**
     * 车机上插着能走有线的手机。插线会拉起有线，但有线的开始请求生效前有一小段时间状态还没变（[wiredActive] 为假），
     * 自动拨手机看这一项，免得和刚开始的有线同时进行。
     */
    private val phoneOnCable: () -> Boolean = { false },
) {

    /** 前台服务监听：要不要留在前台、通知内容要不要更新。在主线程上回调。 */
    fun interface HostListener {
        fun onControllerChanged()
    }

    private val app: Context = context.applicationContext ?: context

    init {
        // 0.3.71：固定口径测试包把包自己的口径钉进来（BuildConfig.STS_VARIANT，-1 = 不固定）。
        // 必须赶在 [StsVariantStore.restore] 之前设，否则车上存量的变体号会先把 [StsProofVariants.current] 写歪。
        StsProofVariants.forced = BuildConfig.STS_VARIANT
        // 0.3.61：把上次用的 STS 证明签名口径读回来（手机 17 拒一次换一格，见 [StsVariantStore]）。
        StsVariantStore.restore(app)
        if (StsProofVariants.pinned) {
            val how = if (StsProofVariants.isFixed) "固定口径测试包" else "口径穷举已关闭（0.3.73）"
            Log.i(
                TAG,
                "$how：本机只用 ${StsProofVariants.describe(StsProofVariants.current)}，" +
                    "被 17 拒不推进、不自动重拨、不作废配对记录（版本 ${BuildConfig.VERSION_NAME}）",
            )
        }
    }

    /** 「连接时暂停车机 WiFi 扫描」；单元测试里没有应用对象时为 null。 */
    private val scanPause: ScanPause? get() = (app as? HiCarApp)?.scanPause
    private val carHotspotAuto: CarHotspotAuto? get() = (app as? HiCarApp)?.carHotspotAuto
    private val settings = AppSettings(app)
    private val worker = HandlerThread("HiCar-Wireless").also { it.start() }
    private val handler = Handler(worker.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val trustDir by lazy { File(app.noBackupFilesDir, TRUST_DIR) }

    private val mutableState = MutableStateFlow(WirelessUiState())

    /** 无线连接页看的状态。 */
    val state: StateFlow<WirelessUiState> = mutableState.asStateFlow()

    private val mutableDecoder = MutableStateFlow<VideoDecoder?>(null)

    /** 当前连接的解码器（协商出投屏参数后才有），投屏页把画面接到它上面。 */
    val decoder: StateFlow<VideoDecoder?> = mutableDecoder.asStateFlow()

    private val mutableTouchResets = MutableStateFlow(0)

    /** 每次加一，投屏视图就清一次本地触摸状态（回控刚就绪、或发送端报告状态对不上时）。 */
    val touchResets: StateFlow<Int> = mutableTouchResets.asStateFlow()

    /** 前台服务应该在前台：有连接期间为 true。 */
    @Volatile
    var wantsForeground: Boolean = false
        private set

    /** 前台服务真的进了前台（服务自己报）。开机静默连接据此判断后台等待建立起来没有。 */
    @Volatile
    var serviceInForeground: Boolean = false
        internal set

    /** 有一次无线连接在进行（含等已配对的手机回连）。 */
    val isActive: Boolean get() = state.value.active

    /** 有线要不要因为无线而不开始：扫码等待里手机还没连上时不挡（有线来了就让出）。 */
    val blocksWired: Boolean get() = ReconnectPolicy.blocksWired(state.value)

    /** 手机已经经蓝牙连上无线（正在连、投屏中）：这时插线不算数（多半是在充电），无线照常用。 */
    val phoneOnWireless: Boolean get() = ReconnectPolicy.phoneOnWireless(state.value)

    /** 自动回连排着下一次等待（两次等待之间）：前台服务的通知据此显示「正在等已配对的手机回连」。 */
    @Volatile
    var autoRetryPending: Boolean = false
        private set

    private val hostListeners = CopyOnWriteArrayList<HostListener>()
    private val wirelessPrefs = WirelessPreferences(app)
    private val networkPrefs = WirelessNetworkPreferences(app)

    /** 「退出后恢复车机 WiFi」：连接结束后复查车机 WiFi，安卓 10 起打不开时 [WifiRestorer.needsUser] 给无线页显示提示。 */
    internal val wifiRestore = WifiRestorer(app, handler, { networkPrefs.restoreWifiOnExit }) { Log.i(TAG, it) }

    // ---------------------------------------------------------------- 以下只在调度线程上访问

    private var attempt: Attempt? = null
    private var attemptCounter = 0
    /** 车机主动回连什么时候拨、拨谁（冷却、一次蓝牙连接只拨一次）。 */
    private val triggers = ReconnectTriggers(RECONNECT_COOLDOWN_MS)

    /** 有线在等插线时来了要拨的手机：先请有线停下，等它停好再拨（[onWiredChanged]）。 */
    private var pendingAfterWired: PendingReconnect? = null

    /** 用户点了停止：空闲说明显示「手机蓝牙重新连上时再自动连」，下次开始连接时清掉。 */
    private var userStopped = false

    /** 正在等界面带到前台再拨（那 1.5 秒里别的入口不拨，免得拨成另一台）。 */
    private var waitingForUi = false
    private var autoRetry: Runnable? = null
    private var lastWiredActive = false

    /**
     * 失败后「切回等扫码/输码」的重开计数、上次失败时间、挂着的延时任务。
     *
     * 以前这里是 `begin(Kind.MANUAL)` 直接开：手机按旧记录免码回连、鉴权一失败就在 50~100 毫秒内重建一轮，
     * 日志里能看到一轮接一轮地空转。现在连续失败按 1s、2s、4s、8s、16s 退避，最多 [MANUAL_REOPEN_LIMIT] 次，
     * 再多就把状态交回界面等用户自己点「开始」。
     */
    private var manualReopenTimes = 0
    private var manualReopenedAt = 0L
    private var manualReopenTask: Runnable? = null
    /** 0.3.22：被手机拒绝后自动开的补配对入口。只来自 [openAutoLePairing]，认证跑通或再次失败时换掉。 */
    private var autoLePairing: LePairingSession? = null

    /** 0.3.23：0x180F 补配对入口的独占截止时刻，期间暂停无线自动重连的退避重开 */
    private var lePairingHoldUntil = 0L

    /**
     * 0.3.43：手机以 `0x8080 / errorCode=17` 拒过免码回连的时刻（elapsedRealtime）。冷却见 [PAIRING_REJECT_COOLDOWN_MS]。
     *
     * 只在内存里，不落盘：这是「这一趟别再自己撞了」的意思，重启车机 / 重开应用之后照旧允许自动连接
     * （用户下次上车本来就该试一次，光凭内存里的时间戳判死会让免码回连永远起不来）。
     */
    private var pairingRejectedAt = 0L

    /**
     * 0.3.60：这一趟被手机以 17 连拒了几次（只在内存里，和 [pairingRejectedAt] 一起清零）。
     *
     * 冷却时长按次数分级：第 1 次只退 [PAIRING_REJECT_COOLDOWN_FIRST_MS]（1 分钟，够车主在手机上删掉车机重配），
     * 第 2 次起才退到 [PAIRING_REJECT_COOLDOWN_MS]（10 分钟）。以前一律 10 分钟，车主当场补配完也没法立刻重连。
     */
    private var pairingRejectStreak = 0

    /**
     * 0.3.65：口径穷举期间待执行的自动重拨（见 [scheduleStsSweepReconnect]）。
     *
     * 只在内存里：重开车机 / 重开应用后由下一次连接（蓝牙触发或用户点「开始连接」）重新起跑，
     * 变体号与穷举进度本身落在 [StsVariantStore] 里，不会从头再来。
     */
    private var stsSweepTask: Runnable? = null

    /**
     * 0.3.69：口径穷举改走被动通道后，被动重开的轮数。
     *
     * 被动等待不会再收到 17（手机不连上来就没有 17），[StsVariantStore] 的套数根本推不动，
     * 所以这里单独数轮数：超过 [STS_SWEEP_PASSIVE_LIMIT] 就本轮收口、转回等扫码/输码，
     * 不能像 0.3.68 那样无声无息一轮轮等下去，车主看到的就是「一直连不上、什么都不动」。
     */
    private var stsSweepPassiveRounds = 0

    /**
     * 0.3.69：下一次连接强行把二维码 + 连接码都摆出来（用完即清）。
     *
     * 0.3.68 穷举期不再标「待重配」，[WirelessController] 里按 [TrustStore.trustedPeerCount] 推出来的
     * 「只给二维码」就一直成立，手机侧记录一旦对不上，车主手上根本没码可输。穷举被动等待超限后
     * 用这个标志把配对入口抢回来一次：车主能扫码/输码，就不至于「连都连不上」。
     */
    private var forcePairingCode = false

    /**
     * 0.3.60：17 冷却期内按 [LE_PAIRING_REPLAY_MS] 周期重播补配对入口。
     *
     * 0x180F 带名广播不是一直有效的：界面不可见超过 [LePairingSession.AWAY_LIMIT_MS] 入口会自己关掉，
     * 车主这时候才拿出手机扫码就扫不到了。冷却期里按周期重新开一遍，等于让「补配对」这条入口覆盖整个冷却期。
     */
    private var lePairingReplayTask: Runnable? = null
    private var lePairingReplayTimes = 0

    /**
     * 热点提前开好：认证通过才申请时正赶上手机关掉自己的热点、车机 WiFi 刚断，实测安卓 10 车机上系统一直不回话。
     * 什么时候开、什么时候关见 [syncHotspotStandby]。
     */
    private var hotspotStandby = false

    /** 最近一次无线停下是不是用户点了停止（给「退出后恢复车机 WiFi」）。 */
    private var lastEndByUser = false

    /** 用户点过「退出应用」（见 [shutdown]）：后台入口一律不再邀请手机，点「开始连接」「新增」才清。 */
    private var exitedByUser = false

    /** 车机休眠的来由：非 null 表示已停播（对外广播、自动重试都停了），亮屏或重新上电才恢复。 */
    private var sleeping: String? = null

    /** 屏幕/供电的监听：退出应用时注销，别留着。 */
    private var sleepSignals: SleepSignals? = null

    /** 屏幕黑着又没手机连着时的停播倒计时。 */
    private var idleSleepWatch: Runnable? = null

    /** 最近一次收到的屏幕与供电状态。 */
    private var sleepState: SleepState = SleepState(screenOn = true, powered = null)

    /** 广播序列号：进程起来时随机取初值，每发布一次加 1。 */
    private var beaconSequence = SecureRandom().nextInt(SEQUENCE_RANGE)

    init {
        // 蓝牙打开时看看要不要进入等待（车机开机时蓝牙常常比应用晚就绪）。这是只有系统能发的广播，导出也无妨。
        val bluetoothState = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val on = intent?.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) == BluetoothAdapter.STATE_ON
                if (on) post { refreshIdleStatus("蓝牙打开了") }
            }
        }
        try {
            ContextCompat.registerReceiver(
                app, bluetoothState, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED,
            )
        } catch (e: RuntimeException) {
            Log.w(TAG, "注册不了蓝牙开关的广播：${e.message}")
        }
        // 清单里「手机蓝牙连上」的入口按设置启停（安装后第一次启动、设置在别处被改过时对齐）。
        handler.post { syncBluetoothReceiver() }

        // 上次是不是点「退出应用」走的：宏普达车机退出是休眠，进程被系统留下或重启界面后不能又对手机发出邀请。
        exitedByUser = wirelessPrefs.userExited
        if (exitedByUser) Log.i(TAG, "上次是点「退出应用」走的：这次启动不主动邀请手机，点「开始连接」才连")

        // 屏幕亮灭、外部供电断开：熄火锁车后停播兜底（见 [onSleepSignals]）。
        // 供电信号得先见过「有电」才敢当熄火判据：整车供电的车机常年报 false，无条件信会把开机打成锁车。
        val powerTrusted = wirelessPrefs.powerSignalUsable || SleepSignals.current(app).powered == true
        if (powerTrusted && !wirelessPrefs.powerSignalUsable) wirelessPrefs.powerSignalUsable = true
        sleepState = SleepSignals.current(app, powerTrusted)
        Log.i(
            TAG,
            "启动时屏幕${if (sleepState.screenOn) "亮" else "黑"}，外部供电" +
                when (sleepState.powered) {
                    true -> "有"
                    false -> "断了"
                    null -> "读不到"
                } + if (powerTrusted) "（供电信号可信：断电即按熄火停播）" else "（供电信号还不可信，只认灭屏）",
        )
        val signals = SleepSignals(app, ::onSleepSignals, powerTrusted)
        sleepSignals = signals
        signals.start()
        // 进程被拉起来时车机已经不在用（熄火断电 / 灭屏）：直接按休眠走，不要一启动就向手机发邀请。
        if (sleepState.asleep) {
            handler.post { enterSleep("启动时车机不在用（${sleepState.detail}）") }
        }
    }

    /** 发触摸用，主线程读。 */
    @Volatile
    private var inputTarget: Attempt? = null

    // ---------------------------------------------------------------- 对外操作（任意线程）

    /** 设置里点了「新增」：下一次开始的等待把二维码和连接码都摆出来（见 [requestManualAdd]）。 */
    private var manualAddRequested = false

    /**
     * 「开始无线连接」：亮二维码等扫码；最近连成功的那台手机蓝牙正连着车机时，同时由车机去拨它，谁先连上走谁
     * （手机自己回连在断开后一段时间内不会来，车机拨号不受这个限制）。运行时权限由界面先申请好（见 [WirelessStartFlow]）。
     *
     * [byUser]：只有用户亲手点的动作（首页「开始连接」、设置里「新增」、调试入口）才传 true。
     * 界面一启动就自动扫码那条路径传 false——它不能撤销用户的「退出应用」：车主点过退出下车，
     * 车机把进程再拉起来时，自动扫码若把禁令撤了，广播就又发出去，锁车后手机照样收到「要连 HiCar」。
     */
    fun start(byUser: Boolean = true) = post {
        if (attempt != null) return@post
        if (!byUser && (exitedByUser || wirelessPrefs.userExited)) {
            Log.i(TAG, "自动开始：上次点过「退出应用」，不邀请手机（要连请点「开始连接」）")
            refreshIdleStatus("已退出应用，不自动邀请手机")
            return@post
        }
        if (!byUser && sleeping != null) {
            Log.i(TAG, "自动开始：车机还在休眠（${sleeping}），不邀请手机")
            refreshIdleStatus("车机休眠，不自动邀请手机")
            return@post
        }
        if (byUser) {
            // 用户自己点了开始：之前点过「退出应用」的禁令当场作废（这个问题只用用户明确的动作来解）。
            clearUserExited("用户点了「开始连接」")
            // 休眠状态同理：用户亲手点了，就当车机在用（屏幕多半已亮，屏幕信号自己会再纠正）。
            clearSleeping("用户点了「开始连接」")
            // 0.3.43：17 冷却也一样——用户明确要连，就让他连（哪怕这次还是 17，日志会记下）。
            clearPairingReject("用户点了「开始连接」")
        }
        // 退出时注销过监听：用户又动手了，重新挂上（不然灭屏再没人管）。
        ensureSleepSignals()
        cancelAutoRetry()
        // 用户亲手点了「开始」：失败后的重开退避重新算，之前排上的延时重开也作废。
        cancelManualReopen()
        manualReopenTimes = 0
        manualReopenedAt = 0L
        // 「开始」只是等手机来，配对方式按默认走：本机记着设备时首页只摆二维码。
        begin(Kind.MANUAL, dial = manualDialTarget())
    }

    /** 用户自己点过来连（开始/新增/调试回连）：撤掉「退出应用」的禁令并让蓝牙入口重新生效。 */
    private fun clearUserExited(why: String) {
        if (!exitedByUser && !wirelessPrefs.userExited) return
        exitedByUser = false
        wirelessPrefs.userExited = false
        Log.i(TAG, "撤掉退出后的禁令（$why）：可以再邀请手机")
        syncBluetoothReceiver()
    }

    /** 用户自己动手了：撤掉休眠停播状态（灭屏/断电信号再来的话会重新进休眠）。 */
    private fun clearSleeping(why: String) {
        cancelIdleSleepWatch()
        val reason = sleeping ?: return
        sleeping = null
        Log.i(TAG, "车机不再算休眠（$why，之前是：$reason）：可以再邀请手机")
        syncBluetoothReceiver()
    }

    /** 退出时注销过休眠监听：用户又动手了就把监听挂回来。 */
    private fun ensureSleepSignals() {
        if (sleepSignals != null) return
        sleepState = SleepSignals.current(app, wirelessPrefs.powerSignalUsable)
        val signals = SleepSignals(app, ::onSleepSignals, wirelessPrefs.powerSignalUsable)
        sleepSignals = signals
        signals.start()
    }

    /**
     * 设置里「已连接设备」右边的「新增」：跳到首页，并把这一屏的配对方式切成 [PairMode.MANUAL_ADD]——
     * 二维码和连接码都摆出来，给一台还没连过的手机用。没在连就顺手开始一次等待（否则首页空闲态没有码可看）；
     * 配对完成后界面回到默认态（见 [WirelessUiState.pairMode]）。
     */
    fun requestManualAdd() = post {
        clearUserExited("设置里点了「新增」")
        clearSleeping("设置里点了「新增」")
        // 0.3.43：新配一台手机正是 17 的正解，冷却不该挡它。
        clearPairingReject("设置里点了「新增」")
        manualAddRequested = true
        val current = attempt
        if (current == null) {
            cancelAutoRetry()
            begin(Kind.MANUAL, dial = manualDialTarget())
        } else {
            // 已经在等扫码：当场把连接码翻出来，不用重开一次连接。
            apply(WirelessSignal.PairModeChanged(PairMode.MANUAL_ADD))
            manualAddRequested = false
        }
    }

    /**
     * 点「开始」时顺带拨的手机：最近连成功的那台、蓝牙正连着车机、读得到设备名才拨。是用户点的，不看「自动连接手机」开关、
     * 冷却和「一次蓝牙连接只拨一次」。
     */
    private fun manualDialTarget(): ReconnectTarget? {
        val last = wirelessPrefs.lastPhone ?: return null
        val adapter = BluetoothStatus.adapter(app) ?: return null
        if (phoneConnected(adapter, last) != true) return null
        val name = phoneName(adapter, last) ?: return null
        return ReconnectTarget(last, name)
    }

    /** 「停止」：按顺序收尾。之后这次蓝牙连接里不再自动拨（手机蓝牙重新连上车机时再拨）。 */
    fun stop() = post {
        val current = attempt
        apply(WirelessSignal.StopRequested)
        // 用户喊停：挂着的「失败后重开」也不能再把它开回来。
        cancelManualReopen()
        if (current == null) {
            releaseForeground()
            return@post
        }
        Log.i(TAG, "用户停止第 ${current.id} 次无线连接")
        userStopped = true
        current.stopReason = StopReason.USER
        current.causes.onUserStop()
        teardown(current)
    }

    /**
     * 界面回到前台（含开机自动打开）：「自动连接手机」开着就拨最近连成功的那台（一次蓝牙连接只拨一次）。
     * 点过「退出应用」时这条路不算数：宏普达车机休眠后系统会把界面拉起来，锁车后不能又对手机发出连接邀请。
     */
    fun onAppForeground() = post {
        if (exitedByUser) {
            Log.i(TAG, "点过「退出应用」：界面回来也不拨手机、不重开热点（要连请点「开始连接」）")
            refreshIdleStatus("界面回到前台（已退出应用）")
            return@post
        }
        if (sleeping != null) {
            Log.i(TAG, "车机在休眠（$sleeping）：界面回来先不停播，等亮屏或重新上电再恢复")
            return@post
        }
        dialFromUi("界面回到前台")
        // 在后台申请热点会被系统拒绝：回到前台时补一次（已经开着或在申请时什么都不做）。
        if (hotspotStandby) warmHotspot()
    }

    /**
     * 开机静默连接（开机广播接收器转来，没有界面）：不拨手机（没有界面开不了热点），只把「自动连接手机」现在能不能起作用
     * 记在 [WirelessUiState.autoHold]，开机那边据此决定待命（等手机蓝牙连上时系统把本应用叫起来）还是改为打开界面。
     */
    fun onSilentBoot() = post {
        if (exitedByUser) {
            Log.i(TAG, "点过「退出应用」：开机静默连接也不邀请手机，等用户自己打开界面点开始")
            setAutoHold(AutoHold.USER_EXITED)
            releaseForeground()
            return@post
        }
        refreshIdleStatus("开机静默连接")
    }

    /** 有线的状态变了（主线程回调转来）：有线开始时让出扫码等待；有线停下后接着拨等着的手机，或更新空闲说明。 */
    fun onWiredChanged() = post {
        val active = wiredActive()
        if (active == lastWiredActive) return@post
        lastWiredActive = active
        if (active) {
            yieldWaiting("有线连接开始了")
            if (attempt == null) {
                setAutoHold(AutoHold.WIRED_ACTIVE)
                releaseForeground()
            }
        } else {
            val pending = pendingAfterWired
            if (pending != null) {
                pendingAfterWired = null
                Log.i(TAG, "有线已经停下，接着拨手机（${pending.why}）")
                beginReconnect(pending.address, pending.why, preemptWired = false, resumeWiredAfter = true)
                return@post
            }
            refreshIdleStatus("有线连接结束了")
        }
    }

    /**
     * 有线马上要开始：手机还没连上的等待先让出。[plugged]（真插上了手机，插线优先）时扫码等待、车机在拨也让出；
     * 否则（点「开始」、开机等插线）只让出自动进入的等回连。
     */
    fun yieldToWired(plugged: Boolean = false) = post {
        yieldWaiting(if (plugged) "插上了手机" else "有线要开始", anyKind = plugged)
    }


    /** 从设置页回来：设置可能改了（例如刚打开「自动连接手机」），照界面回到前台一样看要不要拨。 */
    fun onSettingsClosed() = post {
        if (attempt == null) dialFromUi("从设置页回来")
    }

    /** 设置里切了「只用数据线连接」：开 → 手机还没连上的无线（等扫码、在拨）立刻停，之后不做无线；关 → 刷新空闲说明。 */
    fun onWiredOnlyChanged() = post {
        syncBluetoothReceiver()
        cancelAutoRetry()
        if (!wirelessPrefs.wiredOnly) {
            refreshIdleStatus("关掉了只用数据线连接")
            return@post
        }
        val current = attempt
        if (current != null && isWaiting(current)) {
            Log.i(TAG, "打开了只用数据线连接，停止第 ${current.id} 次无线连接（手机还没连上）")
            current.stopReason = StopReason.AUTO_OFF
            current.causes.onUserStop()
            apply(WirelessSignal.StopRequested)
            teardown(current)
        } else if (current == null) {
            setAutoHold(AutoHold.WIRED_ONLY)
            releaseForeground()
        }
        // 手机已经连上的无线连接照常进行到结束，之后不再做无线。
    }

    /**
     * 设置里换了无线方式（车机自带热点 ↔ WiFi 直连组）：断了的热点待机和空闲说明照新方式来。
     *
     * 正在进行的连接不改（开始时就把网络方式定下了），下次连接生效。
     */
    fun onWirelessModeChanged() = post {
        // 方式一变就记一条：诊断日志里能看出是谁在什么时候把热点改成了直连组。
        val modeName = when (wirelessPrefs.routeMode) {
            WirelessRouteMode.AUTO -> "自动判定"
            WirelessRouteMode.HOTSPOT -> "车机自带热点"
            WirelessRouteMode.DIRECT -> "WiFi 直连组"
        }
        Log.i(TAG, "设置里切换无线方式：$modeName（下次连接生效）")
        syncHotspotStandby()
        refreshIdleStatus("切到$modeName")
    }

    /** 设置里切了「自动连接手机」。 */
    fun onConnectOnBluetoothChanged() = post {
        syncBluetoothReceiver()
        refreshIdleStatus("切了自动连接手机")
    }

    /**
     * 手机的经典蓝牙连上 / 断开了车机（任意线程，[BluetoothConnectionReceiver] 转来，只报蓝牙设备类是手机的）。
     * 只在「自动连接手机」开着、没开「只用数据线连接」时有用：连上是一次新的蓝牙连接，认识的手机就拨（[ReconnectTriggers]）；
     * 断开清掉「这次蓝牙连接里拨过」。
     */
    fun onPhoneBluetooth(connected: Boolean, address: String) = post {
        // 退出应用、车机休眠：后台入口不邀请手机（熄火锁车后不能再让手机收到「要连 HiCar」）。
        if (exitedByUser || sleeping != null) {
            if (connected) Log.i(TAG, "手机 ${MacText.mask(address)} 蓝牙连上了，但已退出应用/在休眠：不拨（点「开始连接」才连）")
            return@post
        }
        if (!BluetoothTrigger.listens(wirelessPrefs.connectOnBluetooth, wirelessPrefs.wiredOnly)) return@post
        if (connected) onPhoneBluetoothConnected(address) else onPhoneBluetoothDisconnected(address)
    }

    /** 界面那边就开始不了（例如权限被拒）。 */
    fun reportBlocked(notice: WirelessNotice) = post {
        if (attempt == null) block(notice)
    }

    /** 用户确认清除损坏的配对记录：把文件改名留存，然后重新开始。 */
    fun resetTrustStoreAndStart() = post {
        if (attempt != null) return@post
        try {
            FileTrustStore.setAside(trustDir, System.currentTimeMillis())?.let {
                Log.w(TAG, "损坏的配对记录已改名留存为 ${it.name}，之后手机要重新配对")
            }
        } catch (e: IOException) {
            block(WirelessNotice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName))
            return@post
        }
        cancelAutoRetry()
        begin(Kind.MANUAL)
    }

    /**
     * 设置页「已连接设备」用：列出信任库里的手机。设备本身以信任库为准，名称、地址、最后连接时间来自旁路元数据
     * （[FileTrustStore.devices]）。读不出来就当没有设备（设置页显示空态），不影响连接。
     */
    fun connectedDevices(): List<PeerRecord> = try {
        FileTrustStore.open(trustDir).devices()
    } catch (e: IOException) {
        Log.w(TAG, "读配对记录失败：${e.message}")
        emptyList()
    }

    /**
     * 设置页删掉一台手机：只删这台手机的配对记录和旁路元数据，车机本机身份（identities）不动，其它手机照旧。
     * 正在等待的那次连接用的是开始时的信任库快照，一并删掉，免得删完这台手机还能免码连上。
     */
    fun forgetDevice(peerAuthId: String, onDone: (Boolean) -> Unit = {}) = post {
        val removed = try {
            val store = FileTrustStore.open(trustDir)
            val ok = store.forgetDevice(peerAuthId)
            if (ok) {
                (attempt?.config?.trustStore as? FileTrustStore)?.forgetDevice(peerAuthId)
                // 首页「记着几台手机」跟着改：删掉最后一台可信手机时二维码旁边要重新给出连接码。
                // 口径用 trustedPeerCount（可信且不在待重配），和首页只显二维码的判定是同一个数。
                apply(WirelessSignal.RememberedPeersChanged(store.trustedPeerCount))
            }
            ok
        } catch (e: IOException) {
            Log.w(TAG, "删配对记录失败：${e.message}")
            false
        }
        if (removed) Log.i(TAG, "删掉一台已连过的手机：元数据与配对记录都清了，车机本机身份没动")
        // 0.3.59：回调回主线程——设置页在回调里让「已配对手机」列表重读，Compose 状态只能在主线程改。
        mainHandler.post { onDone(removed) }
    }

    /** 投屏视图换算好的触摸（主线程）。回控就绪前不发；发送在协议线程上做，异常就地接住。 */
    fun sendInput(input: HiSightInput) {
        val current = inputTarget ?: return
        if (!current.inputReady) return
        current.runner.submit {
            try {
                current.bridge.sendInput(input)
            } catch (e: IllegalStateException) {
                Log.d(TAG, "触摸状态对不上，清掉重来：${e.message}")
                mutableTouchResets.update { it + 1 }
                emptyList()
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "触摸不合法，丢弃：${e.message}")
                emptyList()
            }
        }
    }

    fun addHostListener(listener: HostListener) {
        hostListeners += listener
    }

    fun removeHostListener(listener: HostListener) {
        hostListeners -= listener
    }

    /** 前台服务起不来。自动进入的等待安静放弃，等界面回到前台再试。 */
    fun onServiceStartFailed(message: String) = post {
        wantsForeground = false
        // 两次等待之间、或自动进入的等待：都是自动回连这边的，安静放弃。
        val automatic = autoRetry != null || state.value.autoReconnect
        cancelAutoRetry()
        val current = attempt
        if (current == null) {
            if (automatic) setAutoHold(AutoHold.FOREGROUND_UNAVAILABLE) else block(WirelessNotice.StartFailed(message))
        } else if (current.kind == Kind.AUTO) {
            Log.w(TAG, "前台服务起不来（$message），放弃这次等待，界面回到前台时再试")
            current.stopReason = StopReason.SERVICE_GONE
            current.causes.onUserStop()
            apply(WirelessSignal.StopRequested)
            teardown(current)
        } else {
            current.causes.onFailure(message)
            apply(WirelessSignal.StopRequested)
            teardown(current)
        }
    }

    /** 前台服务不是自己要退出、却被销毁了：没有保活，停掉连接（自动回连等界面回到前台再试）。 */
    fun onServiceDestroyed() = post {
        if (!wantsForeground) return@post
        Log.w(TAG, "前台服务被系统结束，停止无线连接")
        wantsForeground = false
        cancelAutoRetry()
        val current = attempt ?: return@post
        apply(WirelessSignal.StopRequested)
        current.stopReason = StopReason.SERVICE_GONE
        current.causes.onUserStop()
        teardown(current)
    }

    // ---------------------------------------------------------------- 退出与休眠

    /**
     * 退出应用：完整收尾。宏普达这类车机「休眠」不是关机——熄火锁车后系统照样跑、还会把进程和界面拉起来，
     * 所以退出不能只清界面：广播、蓝牙入口、定时重试、休眠监听、前台服务全停，并把「用户退出了」记到磁盘
     * （[WirelessPreferences.userExited]），下次醒来自动恢复也不邀请手机。
     */
    fun shutdown(onDone: (() -> Unit)? = null) {
        handler.post {
            doShutdown()
            syncHotspotStandby()
            onDone?.invoke()
        }
    }

    private fun doShutdown() {
        exitedByUser = true
        wirelessPrefs.userExited = true
        userStopped = true
        Log.i(TAG, "退出应用：停广播、停蓝牙入口、停定时重试、注销休眠监听；之后只在用户点「开始连接」时才邀请手机")
        cancelAutoRetry()
        cancelIdleSleepWatch()
        // 0.3.60：退出应用就停掉 17 冷却期的补配对入口重播（用户明确要停，别再留广播出去）。
        stopPairingEntranceReplay()
        sleepSignals?.let { signals ->
            try {
                signals.stop()
            } catch (e: RuntimeException) {
                Log.w(TAG, "注销休眠监听失败：${e.message}")
            }
        }
        sleepSignals = null
        syncBluetoothReceiver()
        val current = attempt
        if (current != null) {
            apply(WirelessSignal.StopRequested)
            current.stopReason = StopReason.USER
            current.causes.onUserStop()
            teardown(current)
        }
        releaseForeground()
        refreshIdleStatus("退出应用")
    }

    /**
     * 屏幕亮灭 / 外部供电（ACC）变化。熄火锁车时先断供电、再灭屏，醒来时先来电、再亮屏：
     * 灭屏或断电任一条都算「车机不在用」——停播、断连接、不再邀请手机；只有亮屏且外部供电恢复才回到等待。
     */
    private fun onSleepSignals(state: SleepState) = post {
        val previous = sleepState
        sleepState = state
        // 见过「有电」就把「供电信号可信」记到盘上：之后断电才当熄火（见 [SleepState.asleep]）。
        if (state.powered == true && !wirelessPrefs.powerSignalUsable) {
            wirelessPrefs.powerSignalUsable = true
            Log.i(TAG, "读到车机外部供电「有电」：此后「断电」按熄火处理，立刻停播、不再邀请手机")
        }
        if (previous != state) {
            Log.i(
                TAG,
                "车机状态：屏幕${if (state.screenOn) "亮" else "灭"}、外部供电${if (state.powered == false) "断了" else "正常"}" +
                    if (state.powerTrusted) "（断电按熄火处理）" else "（供电信号还不可信，只认灭屏）",
            )
        }
        if (state.asleep) {
            enterSleep(if (state.screenOn) "外部供电断了（熄火/锁车）" else "屏幕灭了")
            // 灭屏之后还没手机连上来：再挂一层超时兜底，防止只剩「几乎不停的小广播」。
            scheduleIdleSleepWatch()
        } else {
            cancelIdleSleepWatch()
            wakeUp("屏幕亮着、外部供电正常")
        }
    }

    /**
     * 进休眠：停对外广播、停握手应答（结束这次连接）、停定时重试，并注销「手机蓝牙连上」入口。
     * 不动用户设置——醒来按「启动与连接」里既有的开关自己恢复（[wakeUp]）。
     */
    private fun enterSleep(reason: String) {
        if (sleeping != null) return
        sleeping = reason
        Log.i(TAG, "车机休眠（$reason）：停止对外广播与连接尝试，不再向手机弹「要连 HiCar」")
        cancelAutoRetry()
        // 0.3.58：休眠（灭屏或熄火断电）时把 17 之后开的自动补配对入口一起收掉（0x180F 服务 + 带设备名的广播）。
        // 以前这里只停握手应答、定时重试和系统广播入口，补配对入口要靠 60 秒 hold 或「界面离开前台 60 秒」才关，
        // 车主熄火锁车后手机侧还能看到这台车机在广播要连 HiCar —— 就是「车都熄火了还在发连接广播」。
        closeAutoLePairing("车机休眠（$reason）")
        val current = attempt
        if (current != null) {
            apply(WirelessSignal.StopRequested)
            current.stopReason = StopReason.SLEEP
            current.causes.onUserStop()
            teardown(current)
        }
        syncBluetoothReceiver()
        releaseForeground()
        syncHotspotStandby()
        refreshIdleStatus("车机休眠（$reason）")
    }

    /** 醒来：用户没退出、界面在前台、设置还开着才回到「拨最近那台」；不自行开热点（真要开等连上手机的控制通道）。 */
    private fun wakeUp(reason: String) {
        cancelIdleSleepWatch()
        val before = sleeping ?: return
        sleeping = null
        Log.i(TAG, "车机不再休眠（$reason，之前是：$before）")
        syncBluetoothReceiver()
        if (exitedByUser) {
            Log.i(TAG, "点过「退出应用」：醒来了也不邀请手机（要连请点「开始连接」）")
            refreshIdleStatus("车机不再休眠，但已退出应用")
            return
        }
        if (!uiVisible()) {
            Log.i(TAG, "界面不在前台：醒来先不拨手机，界面回到前台再按设置拨")
            refreshIdleStatus("车机不再休眠（$reason）")
            return
        }
        dialFromUi("车机不再休眠（$reason）")
    }

    /**
     * 黑屏兜底：屏幕灭着、一直没有手机连上来，超过设置里「黑屏停播」的分钟数就当场停掉广播与重试
     * （有的车机不广播断电，只看灭屏那一下收不干净）。[WirelessPreferences.sleepStopMinutes] 为 0 表示不启用。
     */
    private fun scheduleIdleSleepWatch() {
        cancelIdleSleepWatch()
        val minutes = wirelessPrefs.sleepStopMinutes
        if (minutes <= 0) return
        val watch = Runnable {
            idleSleepWatch = null
            post {
                if (sleepState.screenOn) return@post
                // 0.3.58：空闲等着手机（还没有 attempt）时也照样要停。以前这里 `attempt ?: return`，
                // 黑屏兜底只在「这一轮正连/连过」时才生效，静悄悄黑屏等手机的车上永远到不了停播那一步。
                val current = attempt
                if (current?.phoneSeen == true) return@post
                enterSleep("黑屏 $minutes 分钟、一直没有手机连上来")
            }
        }
        idleSleepWatch = watch
        mainHandler.postDelayed(watch, minutes * 60_000L)
        Log.i(TAG, "黑屏兜底：$minutes 分钟没有手机连上来就停播")
    }

    private fun cancelIdleSleepWatch() {
        idleSleepWatch?.let { mainHandler.removeCallbacks(it) }
        idleSleepWatch = null
    }

    // ---------------------------------------------------------------- 开始

    /**
     * 开一次连接。[kind] 是 [Kind.AUTO]（自动进入的等待）时开始不了只记日志、界面上一行说明（[AutoHold]），不报错。
     */
    private fun begin(
        kind: Kind,
        bluetoothTrigger: String? = null,
        reconnect: ReconnectTarget? = null,
        resumeWiredAfter: Boolean = false,
        dial: ReconnectTarget? = null,
    ) {
        // 已经有人（用户点开始、蓝牙触发……）把连接开起来了：还没到点的「失败后重开」就不用了。
        cancelManualReopen()
        // 0.3.65：17 是手机回的，认证层在处理 17 那一刻就决定要不要作废本机配对记录，所以
        // 「这一轮口径穷举还没走完就保住记录」必须在这里同步，等失败收尾再设已经晚了一趟。
        StsVariantStore.syncKeepRecord(app)
        cancelStsSweepReconnect()
        if (attempt != null) return
        // 退出应用、车机休眠：后台任何入口都不再开新播放/新广播（熄火锁车后手机不该再收到邀请）。
        if (exitedByUser || sleeping != null) {
            Log.i(TAG, "已退出应用/车机在休眠：不开始新连接（要连请用户点「开始连接」）")
            return
        }
        userStopped = false
        // 熄火不一定结束进程：之前暂停的车机 WiFi 扫描没恢复成的，每次开始无线连接时补一次。
        scanPause?.recover("开始无线连接")
        carHotspotAuto?.recover("开始无线连接")
        if (wirelessPrefs.wiredOnly) return blocked(kind, WirelessNotice.WiredOnly, AutoHold.WIRED_ONLY)
        if (wiredActive()) return blocked(kind, WirelessNotice.WiredActive, AutoHold.WIRED_ACTIVE)
        // 本地热点安卓 8.0 起才有，更早的车机用不了无线。不要求车机 WiFi 开着：开热点时单射频车机自己的 WiFi 本来就会断。
        if (!WirelessNetworkPlan.hotspotSupported(Build.VERSION.SDK_INT)) {
            return blocked(kind, WirelessNotice.HotspotUnsupported, AutoHold.HOTSPOT_UNSUPPORTED)
        }
        val identity = when (val loaded = IdentityLoader.load(app)) {
            is IdentityLoader.Result.Loaded -> loaded.assets
            IdentityLoader.Result.Missing -> return blocked(kind, WirelessNotice.IdentityMissing, AutoHold.IDENTITY_MISSING)
            is IdentityLoader.Result.Invalid ->
                return blocked(kind, WirelessNotice.IdentityInvalid(loaded.reason), AutoHold.IDENTITY_MISSING)
        }
        // 二维码、握手、认证里的车机身份都由它推出，必须是真实地址：读不到就只能让车主填。
        val systemAddress = DeviceInfo.localBluetoothAddress(app)
        val bluetooth = BluetoothAddressPolicy.chooseForWireless(systemAddress, settings.manualBluetoothAddress)
        val address = bluetooth.address
            ?: return blocked(kind, WirelessNotice.BluetoothAddressMissing, AutoHold.BLUETOOTH_ADDRESS_MISSING)
        // 无线用系统里读到的真实地址；手填的只在读不到时用，并在界面上提醒核对。
        val manual = BluetoothAddressPolicy.normalize(settings.manualBluetoothAddress)
        if (bluetooth.source == BluetoothSource.SYSTEM_PROPERTY && manual != null && manual != address) {
            Log.i(TAG, "手填的蓝牙地址和系统里读到的不同：无线用系统里的真实地址，手填的只用于有线")
        }
        // 系统里读不到真实地址、只能用手填的：提醒一句，让车主核对（手填的是本地管理地址时上面已经不再采用，走不到这里）。
        val addressMismatch = bluetooth.source == BluetoothSource.MANUAL
        if (addressMismatch) Log.i(TAG, "系统里读不到车机蓝牙地址，本次用设置里手填的地址")
        val adapter = BluetoothStatus.adapter(app)
            ?: return blocked(kind, WirelessNotice.BluetoothUnsupported, AutoHold.BLUETOOTH_OFF)
        if (BluetoothStatus.state(adapter) != BluetoothStatus.State.ON) {
            return blocked(kind, WirelessNotice.BluetoothOff, AutoHold.BLUETOOTH_OFF)
        }
        val wifi = WifiStatus.read(app)
        val missing = WirelessPermissions.missing(Build.VERSION.SDK_INT) { granted(it) }
        if (missing.isNotEmpty()) {
            return blocked(kind, WirelessNotice.PermissionsDenied(missing, permanently = false), AutoHold.PERMISSIONS_MISSING)
        }
        val trustStore = try {
            FileTrustStore.open(trustDir)
        } catch (e: TrustStoreCorruptException) {
            return blocked(kind, WirelessNotice.TrustStoreCorrupt(e.message ?: ""), AutoHold.START_FAILED)
        } catch (e: IOException) {
            return blocked(kind, WirelessNotice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName), AutoHold.START_FAILED)
        }
        if (kind != Kind.MANUAL && trustStore.peerCount == 0) {
            return blocked(kind, WirelessNotice.StartFailed("没有配对过的手机"), AutoHold.NO_PAIRED_PHONE)
        }
        val fullScreen = settings.fullScreen
        val display = try {
            DisplayPlan.resolve(
                com.pojianhuaidao.hc.connection.DisplayArea.screenFor(app, fullScreen),
                com.pojianhuaidao.hc.connection.ResolutionChoice.Auto,
                settings.fps,
                settings.uiScalePercent,
            )
        } catch (e: IllegalArgumentException) {
            return blocked(kind, WirelessNotice.StartFailed("屏幕参数不对：${e.message}"), AutoHold.START_FAILED)
        }
        com.pojianhuaidao.hc.connection.DisplayArea.activeFullScreen = fullScreen
        Log.i(TAG, "画布 ${display.width}x${display.height}（全屏${if (fullScreen) "开" else "关"}）")
        val clarity = ClarityPreferences(app).clarity
        val audio = AudioPreferences(app).toSettings()
        // 无线这条路以前根本不给麦克风：不声明 mic1，手机就用它自己的麦克风采上行，车内远场又小又飘。
        val micGranted = MicPermission.granted(app)
        val mic = AudioPreferences(app).micSettings(micGranted)
        // 车主亲手点「开始」的时候，如果还读不到车机热点（车机没授权本应用调试），就趁人在车上让他
        // 在车机上点一次「允许调试吗」。点过之后这枚钥匙留在车机里，热点名/口令就能自动读到，往后不用再手填。
        // 用后台线程发起，不会卡住这次连接；热点已经读到过就不会再弹。
        // 0.3.54：自动切直连组重来的那一趟不再请求「允许调试」授权（直连组不依赖车机热点）。
        val askHotspotApproval = kind == Kind.MANUAL && !suppressHotspotApproval
        suppressHotspotApproval = false
        if (askHotspotApproval) CarHotspotAutoReader.warmUp(app, askApproval = true)

        // 车机现在叫什么，只认这一个值：二维码的 devicename 和连上后手机列表里的名字（认证应答 CAR_BRAND）都用它，
        // 两处不再各取各的，否则车主会看到扫码一个名、连上又一个名。
        // 0.3.40：取法改了。车机上有两套蓝牙名字——适配器名常常是方案商型号串（`uis7870sc_2h10_nosec`），
        // 而手机扫描列表里看到的是固件出厂名（`HUAWEI HiCar`）。0.3.38 用适配器名当统一口径，手机端的记录名
        // 就成了型号串，跟车主在手机上看到的对不上。现在按「出厂名 > 身份资产 > 适配器名」取，见 [CarName]。
        val shownName = CarName.forPhone(app, adapter, identity.host.deviceName)
        // 名字只有一个来源，四个出口都跟着它——二维码 devicename、握手应答 CAR_BRAND、
        // 会话里 101 设备信息（deviceName/btName）、102 服务声明。
        Log.i(TAG, "手机端显示的车机名：${shownName ?: "（读不到，退回身份资产里的名字）"}（二维码/CAR_BRAND/101/102 同源）")

        val beacon = if (kind == Kind.RECONNECT) null else beaconPlan(kind, adapter)
        if (kind == Kind.AUTO && beacon == null) {
            return blocked(kind, WirelessNotice.StartFailed("发不了 BLE 广播"), AutoHold.ADVERTISING_UNSUPPORTED)
        }
        val config = try {
            WirelessReceiverConfig(
                identity = identity,
                bluetoothAddress = address,
                display = display.withClarity(clarity),
                trustStore = trustStore,
                supportsUsb = true,
                // 二维码里的 devicename 用车机蓝牙适配器的真实名：手机按这个名字记设备，用身份文件里的名字会让它记错/触发改名。
                bluetoothName = shownName,
                touchInput = true,
                mediaKeyInput = MediaKeyPreferences(app).enabled,
                timeouts = WirelessNetworkPlan.timeouts(),
                audio = audio,
                mic = mic,
            )
        } catch (e: IllegalArgumentException) {
            return blocked(kind, WirelessNotice.StartFailed("配置不合法：${e.message}"), AutoHold.START_FAILED)
        }
        Log.i(TAG, "声音设置：${audio ?: "关（不声明扬声器）"}")
        Log.i(
            TAG,
            "麦克风设置：" +
                (mic?.toString() ?: if (micGranted) "关（设置里关了，不声明麦克风）" else "不声明（没有录音权限）"),
        )
        if (!requestForeground()) {
            return blocked(kind, WirelessNotice.StartFailed(FOREGROUND_FAILED), AutoHold.FOREGROUND_UNAVAILABLE)
        }

        cancelAutoRetry()
        // 无线方式按现场自动判定（设置里也能手动钉死）：
        // - 车机热点开着：走车机自带热点，复用它的名称和密码，不改车机热点设置；
        // - 热点没开、车机 WiFi 开着：走 WiFi 直连组，车机建 P2P 组做组主；
        // - 两个都没有：不连，直接把原因提示出来。
        val route = wirelessPrefs.resolveRoute()
        if (route is WirelessRoute.None) {
            Log.i(TAG, "第 ${attemptCounter + 1} 次无线连接没有可用无线方式：${route.reason}")
            return blocked(kind, WirelessNotice.StartFailed(route.reason), AutoHold.START_FAILED)
        }
        // 0.3.54：这一次真按判定走了，把「本次改直连」的一次性开关收掉（判定本身只读不清，见 forceDirectOnce）。
        if (route is WirelessRoute.Direct) wirelessPrefs.consumeForceDirectOnce()
        Log.i(TAG, "第 ${attemptCounter + 1} 次无线连接的无线方式判定：${route.describe()}")
        val directGroup = route is WirelessRoute.Direct
        val carHotspot: CarHotspotSettings? = (route as? WirelessRoute.Hotspot)?.settings
        val carHotspotAutoOpen = CarHotspotAutoPreferences(app).enabled
        val carHotspotRebuild = wirelessPrefs.carHotspotRebuild
        // 0.3.69：被动等待（Kind.AUTO）不自动开关车机热点。自动进入的等待会一轮轮重来（口径穷举期间
        // 每 3 秒一轮），每轮都 open 一次、收尾 close 一次，车主看到的就是「热点莫名其妙被干掉、还连不上」。
        // 被动等待只复用车主此刻开着的热点；热点关着就走直连组，不替车主开关。
        val autoHotspotSwitch = carHotspotAutoOpen && kind != Kind.AUTO
        val current = Attempt(
            ++attemptCounter, kind, config, adapter, identity.host, beacon, bluetoothTrigger, reconnect, resumeWiredAfter, directGroup,
            carHotspot, autoHotspotSwitch, carHotspotRebuild, dial,
        )
        attempt = current
        // 点「开始」顺带拨的也记进拨号规则：自动拨号不再叠着拨这台手机。
        (reconnect ?: dial)?.let { triggers.commitDial(it.address, SystemClock.elapsedRealtime()) }
        inputTarget = current
        Log.i(
            TAG,
            "第 ${current.id} 次无线连接（${when (kind) { Kind.AUTO -> "等已配对的手机回连"; Kind.RECONNECT -> "车机主动回连"; Kind.MANUAL -> "用户开始" }}）：" +
                "蓝牙地址来源 ${bluetooth.source}，deviceId ${config.deviceId.take(4)}…，" +
                "画布 ${display.width}x${display.height}@${display.fps} dpi ${display.dpi}（界面大小 ${settings.uiScalePercent}%），系统 ${Build.VERSION.SDK_INT}，$wifi，" +
                "已配对手机 ${trustStore.peerCount} 台（其中可信免码 ${trustStore.trustedPeerCount} 台，已过真机确认 ${trustStore.verifiedPeerCount} 台），声音 ${audio ?: "关"}，手机加入的网络 WiFi 直连组，" +
                "广播 ${beacon?.let { "开（重新发布 ${it.republishMillis / 1000} 秒，GATT ${if (it.gatt) "开" else "关"}${if (it.declareRandomAddress) "，声明随机地址" else ""}）" } ?: "不发"}" +
                (dial?.let { "，同时车机拨手机（${MacText.mask(it.address)}）" } ?: ""),
        )
        // 0.3.44：与有线那行同口径，把码率 / 画布 / 车型编号对齐放出（固件 ModelId=00040900，本版未改号）。
        Log.i(
            TAG,
            "第 ${current.id} 次无线连接的投屏参数：清晰度 ${clarity.key}，声明码率 ${VideoClarity.describe(config.display.bitrate)}，" +
                "上报画布 ${config.display.width}x${config.display.height}@${config.display.fps} dpi ${config.display.dpi}，" +
                "车型编号 ${identity.host.modelId}（子型号 ${identity.host.subModelId}）",
        )
        // 无线方式写进日志：诊断时不用再猜是热点还是直连组（设置值与本次实际走的网络一起记）。
        // 0.3.32 起车机自带热点这条路又回来了，这里必须按本次实际走的分支写，写死「直连组」会把诊断带偏。
        Log.i(
            TAG,
            "第 ${current.id} 次无线连接的无线方式：" + when {
                directGroup ->
                    "WiFi 直连组（车机建组做组主），组名「${wirelessPrefs.directGroupName}」，" +
                        "${wirelessPrefs.directGroupPassphrase.length} 位口令"
                carHotspot != null ->
                    "车机自带热点（读到了热点配置，${carHotspot.band.label}，${carHotspot.passphrase.length} 位口令）"
                else ->
                    "车机自带热点（没读到热点配置，这次退回车机自建热点）"
            },
        )
        setAutoHold(null)
        // 记着的手机全在「待重配」里（都拒过免码回连）：这次别再净拨免密，直接按新手机处理，摆出二维码 + 连接码。
        // 0.3.69：口径穷举进行中也要摆连接码。0.3.68 为了保住配对记录，穷举期不再标「待重配」，
        // 于是这里恒判 false、首页只给二维码不给连接码——手机侧记录一旦对不上，车主手上没有码可输，
        // 「回连不了」就变成「连都连不上」。穷举是车机自己在试口径，不该把车主的配对入口一起关掉。
        val sweepPending = !StsVariantStore.sweepDone(app) && StsVariantStore.sweepRejects(app) > 0
        val pendingOnly = trustStore.peerCount > 0 && (trustStore.trustedPeerCount == 0 || sweepPending)
        if (pendingOnly) {
            Log.i(
                TAG,
                "第 ${current.id} 次无线连接：记着的 ${trustStore.peerCount} 台手机都在待重配" +
                    (if (sweepPending) "（或口径穷举进行中，已试 ${StsVariantStore.sweepRejects(app)} 套）" else "") +
                    "，本次直接给二维码 + 连接码",
            )
        }
        apply(
            WirelessSignal.AttemptStarted(
                current.id,
                addressMismatch,
                autoReconnect = kind == Kind.AUTO,
                direct = directGroup,
                // 设置里点了「新增」、记着的手机全待重配、或穷举被动等待已超限时强制双显；
                // 其余情况按默认（有可信设备就只给二维码）。
                pairMode = if (manualAddRequested || pendingOnly || forcePairingCode) PairMode.MANUAL_ADD else PairMode.AUTO,
                // 台数按「可信且不在待重配」算：全是待重配设备时这里就是 0，界面必须给二维码 + 连接码，
                // 不能出现「设置里列着手机、首页却只摆二维码不给码」。
                rememberedPeers = if (forcePairingCode) 0 else trustStore.trustedPeerCount,
            ),
        )
        manualAddRequested = false
        forcePairingCode = false
        current.runner.start()
        watchTermination(current)
        // 0.3.54：走车机自带热点时盯着「手机连端口」这一段，卡住就当场改直连（见 [startHotspotWatch]）。
        startHotspotWatch(current)
    }

    /** 第 [owner] 次连接用的「自动打开车机热点」：只关这次连接自己打开的。 */
    private fun hotspotSwitch(owner: Attempt): CarHotspotSwitch? {
        val auto = carHotspotAuto ?: return null
        return object : CarHotspotSwitch {
            override fun open(): String? = auto.open(owner.id).hotspotOpenFailure()?.also { failure ->
                // 0.3.70：记下「这次开不了」，收尾的 [restoreCarHotspot] 不再拿同一套理由再撞一次。
                owner.hotspotOpenRejected = true
                Log.i(TAG, "[${owner.id}] 自动打开车机热点没成（$failure）：收尾不再重复补开")
            }
            override fun close() = auto.close(owner.id)
        }
    }

    /**
     * 第 [id] 次连接用的「按原配置重开热点」：手机认证过了、连接串还没发时，让系统把现在的热点停掉再开一次，
     * 保证下发的名称与口令就是系统此刻真正广播的（2026-12 实车：手机拿到连接串后 20 秒关蓝牙，一直没连上）。
     *
     * 重开要经 shell 通道，[ShellSoftApRebuild] 只用车机已经授权过的钥匙（不弹「允许调试吗」，本应用不再申请调试授权）；
     * 要不要重开由「连接前重开一次车机热点」（[WirelessPreferences.carHotspotRebuild]）单独决定，与
     * 「自动打开车机热点」无关。这里只管把通道搭起来。
     *
     * 0.3.56：重开失败（不是「先探测发现没有 startSoftAp(config)」那种没动手的失败）就把这次连接标成
     * 「热点可能已被我们停掉」，收尾时无条件补开（见 [restoreCarHotspot]）。
     */
    private fun hotspotRebuild(owner: Attempt): CarHotspotRebuild {
        val shell = ShellSoftApRebuild(app)
        return object : CarHotspotRebuild {
            override fun rebuild(): String? {
                val failure = shell.rebuild()
                if (failure == null) return null
                // 先探测再动手的失败：热点没被停，不用补开（见 SoftApRebuildMain 的 start_unsupported_precheck）。
                if (failure.contains(PRECHECK_FAILURE)) {
                    Log.i(TAG, "[${owner.id}] 这台车机不支持按原配置重开热点（$failure）：热点没动过，照样按现在开着的走")
                    return failure
                }
                owner.hotspotMayBeOff = true
                Log.w(TAG, "[${owner.id}] 重开车机热点没成（$failure）：热点可能已被停掉，收尾时补开")
                return failure
            }
        }
    }

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(app, permission) == PackageManager.PERMISSION_GRANTED

    /** 开始不了：回到空闲，显示原因。 */
    private fun block(notice: WirelessNotice) {
        Log.w(TAG, "无线连接不能开始：$notice")
        apply(WirelessSignal.Blocked(notice))
        releaseForeground()
    }

    /** 开始不了：用户开始的显示原因；自动进入的只记日志、界面上一行说明。 */
    private fun blocked(kind: Kind, notice: WirelessNotice, hold: AutoHold) {
        if (kind == Kind.MANUAL) return block(notice)
        Log.i(TAG, "自动回连这次不进入等待：$hold（$notice）")
        setAutoHold(hold)
        releaseForeground()
    }

    /**
     * 这次连接发不发广播、怎么发：等扫码（用户点开始）和被动等手机回连（已不再自动进入）时发：没配对过、或者删了这辆车的
     * 手机靠广播弹「发现车机」，点连接、输入屏幕上的连接码就能连，不一定要扫码；配对过的手机也能靠它自己连上来。
     * 车机主动回连不发。还要有广播权限、车机支持；用户点开始时发不了只是少一条路，照样能扫码。不发返回 null。
     */
    private fun beaconPlan(kind: Kind, adapter: BluetoothAdapter): ReconnectBeacon.Options? {
        if (kind == Kind.RECONNECT) return null
        val missing = WirelessPermissions.advertise(Build.VERSION.SDK_INT).filterNot { granted(it) }
        if (missing.isNotEmpty()) {
            Log.i(TAG, "没有蓝牙广播权限，这次不发广播（${if (kind == Kind.AUTO) "不进入等待" else "只能扫码"}）")
            return null
        }
        val support = BleBeacon.support(adapter)
        if (support !is BleBeacon.Support.Available) {
            Log.w(TAG, "这台车机发不了 BLE 广播：$support，已配对的手机不能自动回连，只能扫码")
            return null
        }
        return ReconnectBeacon.Options(
            gatt = wirelessPrefs.gattServer,
            republishMillis = wirelessPrefs.republishSeconds * 1000L,
            declareRandomAddress = wirelessPrefs.declareRandomAddress,
        )
    }

    // ---------------------------------------------------------------- 自动连接手机

    /** 更新空闲时的一行说明（「自动连接手机」能不能起作用）；没有连接时退出前台。 */
    private fun refreshIdleStatus(why: String) {
        if (attempt != null) return
        lastWiredActive = wiredActive()
        var hold = ReconnectPolicy.hold(reconnectConditions())
        // 0.3.43：手机 17 拒过之后这一趟不再自动连，界面要说清「等你自己点开始」。
        if (hold == AutoHold.READY && pairingRejectCooldownLeft() > 0L) hold = AutoHold.PAIRING_REJECTED
        if (hold == AutoHold.READY && userStopped) hold = AutoHold.PAUSED_BY_USER
        // 退出应用、车机休眠优先于其他说明：这两种情况下后台一律不发邀请，界面要说清为什么不动。
        if (hold == AutoHold.READY && exitedByUser) hold = AutoHold.USER_EXITED
        if (hold == AutoHold.READY && sleeping != null) hold = AutoHold.SLEEPING
        if (hold != state.value.autoHold) Log.i(TAG, "自动连接手机（$why）：$hold")
        setAutoHold(hold)
        releaseForeground()
    }

    /**
     * 界面在前台时（回到前台、开机自动打开、从设置页回来）拨最近连成功的那台。能查到手机蓝牙连没连着车机时只在连着时拨，
     * 有线在等插线也请它让出；查不到时照拨（手机不在就连不上，热点要等连上手机的蓝牙才开，不碰车机 WiFi），但不打断有线。
     */
    private fun dialFromUi(why: String) {
        refreshIdleStatus(why)
        if (exitedByUser || sleeping != null) {
            Log.i(TAG, "已退出应用/车机在休眠：不拨手机（$why）")
            return
        }
        if (attempt != null || waitingForUi || !wirelessPrefs.connectOnBluetooth || wirelessPrefs.wiredOnly) return
        if (userStopped) {
            Log.i(TAG, "点过停止，回到界面不自动拨；手机蓝牙重新连上车机时再拨（$why）")
            return
        }
        val last = wirelessPrefs.lastPhone ?: return
        val connected = BluetoothStatus.adapter(app)?.let { phoneConnected(it, last) }
        if (connected == false) {
            Log.i(TAG, "最近那台手机的蓝牙没连着车机，不拨（$why）")
            return
        }
        if (connected == null && wiredActive()) {
            Log.i(TAG, "查不到手机蓝牙连没连着、有线在进行：不拨（$why）")
            return
        }
        when (val decision = triggers.onUiShown(last, wirelessPrefs.knownPhones, SystemClock.elapsedRealtime())) {
            is ReconnectTriggers.Decision.Dial ->
                beginReconnect(decision.address, "$why（手机蓝牙${if (connected == true) "连着" else "连没连着查不到"}）", preemptWired = connected == true)
            is ReconnectTriggers.Decision.Skip -> Log.i(TAG, "不自动拨（$why）：${decision.reason}")
        }
    }

    private fun onPhoneBluetoothConnected(address: String) {
        Log.i(TAG, "手机蓝牙连上了车机（${MacText.mask(address)}）")
        when (val decision = triggers.onBluetoothConnected(address, wirelessPrefs.knownPhones, SystemClock.elapsedRealtime())) {
            is ReconnectTriggers.Decision.Dial -> beginReconnect(decision.address, "手机蓝牙连上了", preemptWired = true)
            is ReconnectTriggers.Decision.Skip -> Log.i(TAG, "手机蓝牙连上了，不拨：${decision.reason}")
        }
    }

    private fun onPhoneBluetoothDisconnected(address: String) {
        triggers.onBluetoothDisconnected(address)
        // 认识的手机蓝牙断开：点过的停止只管到这次蓝牙连接为止。
        if (userStopped && wirelessPrefs.knownPhones.any { it.equals(address, ignoreCase = true) }) {
            userStopped = false
            refreshIdleStatus("手机蓝牙断开了")
        }
    }

    /**
     * 车机主动回连（任意线程）：马上拨蓝牙地址为 [address] 的手机，不看「自动连接手机」开关和记录。给调试入口用；
     * 真的拨出去了同样计入冷却和这次蓝牙连接（[ReconnectTriggers.commitDial]，在 [begin] 里记）。
     */
    fun reconnectPhone(address: String, why: String) = post {
        // 调试入口是用户自己点的：撤掉退出/休眠的禁令，否则「回连」按下去没反应。
        clearUserExited("调试入口回连")
        clearSleeping("调试入口回连")
        // 0.3.43：用户亲手点的回连，17 冷却当场作废（byUser 放行）。
        clearPairingReject("调试入口回连")
        ensureSleepSignals()
        beginReconnect(address, why, preemptWired = true, byUser = true)
    }

    /**
     * 拨 [address]：先判前置条件（不满足只在界面上一行说明，不弹界面），有线在等插线时按 [preemptWired] 请它让出，
     * 界面不在前台先带到前台、等 [SURFACE_WAIT_MS] 后确认界面真出来了再拨（出不来就不拨：开不了热点，拨了也白拨、手机还会记一次失败）。
     * [resumeWiredAfter]：有线是为这次让出来的，这次没拨成、或连接结束后让有线回到等插线。
     * 真的开始拨了才记进拨号规则（[begin] 里 [ReconnectTriggers.commitDial]），没拨成不占名额。
     */
    private fun beginReconnect(
        address: String,
        why: String,
        preemptWired: Boolean,
        resumeWiredAfter: Boolean = false,
        byUser: Boolean = false,
        requirePhoneName: Boolean = true,
    ) {
        fun giveUp() {
            if (resumeWiredAfter) {
                Log.i(TAG, "这次没拨成，让有线回到等插线")
                resumeWiredWaiting()
            }
        }
        // 0.3.43：手机 17 拒过之后的冷却期内，后台一律不自动拨这台手机（蓝牙连上、界面回到前台都不拨），
        // 只有用户自己点出来的动作（byUser：调试回连入口）才放行。要连就点「开始连接」或「新增」。
        val cooldown = pairingRejectCooldownLeft()
        if (cooldown > 0L && !byUser) {
            Log.i(TAG, "17 冷却中（还剩 $cooldown 毫秒），不自动拨手机（$why）：等用户点「开始连接」")
            setAutoHold(AutoHold.PAIRING_REJECTED)
            return giveUp()
        }
        if (attempt != null || waitingForUi) {
            Log.i(TAG, "已经有连接在进行或在等界面，不拨手机（$why）")
            return
        }
        val hold = ReconnectPolicy.hold(reconnectConditions(forDial = true)).takeUnless { it == AutoHold.READY }
        if (hold != null) {
            Log.i(TAG, "不拨手机（$why）：$hold")
            setAutoHold(hold)
            return giveUp()
        }
        if (wiredActive()) {
            if (preemptWired && wiredWaitingForPhone()) {
                Log.i(TAG, "有线在等插线：请它先停下，改为车机主动拨手机（$why）")
                pendingAfterWired = PendingReconnect(address, why)
                stopWiredWaiting()
            } else {
                Log.i(TAG, "有线连接在进行，不拨手机（$why）")
                setAutoHold(AutoHold.WIRED_ACTIVE)
            }
            return
        }
        if (phoneOnCable()) {
            Log.i(TAG, "手机插着数据线，有线优先，不拨手机（$why）")
            return giveUp()
        }
        val adapter = BluetoothStatus.adapter(app)
        val fresh = adapter?.let { phoneName(it, address) }
        if (fresh != null) wirelessPrefs.rememberPhoneName(address, fresh)
        // 0.3.67：读不到名字不再一律放弃。名字只是请手机开认证子通道时带的业务标签（拨号只用地址），
        // 而 17 拒绝后紧接着自动重拨那一下，系统蓝牙往往还没把名字缓存回来——12-23 17:47 现场就是这样
        // 把 STS 口径穷举按死在第 1/8 套。这里改用上次记下的名字接着拨；[requirePhoneName] = false 的
        // 自动重拨即使连缓存都没有，也用地址顶替，先把口径跑完。
        val name = fresh ?: wirelessPrefs.phoneNameOf(address)
        if (name == null && requirePhoneName) {
            Log.i(TAG, "${if (adapter == null) "车机没有蓝牙" else "读不到这台手机的蓝牙名"}，不拨（$why）")
            return giveUp()
        }
        val label = name ?: MacText.mask(address)
        if (name == null) Log.i(TAG, "读不到这台手机的蓝牙名，先用地址顶替当业务标签接着拨（$why）")
        else if (fresh == null) Log.i(TAG, "读不到这台手机的蓝牙名，用上次记下的「$name」接着拨（$why）")
        cancelAutoRetry()
        val target = ReconnectTarget(address, label)
        if (!surfaceUi(why)) {
            Log.i(TAG, "车机主动拨手机（${MacText.mask(address)}）：$why")
            begin(Kind.RECONNECT, reconnect = target, resumeWiredAfter = resumeWiredAfter)
            if (attempt == null) giveUp()
            return
        }
        Log.i(TAG, "车机主动拨手机（${MacText.mask(address)}）：$why；界面带到前台 $SURFACE_WAIT_MS 毫秒后再拨")
        waitingForUi = true
        handler.postDelayed({
            waitingForUi = false
            when {
                attempt != null -> Log.i(TAG, "等界面时已经有连接在进行，不拨了")
                !uiVisible() -> {
                    Log.i(TAG, "界面没能打开（多半缺悬浮窗权限或被系统拦了），这次不拨：开不了热点")
                    setAutoHold(AutoHold.UI_NOT_SHOWN)
                    giveUp()
                }
                else -> {
                    begin(Kind.RECONNECT, reconnect = target, resumeWiredAfter = resumeWiredAfter)
                    if (attempt == null) giveUp()
                }
            }
            syncHotspotStandby()
        }, SURFACE_WAIT_MS)
    }

    private fun uiVisible(): Boolean = (app as? HiCarApp)?.uiVisibility?.visible != false

    /**
     * 车机主动回连前把界面带到前台；界面已经在前台返回 false，否则发出打开请求后返回 true。
     *
     * 一是车主要看到投屏；二是安卓 10 起定位权限是「使用期间允许」，只有界面在前台才算数（前台服务不算），
     * 界面不在前台时系统不让开热点（2026-11-22 实车：手机蓝牙连上触发、界面在后台，认证通过后开热点被拒
     * 「does not have Coarse/Fine Location permission」）。安卓 10 起后台打开界面要悬浮窗权限，没有时请求不报错、界面不出来。
     */
    private fun surfaceUi(why: String): Boolean {
        if (uiVisible()) return false
        Log.i(
            TAG,
            "车机主动回连：界面不在前台，先带到前台（$why）" + if (overlayGranted()) "" else "；没有悬浮窗权限，多半被系统拦下",
        )
        try {
            app.startActivity(BootStart.surfaceIntent(app))
        } catch (e: RuntimeException) {
            Log.w(TAG, "带不到前台：${e.javaClass.simpleName}：${e.message}")
        }
        return true
    }

    private fun overlayGranted(): Boolean = !BootStartPolicy.overlayRequired(Build.VERSION.SDK_INT) || BootStart.canDrawOverlays(app)

    /** 车机蓝牙记下的这台手机的名字（请手机开认证子通道时当业务标签；实车只验证过和手机蓝牙名一致的情况）。 */
    @SuppressLint("MissingPermission")
    private fun phoneName(adapter: BluetoothAdapter, address: String): String? = try {
        adapter.getRemoteDevice(address).name?.takeIf { it.isNotBlank() }
    } catch (e: IllegalArgumentException) {
        null
    } catch (e: SecurityException) {
        null
    }

    /**
     * 这台手机的经典蓝牙现在连没连着车机。用的是系统的隐藏接口（BluetoothDevice.isConnected），拿不到时返回 null（不知道）。
     */
    private fun phoneConnected(adapter: BluetoothAdapter, address: String): Boolean? = try {
        val device = adapter.getRemoteDevice(address)
        (android.bluetooth.BluetoothDevice::class.java.getMethod("isConnected").invoke(device) as? Boolean).also {
            Log.i(TAG, "手机蓝牙连着车机：$it（${MacText.mask(address)}）")
        }
    } catch (e: ReflectiveOperationException) {
        Log.i(TAG, "查不到手机蓝牙连没连着（${e.javaClass.simpleName}）")
        null
    } catch (e: RuntimeException) {
        Log.i(TAG, "查不到手机蓝牙连没连着（${e.javaClass.simpleName}）")
        null
    }

    /** 清单里「手机蓝牙连上」的入口：开关开着、没开只用数据线连接时启用。退出应用或车机休眠时一律不启用。 */
    private fun syncBluetoothReceiver() {
        val listen = !exitedByUser && sleeping == null &&
            BluetoothTrigger.listens(wirelessPrefs.connectOnBluetooth, wirelessPrefs.wiredOnly)
        BluetoothConnectionReceiver.sync(app, listen)
    }

    /**
     * 判断「自动连接手机」时的条件快照。[forDial]：马上要拨（触发规则已经定了拨谁），不再看开关、记录和悬浮窗（悬浮窗另看界面出没出来），
     * 有线在进行另外处理。
     */
    private fun reconnectConditions(forDial: Boolean = false): ReconnectPolicy.Conditions {
        val adapter = BluetoothStatus.adapter(app)
        val sdk = Build.VERSION.SDK_INT
        val address = BluetoothAddressPolicy.chooseForWireless(DeviceInfo.localBluetoothAddress(app), settings.manualBluetoothAddress).address
        return ReconnectPolicy.Conditions(
            enabled = forDial || wirelessPrefs.connectOnBluetooth,
            wiredOnly = wirelessPrefs.wiredOnly,
            wiredActive = !forDial && wiredActive(),
            hotspotSupported = WirelessNetworkPlan.hotspotSupported(sdk),
            identityLoaded = IdentityLoader.load(app) is IdentityLoader.Result.Loaded,
            bluetoothAddressKnown = address != null,
            bluetoothOn = BluetoothStatus.state(adapter) == BluetoothStatus.State.ON,
            permissionsGranted = WirelessPermissions.missing(sdk) { granted(it) }.isEmpty(),
            knownPhones = if (forDial) 1 else wirelessPrefs.knownPhones.size,
            overlayGranted = forDial || overlayGranted(),
        )
    }

    private fun cancelAutoRetry() {
        val retry = autoRetry ?: return
        handler.removeCallbacks(retry)
        autoRetry = null
        autoRetryPending = false
    }

    /** 0.3.54：热点路线这次没通、要把直连组重来一次的那次连接（收尾后消费掉）。 */
    @Volatile
    private var directRetryForAttempt: Int = 0

    /** 0.3.54：下一次 [begin] 不要再顺带请求车机「允许调试」（自动切直连重来时不打扰车主）。 */
    @Volatile
    private var suppressHotspotApproval: Boolean = false

    /** 0.3.54：热点路线的「等了多久手机还没连端口」巡检任务（见 [startHotspotWatch]）。 */
    @Volatile
    private var hotspotWatch: Runnable? = null

    /**
     * 0.3.54：热点这条路这次没通（手机进了热点却始终没连车机端口），收尾后用直连组重来一次。
     *
     * 只在同一次「点开始」里发生，最多一次；车主自己按了停不重来；设置里钉死车机热点不重来。
     * 这样车主点一下就能连上，不用自己去设置里切无线方式、也不用为了直连先把热点关掉。
     */
    private fun maybeRetryWithDirect(current: Attempt) {
        if (directRetryForAttempt != current.id) return
        directRetryForAttempt = 0
        if (attempt != null) {
            Log.i(TAG, "[${current.id}] 已经有新的连接在跑，不用直连组重来")
            return
        }
        if (current.stopReason == StopReason.USER) {
            Log.i(TAG, "[${current.id}] 车主自己停的，不用直连组重来")
            return
        }
        if (!wirelessPrefs.forceDirectNextRoute()) {
            Log.i(TAG, "[${current.id}] 设置里钉死了「车机自带热点」，不用直连组重来")
            return
        }
        Log.i(TAG, "[${current.id}] ${DIRECT_RETRY_DELAY_MS} 毫秒后用直连组重来一次")
        handler.postDelayed({
            if (attempt == null) {
                // 直连组不依赖车机热点：重来的这一趟不再弹「允许调试」，免得打断车主。
                suppressHotspotApproval = true
                begin(Kind.MANUAL)
            }
        }, DIRECT_RETRY_DELAY_MS)
    }

    private fun setAutoHold(hold: AutoHold?) {
        apply(WirelessSignal.AutoHoldChanged(hold))
    }

    /** 这次连接还在等手机经蓝牙连上（没在收尾）。 */
    private fun isWaiting(current: Attempt): Boolean = !current.phoneSeen && !current.tearingDown

    /** 让出还在等手机的无线连接：默认只让自动进入的等回连，[anyKind] 时扫码等待、车机在拨也让；让了返回 true。 */
    private fun yieldWaiting(why: String, anyKind: Boolean = false): Boolean {
        val current = attempt ?: return false
        if (!anyKind && current.kind != Kind.AUTO) return false
        if (!isWaiting(current)) return false
        Log.i(TAG, "$why，停止第 ${current.id} 次无线连接（${current.kind}，手机还没连上），让给有线")
        current.stopReason = StopReason.YIELD
        current.causes.onUserStop()
        apply(WirelessSignal.StopRequested)
        teardown(current)
        return true
    }

    /** 下一个广播序列号。 */
    private fun nextBeaconSequence(): Int {
        beaconSequence = BleAdvertisement.nextSequence(beaconSequence)
        return beaconSequence
    }

    // ---------------------------------------------------------------- 一次连接

    /** 这次连接是怎么开始的。 */
    private enum class Kind {
        /** 用户点了开始（或清除配对记录后重新开始）。 */
        MANUAL,

        /** 自动进入的「等已配对的手机回连」。 */
        AUTO,

        /** 车机主动回连：车机去拨已配对的手机（手机蓝牙连上车机时、或调试入口），不发广播、不出二维码。 */
        RECONNECT,
    }

    /** 车机主动回连要拨的手机：蓝牙地址和设备名（请手机开认证子通道时的业务标签）。 */
    private class ReconnectTarget(val address: String, val name: String)

    /** 有线在等插线时来了要拨的手机：等有线停好后再拨。 */
    private class PendingReconnect(val address: String, val why: String)

    /** 本机为什么停掉这次连接（会话自己结束的为 null）。决定之后自动回连多久再来。 */
    private enum class StopReason {
        USER,

        /** 让给有线。 */
        YIELD,

        /** 按新设置重开等待。 */
        RESTART,

        /** 关掉了自动回连。 */
        AUTO_OFF,

        /** 前台服务起不来或被系统结束：等界面回到前台再试。 */
        SERVICE_GONE,

        /** 车机休眠（熄火断电、黑屏过久）：停播、不再邀请手机。 */
        SLEEP,

        /** 0.3.54：走车机自带热点时手机始终没连上端口，本次连接内改用直连组重来（见 [startHotspotWatch]）。 */
        HOTSPOT_TIMEOUT,
    }

    private inner class Attempt(
        val id: Int,
        val kind: Kind,
        val config: WirelessReceiverConfig,
        adapter: BluetoothAdapter,
        host: HostIdentity,
        beaconOptions: ReconnectBeacon.Options?,
        /** 这次等待是这台手机的经典蓝牙连上才开始的（地址），其他为 null。 */
        val bluetoothTrigger: String?,
        /** 车机主动回连的目标（[Kind.RECONNECT]），其他为 null。 */
        reconnect: ReconnectTarget?,
        /** 有线是为这次让出来的：结束后让有线回到等插线。 */
        val resumeWiredAfter: Boolean = false,
        /** 这次不开本地热点，改建 WiFi 直连组（设置里「无线方式」选了直连）。 */
        val directGroup: Boolean = false,
        /** 这次不开本地热点，用车主已经打开的车机自带热点（设置里「无线方式」选了车机自带热点）。 */
        val carHotspot: CarHotspotSettings? = null,
        /** 车机自带热点没开着时经车机本机 ADB 自动打开、结束时关掉（设置里「自动打开车机热点」）。 */
        val carHotspotAutoOpen: Boolean = false,
        /** 连接前让车机自带热点按原配置重开一次（设置里「连接前重开一次车机热点」，与 [carHotspotAutoOpen] 独立）。 */
        val carHotspotRebuild: Boolean = false,
        /** 扫码等待时同时由车机去拨的手机（[Kind.MANUAL] 点「开始」时），其他为 null。 */
        val dial: ReconnectTarget? = null,
    ) {
        /** 投屏开始过。 */
        var projected = false

        /** 连接串已经发给手机（进到「等手机连上端口」这一步）。0.3.52：走车机热点时靠它判断手机到底有没有连上来。 */
        @Volatile
        var infoSent = false

        /** 手机真连上了车机的数据端口（进入 WiFi 握手）。连上过就不算「手机没连上端口」。 */
        @Volatile
        var phoneJoined = false

        /** 0.3.54：热点这条路没通、已经改成直连组重来过（一次点按内只切一次，避免两条路来回撞）。 */
        @Volatile
        var switchedToDirect = false

        /**
         * 0.3.56：这次连接里车机热点被我们自己停掉过（「连接前重开热点」先停后开、开没开回来）。
         * 12-18 日志：`stopSoftAp` 生效、`startSoftAp` 失败，热点就此关掉，收尾没人管，车主退出后得自己进设置再点一次。
         * 置了它就说明「车主原本开着的热点是被我们弄没的」，收尾必须补开，与「自动打开车机热点」设置无关。
         */
        @Volatile
        var hotspotMayBeOff = false

        /**
         * 0.3.70：这次连接里「自动打开车机热点」已经明确开不了（ADB 连不上、系统没有接口、没授权……）。
         * 置了它，收尾的 [restoreCarHotspot] 不再拿同一套理由撞第二次：12-27 现场每轮收尾都多打一条
         * 「车机热点没能开回来（ADB_OFF）」，而热点本来就不归我们管。
         */
        @Volatile
        var hotspotOpenRejected = false

        /** 0.3.54：连接串发出的时刻（elapsedRealtime），0 表示还没发。热点路线据此算「等了多久手机还没连端口」。 */
        @Volatile
        var infoSentAtElapsed = 0L

        /** 0.3.54：认证跑通的时刻（elapsedRealtime），0 表示还没跑通。认证通了却不进数据端口＝热点这条路卡住。 */
        @Volatile
        var authenticatedAtElapsed = 0L

        /** 0.3.54：正在等车主在手机上输连接码。这时卡的是人，不计入「热点不通」的等待时间。 */
        @Volatile
        var pendingPinPairing = false

        /** 0.3.54：开始等车主输连接码的时刻（elapsedRealtime），0 表示没在等。等太久也要切直连，见 HOTSPOT_PIN_WAIT_MS。 */
        @Volatile
        var pinPairingAtElapsed = 0L

        /** 这次连的手机的蓝牙地址：主动回连时是拨的那台，扫码时手机经蓝牙连上来才知道；投屏开始后记进「连成功过的手机」。 */
        var phoneAddress: String? = reconnect?.address

        /** 这台手机的认证身份（[SessionEvent.Authenticated] 带上来），「已连接设备」靠它把连接记到对应那一条上。 */
        var peerAuthId: String? = null

        val sink = ForwardingSink()
        val startedAt = SystemClock.elapsedRealtime()

        /** 车机媒体键的去处（[MediaKeys]）：按键在主线程上转进来，投到协议线程上经桥接发给手机。 */
        val keys = MediaKeys.Target("无线 #$id") { key ->
            if (!tearingDown) runner.submit { MediaKeys.sendNow("无线 #$id", key, bridge::sendInput) }
        }
        val mediaKeysDeclared = config.mediaKeyInput

        /**
         * 声音出口：音频回调在协议线程上，收尾时在执行器停下之后关。日志里的连接编号加上偏移，和有线的区分开。
         * 车机这边的焦点变化投到协议线程上经桥接发给手机。
         */
        val audio: AudioOutput = AudioOutput(
            app, AUDIO_ID_BASE + id,
            wireless = true,
            mediaFocusChanged = { held -> MediaKeys.mediaFocus(keys, held) },
        ) { change -> runner.submit { bridge.sendAudioFocus(change) } }
        val session: WirelessReceiverSession = WirelessReceiverSession(config, sink, audio)
        private val results = RunnerResults()
        val executor = WirelessPlatformExecutor(
            openRfcomm = { name, uuid, events -> RfcommServer(adapter, name, uuid, events, "HiCar-Rfcomm-$id") },
            dialRfcomm = { address, uuid, channel, events ->
                val byChannel = channel.takeUnless { DebugOverrides.forceRfcommSdp }
                if (channel != null && byChannel == null) Log.i(TAG, "[$id] 调试开关：认证子通道改按 SDP 查")
                RfcommClient(adapter, address, uuid, events, "HiCar-Wireless-$id-dial", byChannel)
            },
            // 会话在手机认证通过后才要热点；无线开着时热点已经先开好留着，这里直接接手。之前排的「恢复车机 WiFi」作废。
            startHotspot = { events ->
                val car = carHotspot
                if (car != null) {
                    // 车机自带热点是车主开的：不开本地热点，也不排「恢复车机 WiFi」。
                    CarHotspot(
                        app, car, events,
                        if (carHotspotAutoOpen) hotspotSwitch(this@Attempt) else null,
                        if (carHotspotRebuild) hotspotRebuild(this@Attempt) else null,
                    ) {
                        Log.i(TAG, "[$id] 车机热点：$it")
                    }
                } else {
                    // 0.3.36：读不到车机热点就报错，不再自己开一个随机的本地热点（自建会换掉名称和密码，
                    // 跟车机自己那个热点对不上，手机按连接串连不进来）。
                    Log.i(TAG, "[$id] 热点：读不到车机热点配置，不自建本地热点")
                    events.onFailed("读不到车机热点配置：请先在车机上打开热点")
                    NoopHotspotHandle
                }
            },
            // 直连：不开热点、不动车机自己的 WiFi，所以也不排「恢复车机 WiFi」。
            startDirect = if (directGroup) {
                { events ->
                    WifiDirectGroupOwner(
                        app,
                        events,
                        fixedName = wirelessPrefs.directGroupName,
                        fixedPass = wirelessPrefs.directGroupPassphrase,
                        // 0.3.53：车机自带热点开着时系统往往把 WiFi 关掉，建直连组却要 WiFi 开。以前只能让车主
                        // 自己去设置里点一次（0.3.52 甚至错判成「直连组不依赖 WiFi 开关」，实车证明那次是车主手动开的）。
                        // 这里给一个本机 shell 通道，关着时自己开，只动开关，事后写进日志。
                        wifiSwitch = ShellWifiSwitch(app),
                    ) { Log.i(TAG, "[$id] 直连：$it") }
                }
            } else {
                null
            },
            results = results,
            onEvent = { event -> onWirelessEvent(this, event) },
            log = { Log.i(TAG, "[$id] $it") },
            // 连接串发出去以后等几秒（手机要时间关联、拿地址），趁热点还开着抓一次网络现场写进日志：
            // 失败以后再导出诊断，热点早关了，关联站点和租约都读不到，所以要在连接过程中抓。
            probeSnapshot = {
                Thread({
                    try {
                        Thread.sleep(SNAPSHOT_DELAY_MS)
                    } catch (interrupted: InterruptedException) {
                        return@Thread
                    }
                    val snapshot = HotspotSnapshot.collect(app, full = false)
                    Log.i(TAG, "[$id] 连接中网络现场：${snapshot.summary}")
                    for (line in snapshot.lines) Log.i(TAG, "[$id] 现场｜$line")
                }, "HiCar-Wireless-$id-snapshot").apply { isDaemon = true }.start()
            },
        )
        val bridge: WirelessRunnerBridge = WirelessRunnerBridge(
            session,
            reconnect?.let { target -> { now: Long -> session.startReconnect(target.address, target.name, now) } }
                ?: dial?.let { target -> { now: Long -> session.startWithDial(target.address, target.name, now) } }
                ?: session::start,
        ) { output -> executor.execute(output) }
        val runner: SocketRunner = SocketRunner(
            bridge,
            { event -> onProtocolEvent(this, event) },
            SocketRunner.Options(threadName = "HiCar-Wireless-$id", log = { Log.i(TAG, "[$id] 执行器：$it") }),
        )
        val causes = WirelessEndTracker()
        var touchNegotiated = false
        var keyNegotiated = false
        @Volatile
        var tearingDown = false
        var finished = false

        /** 手机经蓝牙连上过。 */
        var phoneSeen = false
        var stopReason: StopReason? = null

        /** BLE 广播和 GATT 服务端；这次不发广播为 null。只在调度线程上用。 */
        val beacon: ReconnectBeacon? = beaconOptions?.let { options ->
            ReconnectBeacon(
                context = app,
                adapter = adapter,
                host = host,
                options = options,
                sequence = { nextBeaconSequence() },
                handler = handler,
                onStatus = { status -> onBeaconStatus(this, status) },
                log = { Log.i(TAG, "[$id] 广播：$it") },
            )
        }

        /**
         * 协议线程建、调度线程收尾时关，两边都在 [decoderLock] 里改。收尾在关执行器之前就置了 [tearingDown]：
         * 执行器关闭超时、强行放弃时协议线程可能还在建解码器，靠这把锁保证建了的一定被收尾关掉，收尾之后不再建。
         */
        @Volatile
        var videoDecoder: VideoDecoder? = null
        val decoderLock = Any()

        @Volatile
        var inputReady = false

        init {
            results.runner = runner
            results.bridge = bridge
            bridge.attach(runner)
        }
    }

    /** 视频回调的转接：解码器要等协商出参数才建，建好前到的帧丢掉（第一帧总在 PLAY 之后）。 */
    private class ForwardingSink : AccessUnitSink {
        @Volatile
        var target: AccessUnitSink? = null

        override fun onAccessUnit(unit: AccessUnit) {
            target?.onAccessUnit(unit)
        }
    }

    /** 会话事件（TCP 段与认证），在协议线程上。 */
    private fun onProtocolEvent(current: Attempt, event: SessionEvent) {
        if (event is SessionEvent.Diagnostic) Log.d(TAG, "[${current.id}] $event") else Log.i(TAG, "[${current.id}] $event")
        // 在协议线程上同步建好解码器：之后的帧也在这个线程上送，保证第一帧到时解码器已经接上。
        if (event is SessionEvent.VideoNegotiated) prepareDecoder(current, event.video)
        // 0.3.52：手机真连上了车机端口。走车机热点时用这个区分「手机没连上来」和「连上来又断了」。
        if (event is SessionEvent.PhoneConnected) current.phoneJoined = true
        post { onSessionEvent(current, event) }
    }

    /** 无线事件，在协议线程上（经执行器转来）。 */
    private fun onWirelessEvent(current: Attempt, event: WirelessEvent) {
        Log.i(TAG, "[${current.id}] $event")
        // 结束原因按发生的先后记，不等调度线程排到。
        if (event is WirelessEvent.Ended) current.causes.onSessionEnded(event.reason)
        // 0.3.52：连接串已下发＝走到「等手机连上端口」这一步。后面手机一直没连上来，就是这条路不通。
        if (event is WirelessEvent.ConnectionInfoSent) {
            current.infoSent = true
            // 0.3.54：记下时刻，供 [startHotspotWatch] 判断热点这条路等了多久。
            if (current.infoSentAtElapsed == 0L) current.infoSentAtElapsed = SystemClock.elapsedRealtime()
        }
        post {
            if (current !== attempt || current.finished) return@post
            when (event) {
                // 蓝牙控制监听开好了，手机连上来有地方接：这时才挂 GATT、发广播。
                is WirelessEvent.PairingReady -> current.beacon?.onListenerReady()
                is WirelessEvent.PhoneBluetoothConnected -> {
                    current.phoneSeen = true
                    current.phoneAddress = event.address
                    current.beacon?.stop("手机经蓝牙连上了")
                    // 手机真连上来了：黑屏兜底不能再停这一次连接。
                    cancelIdleSleepWatch()
                }
                is WirelessEvent.Ended -> current.beacon?.stop("连接结束")
                else -> Unit
            }
            apply(WirelessSignal.Wireless(event))
            if (event is WirelessEvent.Ended) {
                noteRouteOutcome(current, event.reason)
                if (current.tearingDown) maybeFinish(current) else teardown(current)
            }
        }
    }

    /**
     * 0.3.51：把这次走的哪条无线方式、结果如何记进设置，给「无线方式自动判定」下次用。
     *
     * 只记一种情况：走的是车机自带热点、连接串已经发给手机，但手机**始终没连上车机的数据端口**，全程没投屏成功。
     * 实车日志里这条路每次都是「手机已经进了热点（系统报客户端数≥1）、却始终不连车机的数据端口」，改走直连组立刻投屏；
     * 记下来以后 AUTO 就先走直连组，别每次都先撞一遍不通的路。热点真投屏成功时由 [onSessionEvent] 撤掉记号。
     *
     * 0.3.52 的修正：0.3.51 只认「结束原因正好是 Failed(PHONE_JOIN)」。可 12-17 07:38～07:40 的实车日志里，三次走热点
     * 都是连接串发出后手机把蓝牙控制通道关了、端口一直没人来连，车主等不下去按了停止（`Ended(本机停止)`），记号一次都
     * 没落下——AUTO 每次还是先撞热点，最后靠手动选直连组才投屏成功。现在按「有没有真连上端口」算：手机连上过端口的
     * （[Attempt.phoneJoined]）不记，其余（失败、超时、车主停掉）只要连接串发出去过就记。
     */
    private fun noteRouteOutcome(current: Attempt, reason: WirelessEndReason) {
        if (current.carHotspot == null) return
        // 投屏成功过就不算这条路不通（成功时记号已由 VideoStarted 撤掉）。
        if (current.projected) return
        // 手机真连上过端口、之后才断的，是别的原因，不记「热点不通」。
        if (current.phoneJoined) return
        val failed = reason as? WirelessEndReason.Failed
        val failedJoin = failed?.step == WirelessStep.PHONE_JOIN
        // 0.3.51 只认 Failed(PHONE_JOIN)；实车里这条路多是车主等不下去按停止，所以只要连接串发出去过、手机始终没连上端口，也算这条路不通。
        if (!failedJoin && !current.infoSent) return
        val why = if (failedJoin) failed?.detail.orEmpty() else "连接串已发出、手机没连上车机端口就结束了（$reason）"
        wirelessPrefs.recordHotspotJoinFailure()
        Log.i(
            TAG,
            "[${current.id}] 热点模式卡在「手机进了热点但没连车机端口」（$why）：已记下留痕",
        )
        // 0.3.54：热点这条路这次没通，就当场兜一次——收尾后用直连组重来，车主不用自己去切无线方式。
        // 实车 12-13/12-14/12-16/12-17 都是这个形态：热点卡在等手机连端口，直连组立刻能投屏。
        // 一次点按内只切一次（[Attempt.switchedToDirect]），避免热点、直连两条路来回撞。
        if (current.switchedToDirect) {
            Log.i(TAG, "[${current.id}] 热点、直连两条路这次都没通，不再自动重来，等车主处理")
            return
        }
        current.switchedToDirect = true
        directRetryForAttempt = current.id
        Log.i(TAG, "[${current.id}] 本次连接内改用直连组重来一次（只影响这一次，下次热点开着还是优先走热点）")
    }

    /** 广播的情况（调度线程上，ReconnectBeacon 回调）。 */
    private fun onBeaconStatus(current: Attempt, status: BeaconStatus) {
        if (current !== attempt || current.finished) return
        if (status is BeaconStatus.Failed) Log.w(TAG, "[${current.id}] 广播发不了：${status.reason}，已配对的手机不能自动回连，只能扫码")
        apply(WirelessSignal.Beacon(status))
    }

    /**
     * 把这次连上的手机记进「已连接设备」：可读名称、蓝牙地址、最后连接时间。
     * 元数据只是给设置页显示用，写不进去不影响连接（见 [FileTrustStore.recordConnected]）。
     */
    private fun recordPeerConnected(current: Attempt, peerAuthId: String?) {
        if (peerAuthId.isNullOrEmpty()) return
        val store = current.config.trustStore as? FileTrustStore ?: return
        store.recordConnected(peerAuthId, current.phoneAddress)
        // 多了一台记着的手机：首页据此只出二维码，设置页的「已连接设备」跟着刷新（口径=可信且不在待重配）。
        apply(WirelessSignal.RememberedPeersChanged(store.trustedPeerCount))
    }

    private fun onSessionEvent(current: Attempt, event: SessionEvent) {
        if (current !== attempt || current.finished) return
        apply(WirelessSignal.Session(event))
        when (event) {
            // 投屏开始了才算连成功：记下这台手机，之后「自动连接手机」就会拨它。
            is SessionEvent.VideoStarted -> {
                current.projected = true
                // 直连投屏期间车机 WiFi 没连网络、系统会定时扫描；用车机自带热点时，有的车机自己的 WiFi 还开着、没连网络，
                // 也会一边开热点一边搜（多数车机开热点时 WiFi 是关的，就不用管）。设置打开时暂停（见 [ScanPause]）。
                val searchingBesideHotspot = current.carHotspot != null && WifiStatus.clientSearching(app)
                if (current.carHotspot != null) {
                    Log.i(TAG, "[${current.id}] 投屏开始：车机自己的 WiFi${if (searchingBesideHotspot) "开着、没连网络（会一直搜）" else "没在搜"}")
                    // 0.3.51：热点这条路真投屏成功过，说明这台车机的热点其实能走通，撤掉自动判定的「热点不通」记号。
                    if (wirelessPrefs.hotspotModeKnownBroken) {
                        wirelessPrefs.clearHotspotJoinFailure()
                        Log.i(TAG, "[${current.id}] 热点模式投屏成功：撤掉「热点不通」记号，自动判定恢复优先热点")
                    }
                }
                if (current.directGroup || searchingBesideHotspot) scanPause?.sessionStarted(current.id)
                current.phoneAddress?.let { address ->
                    if (wirelessPrefs.rememberPhone(address)) Log.i(TAG, "记下连成功的手机（${MacText.mask(address)}），之后会自动连它")
                }
                recordPeerConnected(current, current.peerAuthId)
            }
            // 认证跑通（首次配对或免码回连）：记进设置里的「已连接设备」。
            is SessionEvent.Authenticated -> {
                current.peerAuthId = event.peerAuthId
                // 0.3.54：认证跑通却迟迟不进数据端口，是热点这条路在本车固件上最常见的卡点（见 [startHotspotWatch]）。
                current.authenticatedAtElapsed = SystemClock.elapsedRealtime()
                current.pendingPinPairing = false
                recordPeerConnected(current, event.peerAuthId)
                // 0.3.22：认证已经跑通，上一轮失败时自动开的补配对入口就可以收了（广播一直开着会让手机反复看到可配对设备）。
                closeAutoLePairing("认证已跑通")
                // 0.3.60：这一趟已经通了，17 冷却与连拒计数一起作废——下次失败重新从 1 分钟起算。
                clearPairingReject("认证已跑通")
                // 0.3.66：只有「免码回连」跑通才说明当前这套 STS 证明签名口径被手机认了。
                // PIN 配对跑通走的是 PAKE，压根没验过 STS。12-23 12:18 现场就是栽在这里：首配投屏成功后
                // 被错当成「口径跑通」收了口，keepPairingRecordOnReject 跟着回 false，下一趟免码回连的 17
                // 立刻把刚建好的配对记录作废（剩余记录数=0），第二套口径连 TRUSTED_RECONNECT 都进不去，
                // 穷举断在 1/8。
                if (event.mode == AuthMode.TRUSTED_RECONNECT) {
                    // 0.3.69：免码回连跑通，被动轮数归零，下次再出问题从头数。
                    stsSweepPassiveRounds = 0
                    if (!StsVariantStore.sweepDone(app)) {
                        StsVariantStore.finishSweep(app)
                        Log.i(
                            TAG,
                            "STS 证明签名口径 ${StsProofVariants.describe(StsProofVariants.current)} 被手机认可：" +
                                "固定为现场口径，本轮口径穷举结束",
                        )
                    }
                } else {
                    // 刚配对成功 = 手机侧配对状态刚刷新，之前那些 17 不能算在这一轮头上：重开一轮穷举，
                    // keep 标志回到 true，下一趟 17 不再作废这条新记录。
                    StsVariantStore.restartSweep(app)
                    Log.i(
                        TAG,
                        "配对跑通（${event.mode}）：口径穷举重新开一轮——配对走 PAKE，" +
                            "不代表哪套 STS 证明签名口径被手机认可，下一趟免码回连照旧逐套试",
                    )
                }
            }
            // 0.3.54：正在等车主在手机上输连接码——这时卡的是人，不计入「热点不通」的等待（[startHotspotWatch]）。
            is SessionEvent.AuthStarted -> {
                current.pendingPinPairing = event.mode == AuthMode.PIN_PAIRING
                // 0.3.54：等车主输码要计时，等太久也要放行到「热点不通」的判断里去（见 HOTSPOT_PIN_WAIT_MS）。
                if (current.pendingPinPairing && current.pinPairingAtElapsed == 0L) {
                    current.pinPairingAtElapsed = SystemClock.elapsedRealtime()
                }
            }
            is SessionEvent.VideoNegotiated -> {
                current.touchNegotiated = event.video.touchInput
                current.keyNegotiated = event.video.keyInput
                MediaKeys.negotiated(
                    current.keys,
                    current.mediaKeysDeclared,
                    event.video.keyInput,
                    event.video.androidKeyCodes,
                )
            }
            // PLAY 只在回控连上后才发：手机接受了 PLAY，回控就绪。
            SessionEvent.PlayAccepted -> {
                current.inputReady = current.touchNegotiated && !current.tearingDown
                if (current.keyNegotiated && !current.tearingDown) MediaKeys.ready(app, current.keys)
            }
            is SessionEvent.DeviceSessionReady -> CarHome.onDeviceSessionReady()
            SessionEvent.ProjectionPaused -> CarHome.onProjectionPaused("无线 #${current.id}")
            else -> Unit
        }
    }

    private fun prepareDecoder(current: Attempt, video: VideoParameters) {
        val decoder = synchronized(current.decoderLock) {
            if (current.tearingDown) return
            current.videoDecoder ?: VideoDecoder(DecoderListener(current.id)).also {
                current.videoDecoder = it
                current.sink.target = it
                mutableDecoder.value = it
            }
        }
        decoder.prepare(video.width, video.height, video.fps)
    }

    private inner class DecoderListener(private val attemptId: Int) : VideoDecoder.Listener {
        override fun onVideoSizeChanged(width: Int, height: Int) {
            post { if (attempt?.id == attemptId) apply(WirelessSignal.VideoSize(width, height)) }
        }

        override fun onDecoderUnavailable(detail: String) {
            post { if (attempt?.id == attemptId) apply(WirelessSignal.DecoderProblem(detail)) }
        }
    }

    /**
     * 0.3.54：热点这条路走不通时，别让车主一直干等。
     *
     * 实车日志（2026-12-17 20:25~20:26）上是这么卡的：认证跑通了、连接串也发下去了，手机却始终没连上车机端口，
     * 界面停在「等手机连进来」，最后是车主自己按停止。这里按时间兜底——走车机自带热点、连接串已发、
     * 手机一直没连端口（或者认证跑通后又等了一会），就按「热点这条路不通」收尾，
     * 由 [maybeRetryWithDirect] 用直连组在同一次点按里重来一次。
     *
     * 等车主输连接码的时候不算（[Attempt.pendingPinPairing]）：那时卡的是人，不是热点。
     */
    private fun startHotspotWatch(current: Attempt) {
        cancelHotspotWatch()
        val step = object : Runnable {
            override fun run() {
                hotspotWatch = null
                if (current !== attempt || current.finished || current.tearingDown) return
                if (current.carHotspot == null || current.projected || current.phoneJoined) return
                if (current.switchedToDirect) return
                val now = SystemClock.elapsedRealtime()
                // 正在等车主输配对码：这段不算热点不通（手机上可能在忙），但也不能无限等——等过一个上限
                // 还没输完，就当这次热点路线也没走通，照样切直连重来。
                val pinWaited = if (current.pinPairingAtElapsed > 0L) now - current.pinPairingAtElapsed else 0L
                val pinStuck = current.pendingPinPairing && pinWaited >= HOTSPOT_PIN_WAIT_MS
                if (current.pendingPinPairing && !pinStuck) {
                    hotspotWatch = this
                    handler.postDelayed(this, HOTSPOT_WATCH_STEP_MS)
                    return
                }
                val sinceInfo = if (current.infoSentAtElapsed > 0L) now - current.infoSentAtElapsed else -1L
                val sinceAuth = if (current.authenticatedAtElapsed > 0L) now - current.authenticatedAtElapsed else -1L
                val stuckByAuth = sinceAuth >= HOTSPOT_PORT_WAIT_AFTER_AUTH_MS
                val stuckByInfo = sinceInfo >= HOTSPOT_PORT_WAIT_MS
                if (!stuckByAuth && !stuckByInfo && !pinStuck) {
                    hotspotWatch = this
                    handler.postDelayed(this, HOTSPOT_WATCH_STEP_MS)
                    return
                }
                val detail = buildString {
                    if (pinStuck) append("在等车主输配对码 ${pinWaited / 1000} 秒没输完")
                    if (pinStuck && (stuckByAuth || stuckByInfo)) append("、")
                    if (stuckByAuth) append("认证已跑通 ${sinceAuth / 1000} 秒")
                    if (stuckByAuth && stuckByInfo) append("、")
                    if (stuckByInfo) append("连接串已发 ${sinceInfo / 1000} 秒")
                }
                Log.w(
                    TAG,
                    "[${current.id}] 热点这条路不通：$detail，手机始终没连上车机端口" +
                        "（走的是车机自带热点，${current.carHotspot?.band?.label}）：本次连接内改用直连组重来一次",
                )
                current.switchedToDirect = true
                directRetryForAttempt = current.id
                // 车主能看懂的一句话：这条连接自己会切直连重来，不用他手动改设置。
                current.causes.onFailure("走车机热点时手机始终没连上车机，已自动改用 WiFi 直连重来一次")
                current.stopReason = StopReason.HOTSPOT_TIMEOUT
                teardown(current)
            }
        }
        hotspotWatch = step
        handler.postDelayed(step, HOTSPOT_WATCH_STEP_MS)
    }

    private fun cancelHotspotWatch() {
        hotspotWatch?.let { handler.removeCallbacks(it) }
        hotspotWatch = null
    }

    /** 执行器意外退出（不会有 Ended 事件）时也要能收尾：另开一个线程等它结束。 */
    private fun watchTermination(current: Attempt) {
        thread(name = "HiCar-WirelessWatch-${current.id}", isDaemon = true) {
            try {
                while (!current.runner.awaitTermination(WATCH_SLICE_MS)) {
                    // 一直等到执行器结束。
                }
            } catch (e: InterruptedException) {
                return@thread
            }
            post { onRunnerTerminated(current) }
        }
    }

    private fun onRunnerTerminated(current: Attempt) {
        if (current.finished) return
        current.runner.failure?.let { failure ->
            Log.e(TAG, "第 ${current.id} 次无线连接的执行器意外结束", failure)
            current.causes.onFailure("执行器意外结束：${failure.javaClass.simpleName}：${failure.message}")
        }
        if (current.tearingDown) {
            maybeFinish(current)
        } else {
            apply(WirelessSignal.StopRequested)
            teardown(current)
        }
    }

    /** 按顺序收尾，见类注释。可重复调用。 */
    private fun teardown(current: Attempt) {
        if (current.tearingDown) return
        current.tearingDown = true
        cancelHotspotWatch()
        current.inputReady = false
        MediaKeys.gone(current.keys)
        // 0. 先停广播：收尾可能要几秒，别让手机这时再按广播连过来。
        current.beacon?.stop("连接收尾")
        // 1. 协议层：会话按顺序收尾（TEARDOWN、关蓝牙、拆 WiFi 网络）；已经结束时立即返回，否则最多阻塞几秒。
        current.runner.close()
        // 2. 声音、解码器：执行器停了就不会再有回调；关闭超时、强行放弃时协议线程可能还在建解码器，见 [Attempt.decoderLock]。
        current.audio.close()
        val decoder = synchronized(current.decoderLock) {
            current.sink.target = null
            mutableDecoder.value = null
            current.videoDecoder.also { current.videoDecoder = null }
        }
        decoder?.close()
        // 3. 平台资源兜底：正常收尾时会话已经逐个关过，这里什么都不剩；执行器意外退出时靠这一步撤掉服务记录、拆 WiFi 网络。
        current.executor.closeAll()
        maybeFinish(current)
    }

    private fun maybeFinish(current: Attempt) {
        if (current.finished || !current.tearingDown || !current.runner.isTerminated) return
        current.finished = true
        scanPause?.sessionEnded(current.id)
        // 兜底：广播、GATT、定时一样不留。
        current.beacon?.stop("兜底")
        if (current.beacon?.isClean == false) Log.e(TAG, "[${current.id}] 广播资源没有收干净")
        if (attempt === current) {
            attempt = null
            inputTarget = null
        }
        val cause = current.causes.result()
        Log.i(TAG, "第 ${current.id} 次无线连接已收尾：$cause")
        apply(WirelessSignal.AttemptFinished(cause))
        // 0.3.46：车机 WiFi 被我们开热点顶掉过就必须还回去。
        // 以前这句挂在 [syncHotspotStandby] 里，而那里 wanted 恒为 false、hotspotStandby 初值也是 false，
        // 状态没变化就直接 early return —— 恢复逻辑一次都跑不到，车机 WiFi 停在关着，
        // 车主的原厂 HiCar 也连不上，只能重启车机。这里是一次连接收尾的唯一出口（含失败、超时、
        // 用户停止、服务被系统收回），所以恢复必须在这儿做。
        wifiRestore.onConnectionOver(userStopped = lastEndByUser)
        restoreCarHotspot(current)
        afterAttempt(current)
    }

    /**
     * 收尾把车机热点还回去：直连组拆掉之后、或者这次连接里我们把热点停掉过。
     *
     * 12-18 日志两段证据：
     * - 12:24:36 `stopSoftAp` 生效、`startSoftAp(config)` 失败（`start_unsupported`），热点当场关掉；
     * - 12:25:54 直连组拆掉，之后日志里再没有任何「打开热点」的动作，车主退出后手机上找不到车机热点。
     * [WifiRestore] 只管「车机 WiFi 开关」这一项，看不见热点，所以这里单独补。
     *
     * 0.3.55 只看「自动打开车机热点」设置就 return —— 车主自己开着的热点被我们停掉时这条根本不触发，等于没修。
     * 0.3.56 改成：这次连接把热点停掉过（[Attempt.hotspotMayBeOff]），或者这次既走直连又启动过车机热点，
     * 收尾就补开，不看设置。不满足这两条说明热点没被我们动过（纯直连时车机热点本来就关着），一律不碰 ——
     * 连接结束反而给车主多开一个热点，同样是改环境。
     * 0.3.57 一度把判定写死成 true，12-27 现场证明这会让每轮直连收尾白撞一次打不开的 ADB，0.3.70 撤回。
     * [CarHotspotAuto.open] 本身幂等：热点还开着就是 `ALREADY_ON`，不动名称、口令、频段，也不接管车主的热点。
     */
    private fun restoreCarHotspot(current: Attempt) {
        // 0.3.70：回到「这次真动过热点才补开」，不再写死。
        // 0.3.57 为了「车主退出后手机上找不到车机热点」把这里写死成 true，代价是每一轮连接收尾都去补开一次：
        // 12-27 现场 4 轮连接打了 4 次「车机热点没能开回来（ADB_OFF）」。车主走的是 WiFi 直连组，热点从头到尾
        // 由系统 tethering 自己管（dumpsys 里持有者是 com.android.networkstack.tethering，全日志没有一次
        // stopSoftAp/startSoftAp），本应用既没停过也没开过，收尾的「补开」只是白撞一次连不上的本机 ADB。
        // 另加一条：这次自动开热点已经确认开不了（[Attempt.hotspotOpenRejected]），就不撞第二次。
        val disturbed = (current.hotspotMayBeOff || current.directGroup && current.carHotspotAutoOpen) &&
            !current.hotspotOpenRejected
        if (!disturbed) {
            Log.i(TAG, "[${current.id}] 这次没动车机热点，收尾不碰它")
            return
        }
        val auto = carHotspotAuto
        if (auto == null) {
            Log.w(TAG, "[${current.id}] 收尾该补开车机热点，但应用里没有热点开关，补不了")
            return
        }
        val why = if (current.hotspotMayBeOff) "重开热点把热点停掉了" else "直连结束"
        // 走 ADB 开热点要几秒，不挡收尾（收尾还要回空闲、退前台）。
        thread(name = "HiCar-hotspot-restore-${current.id}", isDaemon = true) {
            val result = runCatching { auto.restore(current.id) }.getOrElse { error ->
                Log.w(TAG, "[${current.id}] $why：补开车机热点时出错（${error.javaClass.simpleName}: ${error.message}）")
                return@thread
            }
            val failure = result.hotspotOpenFailure()
            Log.i(
                TAG,
                if (failure == null) {
                    "[${current.id}] $why：车机热点已开回来（$result，名称/口令/频段没动）"
                } else {
                    "[${current.id}] $why：车机热点没能开回来（$result／$failure），车主得自己在车机设置里打开"
                },
            )
        }
    }

    /** 一次连接收尾之后：回到空闲（更新空闲说明、退出前台）。 */
    private fun afterAttempt(current: Attempt) {
        // 0.3.52：投屏成功过又断的，把「投屏了多久、怎么断的」写进日志。12-17 那次是投屏 8 秒后 PEER_TEARDOWN、
        // 断前还收到一条 DMSDP type=518（isUserDisconnect:0），光看现有日志分不清是手机侧主动还是链路问题。
        if (current.projected) {
            val ms = SystemClock.elapsedRealtime() - current.startedAt
            Log.i(
                TAG,
                "[${current.id}] 投屏结束：从点连接到收尾共 ${"%.1f".format(ms / 1000.0)} 秒，" +
                    "结束原因 ${current.causes.result()}，本机停止=${current.stopReason == StopReason.USER}",
            )
        }
        // 热点跟着连接走：连接结束就关、复查车机 WiFi（见 [syncHotspotStandby]）。不再自动回到等待。
        lastEndByUser = current.stopReason == StopReason.USER
        // 0.3.46：这一轮用「本机存下的上次那份车机热点」去连却没连成，就把那份删掉。
        // 原厂 HiCar 每次连过车机都会换热点名和密码，旧值留着只会一直被拿去重试。
        if (!current.projected && CarHotspotAutoReader.usedLastGood()) {
            CarHotspotAutoReader.forgetLastGood("用它连了一次没连成")
        }
        // 这次真的投上屏了（不是失败循环里的一轮）：失败后的重开退避从头算。
        if (current.projected) {
            manualReopenTimes = 0
            manualReopenedAt = 0L
        }
        current.phoneAddress?.let { triggers.onSessionEnded(it, current.projected, stoppedByUser = lastEndByUser) }
        if (current.resumeWiredAfter && !wirelessPrefs.wiredOnly && !wiredActive()) {
            Log.i(TAG, "无线连接结束，让有线回到等插线（之前为无线让出来的）")
            resumeWiredWaiting()
        }
        if (current.stopReason == StopReason.SLEEP) {
            // 车机睡着了才断的：不再按设置自动重试，也不再留前台服务（等亮屏/上电由 [wakeUp] 按设置恢复）。
            setAutoHold(AutoHold.SLEEPING)
            releaseForeground()
            return
        }
        if (current.stopReason == StopReason.SERVICE_GONE) {
            setAutoHold(AutoHold.FOREGROUND_UNAVAILABLE)
            releaseForeground()
            return
        }
        // 点「开始」时车机拨通了手机、手机却没跟着连（没确认、要输码……）：再亮一次二维码等扫码，这次不拨，不会来回重复。
        val reason = (current.causes.result() as? WirelessEndCause.Session)?.reason
        if (current.dial != null && current.stopReason == null && !current.projected && reason is WirelessEndReason.ReconnectFailed &&
            !wirelessPrefs.wiredOnly && !wiredActive()
        ) {
            Log.i(TAG, "车机拨通了手机但没连成（$reason），改为只等扫码")
            begin(Kind.MANUAL)
            if (attempt != null) return
        }
        // 手机按旧记录免码回连、但两边记录对不上（本机没这台手机的记录，或手机判车机证明无效 = Peer(17)）：
        // 这两种都只能去手机上删掉这台车机再重配，自动免密重试只会让手机在「连接失败 / 未信任」上原地打转。
        // 所以切回可扫码 + 可输码等它重配，但重开要退避、要有次数上限（见 [reopenManualAfterFailure]）。
        if (reason is WirelessEndReason.AuthFailed && reason.failure.isStalePairingRejected &&
            current.stopReason == null && !wirelessPrefs.wiredOnly && !wiredActive()
        ) {
            Log.i(TAG, "手机按旧记录免码回连被拒（${reason.failure}）：这台手机已标成待重配，改为等扫码/输码，不再自动免密重试")
            // 0.3.65：手机以 17 拒掉本机证明时，先看这一轮口径（0.3.67 起 12 套）试完没有。没试完就继续自动试下去：
            // 保留本机配对记录、不进冷却、不开补配对入口，隔 [STS_SWEEP_GAP_MS] 自动换下一套重拨。
            // 12-23 07:32 现场日志证明原来的「17 就作废记录 + 等车主手点开始连接」走不通：
            // 记录作废成 0 台后，下一趟手机还按旧记录免码回连、本机却判 NotTrusted 直接收尾，
            // 8 套口径永远停在第一套，还得每换一套都人工重新 PIN 配对一次。
            // 0.3.71：固定口径测试包（一套口径一个包）。本包只负责验证包自己钉死的那一套，
            // 17 回来就是这一套的结论：口径不推进、配对记录保留、不开补配对入口、不进冷却、
            // 不自动重拨——车主装下一个包直接接着测下一套，不用等车机自己一趟趟穷举。
            // 0.3.73：口径穷举关闭时（默认）走同一条收尾——重配验证要的是干净的一趟结论，
            // 不能被自动换口径 + 3 秒重拨混进来。
            if (reason.failure.isPeerProofRejected && StsProofVariants.pinned) {
                pairingRejectedAt = 0L
                pairingRejectStreak = 0
                stsSweepPassiveRounds = 0
                val variant = StsProofVariants.current
                val how = if (StsProofVariants.isFixed) "固定口径测试包" else "口径穷举已关闭"
                Log.i(
                    TAG,
                    "$how：${StsProofVariants.describe(variant)} 被手机拒（17）——" +
                        "本趟结论＝这一套口径不成立。口径不推进、不自动重拨、本机配对记录保留，" +
                        "可直接断开再连一趟复测，或回手机上删掉本机记录重新配对",
                )
                refreshIdleStatus("口径 $variant 被拒（17）")
                return
            }
            if (reason.failure.isPeerProofRejected) {
                val swept = StsVariantStore.noteSweepReject(app)
                val nextVariant = StsVariantStore.advance(app)
                if (swept < StsProofVariants.SWEEP) {
                    pairingRejectedAt = 0L
                    pairingRejectStreak = 0
                    // 0.3.70：这一轮手机确实自己连上来并给了 17，说明被动通道有效、套数真推进了，
                    // 把「被动空转轮数」清零。以前这里不碰计数、[scheduleStsSweepReconnect] 每趟无条件 +1，
                    // 于是 [STS_SWEEP_PASSIVE_LIMIT]=4 会先于 12 套到点：12-27 现场只试到 #0/#1 就被收口，
                    // 12 套口径永远走不完，等于白补了 peer-first 那一族。
                    stsSweepPassiveRounds = 0
                    Log.i(
                        TAG,
                        "第 $swept/${StsProofVariants.SWEEP} 套口径被手机拒（17）：本机配对记录保留、不作风废，" +
                            "${STS_SWEEP_GAP_MS} 毫秒后自动按 ${StsProofVariants.describe(nextVariant)} 重拨",
                    )
                    scheduleStsSweepReconnect(reason.failure.toString())
                    refreshIdleStatus("STS 口径穷举中")
                    return
                }
                StsVariantStore.finishSweep(app)
                Log.i(
                    TAG,
                    "${StsProofVariants.SWEEP} 套 STS 证明签名口径全部被手机拒（17）：17 不在签名口径上——" +
                        "下一层转 key_alias / peerUserType / 手机侧 hilog；本机恢复「17 后作废配对记录」并进冷却",
                )
            }
            // 0.3.22：光等用户「去手机上删记录再扫码」不够——手机那边看到的是连接失败，用户不知道该怎么办。
            // 这里直接把补配对入口开起来（LePairingPeripheral 的 0x180F 服务 + 带设备名的广播），
            // 手机在 HiCar 里重新扫码/输码就能配上，不用再等用户翻到设置页手动点「补配对」。
            openAutoLePairing(reason.failure.toString(), stalePairing = true)
            // 0.3.43：不再自动退避重开。以前这里按 1s、2s、4s、8s、16s 连着重开五轮，每一轮都是「手机再拒
            // 一次 17」，用户看到的是车机不停自己往上撞、界面上反复闪失败。改为进冷却：后台这一趟不再碰这台
            // 手机（蓝牙连上、界面回前台都不拨），补配对入口留着，等用户自己点「开始连接」或手机上删记录重配。
            // 冷却只在内存里，重开车机 / 重开应用后照旧允许自动连一次。
            // 冷却只对真正的 Peer(17) 生效：NotTrusted（本机压根没这台手机的记录）照旧走退避重开，
            // 那是「还没配上」，不是「被手机拒了」。
            if (reason.failure.isPeerProofRejected) {
                pairingRejectedAt = SystemClock.elapsedRealtime()
                // 0.3.60：连拒次数决定这次退多久，第 1 次只退 1 分钟，别让车主当场补配完还干等着。
                pairingRejectStreak++
                Log.i(
                    TAG,
                    "进 17 冷却 ${pairingRejectCooldownMillis()} 毫秒（第 $pairingRejectStreak 次被拒）：" +
                        "后台不再自动拨这台手机，等用户手动触发回连",
                )
                // 0.3.60：补配对入口按周期重播，覆盖整个冷却期——车主晚拿出手机也还能扫到 0x180F。
                startPairingEntranceReplay()
            } else {
                Log.i(TAG, "本机没有这台手机的信任记录（NotTrusted）：照旧退避重开等它重新配对")
            }
            if (reopenManualAfterFailure(reason.failure.toString())) return
        }
        refreshIdleStatus("上一次连接结束")
        // 0.3.24：状态刷新之后再核对一次——入口打开那次读到的界面状态可能还没更新，这条才是用户真正看到的。
        if (reason is WirelessEndReason.AuthFailed && reason.failure.isStalePairingRejected) {
            // 0.3.49：把「哪一侧的记录对不上」写进日志，车主导出诊断就能直接判断该在哪边删设备重配。
            Log.i(TAG, "配对记录对不上：" + reason.failure + "（Peer(17)=手机拒了本机证明；NotTrusted=本机没有这台手机的记录、手机侧还留着它）→ 改走输码/扫码重配")
            Log.i(TAG, "补配对入口打开后界面提示：${pairingHintFact(staleByReason = true)}")
        }
        // 0.3.54：走热点这条路、手机始终没连上车机端口的，收尾后用直连组重来一次（见 [noteRouteOutcome]）。
        maybeRetryWithDirect(current)
    }

    /** 0.3.43：17 冷却还剩多少毫秒，0 表示没在冷却。0.3.60 起按连拒次数分级取时长。 */
    private fun pairingRejectCooldownLeft(now: Long = SystemClock.elapsedRealtime()): Long {
        val rejectedAt = pairingRejectedAt
        if (rejectedAt == 0L) return 0L
        val left = pairingRejectCooldownMillis() - (now - rejectedAt)
        return if (left > 0L) left else 0L
    }

    /** 0.3.60：这次 17 该退多久——首次 1 分钟，第 2 次起 10 分钟。 */
    private fun pairingRejectCooldownMillis(): Long =
        if (pairingRejectStreak <= 1) PAIRING_REJECT_COOLDOWN_FIRST_MS else PAIRING_REJECT_COOLDOWN_MS

    /**
     * 0.3.43：用户亲自动手了（点「开始连接」/「新增」/ 调试回连），17 冷却当场作废。
     *
     * 冷却只是「别自己往上撞」，不是「不许用户试」：用户点了就该真的拨一次，哪怕这次还是 17——
     * 那也正是他要的证据，日志里有完整诊断行。
     */
    private fun clearPairingReject(why: String) {
        stopPairingEntranceReplay()
        if (pairingRejectedAt == 0L) return
        val streak = pairingRejectStreak
        pairingRejectedAt = 0L
        pairingRejectStreak = 0
        Log.i(TAG, "解除 17 冷却（$why）：恢复自动连接手机（本趟累计被拒 $streak 次，计数归零）")
    }

    /**
     * 0.3.60：17 冷却期内周期重播补配对入口（0x180F 带名广播）。
     *
     * 只做一件事：冷却还在、入口却已经关了（界面不可见超过一分钟、或上一轮被别的动作关掉），就再开一遍。
     * 冷却结束、车机休眠、退出应用、或者正在连接时一律不动——那条路已经在跑，重播只会打断它。
     */
    private fun startPairingEntranceReplay() {
        stopPairingEntranceReplay()
        lePairingReplayTimes = 0
        val task = object : Runnable {
            override fun run() {
                lePairingReplayTask = null
                val left = pairingRejectCooldownLeft()
                if (left <= 0L) {
                    Log.i(TAG, "17 冷却已结束：停止重播补配对入口（这一趟重播 $lePairingReplayTimes 次）")
                    // 0.3.60：冷却到期主动收口再拨一次。手机侧删了车机重配、或系统自愈了，这一次就能直接连上；
                    // 仍被 17 拒则计进下一档（10 分钟），不会再像 0.3.59 那样「冷却完就彻底不动，等人来点」。
                    val last = wirelessPrefs.lastPhone
                    if (!exitedByUser && sleeping == null && last != null && attempt == null && !waitingForUi) {
                        Log.i(TAG, "17 冷却到期：主动收口再拨一次（若仍被拒进第 2 档冷却）")
                        beginReconnect(last, "17 冷却到期收口", preemptWired = true)
                    }
                    return
                }
                if (exitedByUser) {
                    Log.i(TAG, "已退出应用：停止重播补配对入口（这一趟重播 $lePairingReplayTimes 次）")
                    return
                }
                if (sleeping != null) {
                    // 休眠期间不发广播，但任务留着：亮屏/重新上电后冷却还没过就继续重播。
                    Log.i(TAG, "车机休眠：暂停重播补配对入口（冷却还剩 $left 毫秒）")
                    lePairingReplayTask = this
                    handler.postDelayed(this, LE_PAIRING_REPLAY_MS)
                    return
                }
                if (attempt != null || waitingForUi) {
                    Log.i(TAG, "连接正在进行：本次不重播补配对入口（冷却还剩 $left 毫秒）")
                } else if (autoLePairing == null) {
                    lePairingReplayTimes++
                    Log.i(TAG, "17 冷却期重播补配对入口（第 $lePairingReplayTimes 次，冷却还剩 $left 毫秒）")
                    openAutoLePairing("17 冷却第 $lePairingReplayTimes 次重播", stalePairing = true)
                } else {
                    Log.i(TAG, "17 冷却期补配对入口还开着，本次不重播（冷却还剩 $left 毫秒）")
                }
                lePairingReplayTask = this
                handler.postDelayed(this, LE_PAIRING_REPLAY_MS)
            }
        }
        lePairingReplayTask = task
        handler.postDelayed(task, LE_PAIRING_REPLAY_MS)
    }

    /** 0.3.60：停掉补配对入口的重播。 */
    private fun stopPairingEntranceReplay() {
        lePairingReplayTask?.let { handler.removeCallbacks(it) }
        lePairingReplayTask = null
    }

    /**
     * 失败后切回「等扫码/输码」的重开：带最小间隔和次数上限。
     *
     * 连续失败按 1s、2s、4s、8s、16s 退避；到 [MANUAL_REOPEN_LIMIT] 次就不再自己开，界面留着让用户决定
     * （手机端删掉车机记录再来扫）。返回 true 表示已经排上延时任务、这次收尾不用再刷新空闲说明。
     */
    private fun reopenManualAfterFailure(why: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        // 0.3.43：17 冷却期内一次都不重开——重开就是再让手机拒一次，界面只会反复闪失败。
        val cooldownLeft = pairingRejectCooldownLeft(now)
        if (cooldownLeft > 0L) {
            Log.i(TAG, "17 冷却中（还剩 $cooldownLeft 毫秒），不自动重开：$why（等用户点「开始连接」）")
            return false
        }
        if (manualReopenedAt != 0L && now - manualReopenedAt > MANUAL_REOPEN_RESET_MS) manualReopenTimes = 0
        if (manualReopenTimes >= MANUAL_REOPEN_LIMIT) {
            Log.i(TAG, "失败后重开已经连续 ${manualReopenTimes} 次（$why）：不再自动重开，等用户点开始或手机端删记录后重配")
            manualReopenTask?.let { handler.removeCallbacks(it) }
            manualReopenTask = null
            return false
        }
        val holdLeft = lePairingHoldLeft(now)
        val baseGap = MANUAL_REOPEN_MIN_GAP_MS shl manualReopenTimes.coerceAtMost(4)
        // 0.3.23：入口独占期内把重开推到独占期结束之后再试
        val gap = if (holdLeft > 0L) maxOf(baseGap, holdLeft + LE_PAIRING_HOLD_MS) else baseGap
        manualReopenTimes++
        manualReopenedAt = now
        manualReopenTask?.let { handler.removeCallbacks(it) }
        val task = Runnable {
            manualReopenTask = null
            if (attempt != null || waitingForUi) return@Runnable
            // 0.3.23：补配对入口还在独占期就不重开，免得覆盖 0x180F 带名广播
            val holdNow = SystemClock.elapsedRealtime()
            if (lePairingHolding(holdNow)) {
                Log.i(TAG, "补配对入口独占中（还剩 ${lePairingHoldLeft(holdNow)} 毫秒），本次不自动重连")
                return@Runnable
            }
            Log.i(TAG, "失败后 ${gap} 毫秒重开（第 ${manualReopenTimes} 次）：$why")
            begin(Kind.MANUAL)
            if (attempt == null) refreshIdleStatus("上一次连接失败")
        }
        manualReopenTask = task
        handler.postDelayed(task, gap)
        return true
    }

    /**
     * 0.3.22：手机明确拒绝（0x8080 / errorCode=17）后自动开补配对入口。
     *
     * 用户看到的是「连接失败」，不会自己想到去设置页手动点补配对；而车机这边的免码回连已经被手机否掉了，
     * 再自动重试只会一轮轮撞同一个错误码。所以直接开入口：GATT 0x180F 服务 + 带设备名的可连接广播，
     * 手机在 HiCar 里重走扫码/输码就能重新配上。
     *
     * 开不起来（没权限、蓝牙关着）只记日志：本次失败照常上报，等用户手动处理。
     * 每次新建实例——[LePairingSession] 自己 start 过一次之后不能重开，关掉即作废。
     */
    /**
     * 0.3.65：口径穷举期间，被 17 拒掉之后隔 [STS_SWEEP_GAP_MS] 自动换个口径重拨。
     *
     * 为什么必须自动拨：0.3.61 的做法是「拒一次 → 进冷却 → 等车主点开始连接」，现场日志里车主
     * 每点一次才推进一套，一轮 8 套要人守半个小时；而且 17 当场把配对记录作废掉了，下一趟根本
     * 走不到 STS-START 就已经 NotTrusted 收尾。现在记录保住（[StsVariantStore.syncKeepRecord]）、
     * 冷却不进，这一趟就能自己把 8 套走完。
     */
    private fun scheduleStsSweepReconnect(why: String) {
        cancelStsSweepReconnect()
        val task = object : Runnable {
            override fun run() {
                stsSweepTask = null
                if (attempt != null || waitingForUi) return
                if (exitedByUser || sleeping != null) return
                // 0.3.69：被动等待有上限。等不到手机就没有 17，套数推不动，只能靠轮数收口，
                // 否则界面永远停在「等回连」，车主既连不上也拿不到码。
                if (stsSweepPassiveRounds >= STS_SWEEP_PASSIVE_LIMIT) {
                    stsSweepPassiveRounds = 0
                    StsVariantStore.finishSweep(app)
                    Log.i(
                        TAG,
                        "口径穷举被动等了 $STS_SWEEP_PASSIVE_LIMIT 轮手机都没自己连上来：本轮收口，" +
                            "恢复「17 后作废记录」，改为摆出二维码 + 连接码等车主重配",
                    )
                    openAutoLePairing("口径穷举被动等待超限", stalePairing = true)
                    refreshIdleStatus("回连没成：请在手机上删掉这台车机后重新配对")
                    forcePairingCode = true
                    begin(Kind.MANUAL)
                    return
                }
                stsSweepPassiveRounds++
                // 0.3.68：重开前把 0x180F 补配对入口、独占期、排队中的退避重开全清掉。
                // 入口开着时手机在等扫码，跟免码回连抢的是同一台手机，留着只会让它两边都进不去。
                closeAutoLePairing("口径穷举重拨")
                cancelManualReopen()
                Log.i(TAG, "口径穷举：重新开广播，等手机自己连回来（$why）")
                // 0.3.68：这里以前是车机主动拨手机（[beginReconnect] → Kind.RECONNECT），12-23 20:40
                // 现场证明这条路走不通：车机拨过去，手机连上控制通道 1~2 秒就自己关掉
                // （第 4 次、第 9 次都是「主动回连没成（手机关了蓝牙控制通道）」），
                // 认证子通道根本没建起来，STS-START 一次也没发出去，12 套口径永远停在 #3 之后的下一套。
                // 反过来，只要车机开着广播等，手机 1~2 秒内必定自己连上来并走 TRUSTED_RECONNECT
                // （第 7 次、第 10 次现场），STS 变体才有机会被验证。所以穷举改走被动通道。
                begin(Kind.AUTO, bluetoothTrigger = "STS 口径穷举")
            }
        }
        stsSweepTask = task
        handler.postDelayed(task, STS_SWEEP_GAP_MS)
    }

    /** 撤掉待执行的口径穷举重拨（有新的连接开始、或已经跑完时）。 */
    private fun cancelStsSweepReconnect() {
        stsSweepTask?.let { handler.removeCallbacks(it) }
        stsSweepTask = null
    }

    private fun openAutoLePairing(why: String, stalePairing: Boolean = false) {
        if (LePairingNames.active != null) {
            Log.i(TAG, "补配对入口已经开着（$why），不重复开")
            return
        }
        autoLePairing?.close("上一轮自动补配对作废：$why")
        val session = LePairingSession(app)
        autoLePairing = session
        // 0.3.23：补配对入口进入独占期，先把排着的退避重开撤掉，别让它 1 秒后又把 0x180F 盖掉
        lePairingHoldUntil = SystemClock.elapsedRealtime() + LE_PAIRING_HOLD_MS
        cancelManualReopen()
        Log.i(TAG, "自动开补配对入口（0x180F 带名广播），等手机重新扫码/输码：$why")
        // 0.3.24：入口开了不等于用户会去扫。手机上看到的是「连接失败」，能不能看到「去手机上删记录」这句话，
        // 决定这次补配对有没有指望；这里把界面上实际会显示的那条提示落到日志，事后能分清是提示没给还是没照做。
        Log.i(TAG, "补配对入口触发时的界面提示：${pairingHintFact(stalePairing)}")
        session.start()
        val status = session.status.value
        val failure = status.failure
        if (failure != null) {
            Log.w(TAG, "补配对入口没开起来（$failure${status.detail?.let { "：$it" } ?: ""}），等用户手动处理")
        }
    }

    /** 关掉自动开的补配对入口。没开过就什么都不做。 */
    private fun closeAutoLePairing(why: String) {
        val session = autoLePairing ?: return
        autoLePairing = null
        // 0.3.23：入口关了，独占期一并结束，后续失败可以正常退避重开
        lePairingHoldUntil = 0L
        Log.i(TAG, "关掉自动开的补配对入口（$why）")
        session.close(why)
    }

    /** 作废还挂着的「失败后重开」延时任务。 */
    private fun cancelManualReopen() {
        manualReopenTask?.let { handler.removeCallbacks(it) }
        manualReopenTask = null
    }

    /** 0.3.23：补配对入口是否还在独占期内 */
    private fun lePairingHolding(now: Long): Boolean = autoLePairing != null && lePairingHoldUntil > now

    /** 0.3.23：补配对入口独占期还剩多久（毫秒），没有入口时为 0 */
    private fun lePairingHoldLeft(now: Long): Long =
        if (autoLePairing == null) 0L else (lePairingHoldUntil - now).coerceAtLeast(0L)

    /**
     * 0.3.24：界面上那条「请先在手机上删除这台车机，再重新扫码或输码配对」到底展示没展示。
     *
     * 判定跟着 UI 取文案的条件走（见 WirelessTexts 的 wirelessEndText）：只有状态里的结束原因是
     * 「手机拒了车机旧配对记录」时才会显示这句。日志里连当前阶段一起带上，免得事后只知道「已展示」，
     * 却不知道界面停在哪一屏。
     */
    private fun pairingHintFact(staleByReason: Boolean = false): String {
        val ui = mutableState.value
        val notice = ui.notice
        val cause = (notice as? WirelessNotice.Ended)?.cause
        val reason = (cause as? WirelessEndCause.Session)?.reason
        val staleByNotice = (reason as? WirelessEndReason.AuthFailed)?.failure?.isStalePairingRejected == true
        // 入口是在失败收尾里开的，那一刻界面状态可能还没刷成「结束」；本次结束原因同样是判定依据。
        val shown = staleByNotice || staleByReason
        val source = when {
            staleByNotice -> "当前界面状态"
            staleByReason -> "本次结束原因（界面随后刷新）"
            else -> "无"
        }
        return "提示是否展示=${if (shown) "是" else "否"}（判定来源=$source；文案「请先在手机上删除这台车机，" +
            "再重新扫码或输码配对」），阶段=${ui.phase}，当前提示=$notice"
    }

    // ---------------------------------------------------------------- 前台服务

    private fun requestForeground(): Boolean {
        if (wantsForeground) return true
        wantsForeground = true
        return try {
            ContextCompat.startForegroundService(app, Intent(app, WirelessService::class.java))
            true
        } catch (e: RuntimeException) {
            // 例如安卓 12 起应用在后台时不能起前台服务。
            Log.e(TAG, "起不了前台服务", e)
            wantsForeground = false
            false
        }
    }

    private fun releaseForeground() {
        if (!wantsForeground) return
        wantsForeground = false
        notifyHost()
    }

    private fun notifyHost() {
        mainHandler.post { for (listener in hostListeners) listener.onControllerChanged() }
    }

    // ---------------------------------------------------------------- 工具

    private fun apply(signal: WirelessSignal) {
        val before = mutableState.value
        val after = WirelessReducer.reduce(before, signal)
        if (after == before) return
        mutableState.value = after
        // 回控刚就绪：清一次本地触摸状态，就绪前按下的手指不会接着发 MOVE。
        if (after.inputReady && !before.inputReady) mutableTouchResets.update { it + 1 }
        if (after.phase != before.phase || after.step != before.step) {
            Log.i(TAG, "状态 ${before.phase}/${before.step} → ${after.phase}/${after.step}")
            notifyHost()
        }
    }

    private fun post(block: () -> Unit) {
        handler.post {
            block()
            syncHotspotStandby()
        }
    }

    /**
     * 按现在的情况开着或关掉留着的热点。有连接在进行就开着（车机主动回连要等连上手机的蓝牙控制通道）；连接结束
     * （或切到仅有线、有线接手）就关掉。
     *
     * 0.3.46：这里只管热点本身，**不再负责恢复车机 WiFi**——恢复挂在 [maybeFinish]（一次连接收尾的唯一出口）。
     * 挂在这里会因为「热点状态没有变化」被下面那行直接跳过，恢复逻辑一次都跑不到（0.3.44 及以前就是这样：
     * 热点顶掉的车机 WiFi 一直不还回去，原厂 HiCar 连热点都开不起来，只能重启车机）。
     */
    private fun syncHotspotStandby() {
        // 车机主动回连要等车机连上手机的蓝牙控制通道才开：手机不在旁边时不顶掉车机自己的 WiFi。
        // 建直连组的连接不开热点（开热点会停掉车机 WiFi，组就建不起来了）。
        // 用车机自带热点的连接也不开：开本地热点会把车主开的热点挤掉。
        // 0.3.36：热点一律复用车主开着的车机热点，不再自建本地热点，所以这里不再预热。
        val wanted = false
        if (wanted == hotspotStandby) return
        hotspotStandby = wanted
        LocalHotspotOwner.existing()?.coolDown()
    }

    /** 申请把热点开好留着；之前排的「恢复车机 WiFi」复查作废（WiFi 马上又会被热点顶掉）。 */
    private fun warmHotspot() {
        wifiRestore.onHotspotRequested()
        LocalHotspotOwner.get(app).keepWarm { Log.i(TAG, "热点：$it") }
    }

    private companion object {
        /** 同一台手机两次车机主动回连之间至少隔这么久。 */
        const val RECONNECT_COOLDOWN_MS = 60_000L

        /**
         * 0.3.56：[ShellSoftApRebuild] 先探测、没动手就放弃时返回的那句原因里的标记
         * （`start_unsupported_precheck`）。带这个标记说明热点没被停，收尾不用补开。
         */
        const val PRECHECK_FAILURE = "precheck"

        /** 车机主动回连时界面不在前台：带到前台后等这么久再拨（界面一般 1 秒内出来；出不来也照拨）。 */
        const val SURFACE_WAIT_MS = 1_500L

        /**
         * 0.3.54：热点这条路没通、改用直连组重来前等这么久。
         *
         * 收尾要拆热点/广播，立刻重建组容易跟上一轮的拆除撞上；1.2 秒够上一轮收干净，车主也不会觉得卡。
         */
        const val DIRECT_RETRY_DELAY_MS = 1_200L

        /**
         * 0.3.54：巡检间隔（见 [startHotspotWatch]）。2 秒一次够及时，又不至于频繁占调度线程。
         */
        const val HOTSPOT_WATCH_STEP_MS = 2_000L

        /**
         * 0.3.54：走车机自带热点时，连接串发出去多久还没手机连端口，就判这条路不通。
         *
         * 取 30 秒：实车日志里手机进热点后 3~5 秒就该连端口，超过 10 秒基本就是不通；
         * 但车主可能在这期间手忙脚乱（手机上确认、切页面），留够余量再判，免得把慢的当不通。
         */
        const val HOTSPOT_PORT_WAIT_MS = 30_000L

        /**
         * 0.3.54：认证已经跑通、连接串也发了，再等多久没手机连端口就判这条路不通。
         *
         * 认证通过说明手机已经进了热点、控制面也通了，正常 1~2 秒就该连数据端口；
         * 实车 12-17 20:25 那次认证通过后一直没连上，等到 12 秒已经明确是不通。
         */
        const val HOTSPOT_PORT_WAIT_AFTER_AUTH_MS = 12_000L

        /**
         * 0.3.54：等车主在手机上输连接码最多等多久，超了也按「热点这条路没走通」处理。
         *
         * 车主亲手操作要时间，但这次连接不能无限挂着 —— 手机上弹了码却没连上（12-17 第二次连接就是这样），
         * 界面上只剩「等手机连进来」，车主既不知道还要等多久，也不会自己切直连。60 秒够慢的人输完。
         */
        const val HOTSPOT_PIN_WAIT_MS = 60_000L

        const val TAG = "HiCar-Wireless"

        /** 失败后重开「等扫码/输码」的最小间隔：连续失败按 1s、2s、4s、8s、16s 翻倍。 */
        const val MANUAL_REOPEN_MIN_GAP_MS = 1_000L

        /** 失败后自动重开的最多次数：再多就不自己开了，把界面交回用户（手机端得先删掉车机记录再重配）。 */
        const val MANUAL_REOPEN_LIMIT = 5

        /** 距上次失败超过这么久就算另一回事，退避从头算。 */
        const val MANUAL_REOPEN_RESET_MS = 60_000L

        /** 0.3.23：0x180F 补配对入口的独占时长，期间暂停无线自动重连的退避重开 */
        const val LE_PAIRING_HOLD_MS = 60_000L

        /**
         * 0.3.43：手机以 `0x8080 / errorCode=17` 拒过免码回连之后的冷却时长。
         *
         * 冷却期内后台一律不再自动拨这台手机，只留补配对入口和界面上一行说明；用户点「开始连接」/「新增」/
         * 调试回连则当场解除冷却（他明确动手了，就该让他试，哪怕这次还是 17）。
         * 取 10 分钟：手机端「删掉这台车机再重配」通常就是个把分钟的事，短了会在用户操作的中途又自动撞一次 17。
         */
        const val PAIRING_REJECT_COOLDOWN_MS = 10 * 60_000L

        /**
         * 0.3.60：机器首次被 17 拒的冷却时长（分级冷却的第一档）。
         *
         * 一次成功配对之后紧接着被 17 拒，多半是手机侧那份车机记录已经失效（用户在手机上删过车机、
         * 换过账号、清过 HiCar 数据）。这种情形车主当场就会去手机上删记录重配，1 分钟够他操作完，
         * 再让他干等 10 分钟只会以为车机坏了。只有「1 分钟后又撞一次 17」才升级到 10 分钟。
         */
        const val PAIRING_REJECT_COOLDOWN_FIRST_MS = 60_000L

    /**
     * 0.3.65：STS 证明签名口径穷举时，两套口径之间的间隔。
     *
     * 手机侧那条连接刚以 17 收场，它自己的状态机要一两秒才复位；等太久了没用（口径推进不看时间），
     * 等太短又容易在手机还没清干净时被当成重复连接。3 秒实测够用，8 套连起来约半分钟。
     */
    const val STS_SWEEP_GAP_MS = 3_000L

    /**
     * 0.3.69：口径穷举被动重开的上限轮数。
     *
     * 只要 4 轮（约 12 秒）。被动等待期间手机不连上来就收不到 17，[StsVariantStore] 的套数推不动，
     * 再开一万次广播也是同一套口径原地空转；手机若愿意自连，3 秒内就上了。
     * 到点就本轮收口、恢复「17 后作废记录」并摆出二维码 + 连接码，把控制权交回车机主。
     *
     * 0.3.70：这个上限只数「手机没连上来」的空转轮 —— 收到 17 = 套数真推进了，计数在那边清零
     * （见 [scheduleStsSweepReconnect] 的调用处）。否则 4 会先于 12 套到点，穷举永远只试得到头两套。
     */
    const val STS_SWEEP_PASSIVE_LIMIT = 4

        /**
         * 0.3.60：17 冷却期内补配对入口的重播间隔。
         *
         * 取 20 秒：0x180F 带名广播靠蓝牙低功耗广告位发，手机离开界面一分钟就会走掉，
         * 20 秒一次能保证车主随时拿出手机都能扫到，又不至于把广告位占死（同一时刻只留一个实例）。
         */
        const val LE_PAIRING_REPLAY_MS = 20_000L

        /** 连接串发给手机后等这么久再抓网络现场：手机要先关联上热点、再拿地址，抓早了什么都没有。 */
        const val SNAPSHOT_DELAY_MS = 6_000L

        /** 与有线共用同一份配对记录：同一台手机有线、无线配一次就行。 */
        const val TRUST_DIR = "trust"

        /** 声音日志里的连接编号：无线的从 1001 起，和有线的 1、2、3… 分开。 */
        const val AUDIO_ID_BASE = 1000

        /** 广播序列号的取值个数（1 字节）。 */
        const val SEQUENCE_RANGE = 256
        const val WATCH_SLICE_MS = 60_000L
        const val FOREGROUND_FAILED = "前台服务启动失败"
    }
    // 0.3.40：读车机名字的逻辑挪到 [CarName]——车机有两套蓝牙名（适配器名 / 固件出厂名），
    // 只读适配器名会把方案商型号串当成车机名显示给手机，这里不再保留第二份实现。

}

/** 这次不开热点（读不到车机热点）：交一个什么都不做的句柄，满足会议里「要一次热点」的签名，避免空跑。 */
private object NoopHotspotHandle : LocalHotspotHandle {
    override fun start() = Unit

    override fun stop() = Unit
}
