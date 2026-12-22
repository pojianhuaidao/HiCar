package com.pojianhuaidao.hc

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.pojianhuaidao.hc.audio.MicPermission
import com.pojianhuaidao.hc.location.CarLocationFeed
import com.pojianhuaidao.hc.connection.CarHome
import com.pojianhuaidao.hc.connection.ConnectionController
import com.pojianhuaidao.hc.connection.DeviceInfo
import com.pojianhuaidao.hc.connection.Notice
import com.pojianhuaidao.hc.connection.Phase
import com.pojianhuaidao.hc.connection.UsbAutoConnect
import com.pojianhuaidao.hc.platform.log.Log
import com.pojianhuaidao.hc.platform.net.VpnConsent
import com.pojianhuaidao.hc.platform.usb.PhoneUsbMode
import com.pojianhuaidao.hc.platform.usb.UsbDescriber
import com.pojianhuaidao.hc.settings.AppSettings
import com.pojianhuaidao.hc.settings.AudioPreferences
import com.pojianhuaidao.hc.settings.PendingSetting
import com.pojianhuaidao.hc.settings.ReconnectReminder
import com.pojianhuaidao.hc.settings.WirelessPreferences
import com.pojianhuaidao.hc.startup.BootStart
import com.pojianhuaidao.hc.startup.BootStartPolicy
import com.pojianhuaidao.hc.ui.HomeActions
import com.pojianhuaidao.hc.ui.HomeScreen
import com.pojianhuaidao.hc.ui.HiCarTheme
import com.pojianhuaidao.hc.ui.Palette
import com.pojianhuaidao.hc.ui.ProjectionScreen
import com.pojianhuaidao.hc.ui.ReconnectReminderDialog
import com.pojianhuaidao.hc.ui.SettingsScreen
import com.pojianhuaidao.hc.ui.WirelessActions
import com.pojianhuaidao.hc.ui.pendingSettingsSnapshot
import com.pojianhuaidao.hc.ui.systemNightMode
import com.pojianhuaidao.hc.wifi.AdbSwitchResult
import com.pojianhuaidao.hc.wireless.SleepSignals
import com.pojianhuaidao.hc.wireless.WirelessController
import com.pojianhuaidao.hc.wireless.WirelessPhase
import com.pojianhuaidao.hc.wireless.WirelessStartFlow
import kotlin.system.exitProcess
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 唯一的界面：首页、设置、全屏投屏页。连接本身在 [ConnectionController] 和前台服务里，界面关掉不影响。
 *
 * 插线拉起：设置「插线时不再弹窗」打开后（见 UsbAutoConnect），清单里给华为、荣耀手机声明的 USB 设备过滤器才生效，
 * 插线时系统会问用不用本应用打开，勾了「默认」以后就直接拉起来（经 [onNewIntent] 或 [onCreate]）。
 * 会话中途手机重新枚举也会再拉一次，由调度按状态忽略。
 *
 * 开机自动打开：设置打开后，开机广播接收器打开本界面（见 [BootStart]），这里当作点了「开始」，进入等插线；
 * 要做无线自动回连、插线又能自己把有线带起来时不进入，让无线先等（见 BootStartPolicy.waitForCable）。
 * 「开机静默连接」开着时开机不打开本界面，等待在后台开始；手机连上时用 SHOW_PROJECTION 把本界面带到前台，
 * 这时不开始任何连接，投屏页、连接码由下面按连接状态自己切过去。
 *
 * 开始之前要的授权按顺序拿：通知权限（安卓 13 起，只问一次，拒绝了也照常连接）→ 录音权限（开着车机麦克风时，
 * 只自动问一次，拒绝了照常连接、不声明麦克风）→ VPN 授权（有线连接必需）。
 *
 * 首页只有一张「连接手机」卡片（[HomeScreen]）：点「开始连接」走无线扫码，插线走有线；无线开始前的运行时权限由
 * [WirelessStartFlow] 申请。两种连接同时只能有一种。插线优先：真插上了华为 / 荣耀手机（界面开着时的设备接入、或回到前台时
 * 手机插着，都要闸门开着——手机切换模式的重新枚举不算）就开始有线，无线还在等手机（扫码、等回连、车机在拨）时让出；
 * 手机已经连上无线时不管插线（多半是在充电）。用户在手机插着时点了「停止」，这次插入不再自动开始。
 * 界面回到前台时还看看要不要自动连接无线（[WirelessController.onAppForeground]）。
 */
class MainActivity : ComponentActivity() {

    /**
     * 开始有线的来由。START：点了按钮；BOOT：开机等插线；USB_ATTACHED：系统按「设备接入」拉起（闸门关着的重新枚举也会来）；
     * PLUGGED：确认真插上了手机（界面开着时的设备接入、或回到前台时手机插着），插线优先。
     */
    private enum class StartKind { START, USB_ATTACHED, BOOT, PLUGGED }

    private lateinit var settings: AppSettings

    /** 无线偏好（「关闭有线」等）。界面启动、回到前台、插线广播几处都要看它，建一次复用。 */
    private val wirelessPrefs by lazy { WirelessPreferences(this) }

    /** 启动默认进扫码：自动开始无线扫码只做一次，用户点了停止不再自动重开。 */
    private var defaultScanStarted = false

    private var pendingStart: StartKind? = null

    /** 已经在退出：返回键、按钮连点两次也只退一次。 */
    private var exiting = false

    private val controller: ConnectionController get() = (application as HiCarApp).connection
    private val wireless: WirelessController get() = (application as HiCarApp).wireless

    /** 无线连接开始前申请权限；结果回调要在 onCreate 之前注册，所以在构造时创建。 */
    private val wirelessStart = WirelessStartFlow(this) { wireless }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { askNextPermission() }

    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                Log.i(TAG, "用户没有给录音权限：这次不声明车机麦克风")
                Toast.makeText(this, R.string.mic_permission_denied, Toast.LENGTH_LONG).show()
            }
            askNextPermission()
        }

    /** 车机 GPS 采集要定位权限；结果回来按设置决定开不开。 */
    private val locationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            Log.i(TAG, if (granted) "定位权限已授予：开始采集车机 GPS" else "用户没有给定位权限：车机 GPS 采集不可用")
            if (granted && settings.carLocationEnabled) CarLocationFeed.start(this)
        }

    private val vpnConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val kind = pendingStart
        pendingStart = null
        if (kind == null) return@registerForActivityResult
        if (result.resultCode == RESULT_OK && VpnConsent.isGranted(this)) {
            dispatch(kind)
        } else {
            Log.i(TAG, "用户没有同意 VPN 授权")
            controller.reportBlocked(Notice.VpnConsentRequired)
        }
    }

    override fun onResume() {
        super.onResume()
        CarHome.attach(this)
        // 记下底部导航栏的实际高度（不管此刻显不显示），「全屏显示」关时按它让出画面、算声明尺寸。
        window.decorView.post {
            val insets = androidx.core.view.ViewCompat.getRootWindowInsets(window.decorView) ?: return@post
            val bar = insets.getInsetsIgnoringVisibility(androidx.core.view.WindowInsetsCompat.Type.navigationBars()).bottom
            if (bar > 0) com.pojianhuaidao.hc.connection.DisplayArea.measuredNavigationBarHeight = bar
        }
    }

    override fun onPause() {
        CarHome.detach(this)
        super.onPause()
    }

    /**
     * 从最近任务里划掉本应用（系统直接 finish）也按退出办：同样按原配置把车机热点重新打开。
     * [exitApp] 自己会置 [exiting]，它触发的销毁不会再走一遍。
     */
    override fun onDestroy() {
        if (isFinishing && !exiting) exitApp()
        super.onDestroy()
    }

    /**
     * 界面没处理的方向盘、媒体键交给 [com.pojianhuaidao.hc.input.MediaKeys]：有能发键的连接时转给手机并吃掉，
     * 系统就不再把它派给别的媒体应用；没有连接时照常交给系统。
     */
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean =
        com.pojianhuaidao.hc.input.MediaKeys.onWindowKey(event) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: android.view.KeyEvent): Boolean =
        com.pojianhuaidao.hc.input.MediaKeys.onWindowKey(event) || super.onKeyUp(keyCode, event)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = AppSettings(this)
        // 主题「自动」按车机当前的白天 / 黑夜取色。
        Palette.dark = settings.darkTheme(systemNightMode(this))
        // 「插线时不再弹窗」写死打开：插线就连、不再弹框（连接方式设置项已移除，见 UsbAutoConnect）。
        forceUsbAutoConnect()
        val identity = IdentityLoader.load(this)
        val actions = HomeActions(
            onStart = { requestStart(StartKind.START) },
            onStop = { controller.stop() },
            onRetryNow = { controller.retryNow() },
            onGrantVpn = { requestStart(StartKind.START) },
            onResetTrustStore = { controller.resetTrustStoreAndStart() },
            phonePlugged = { controller.phonePlugged() },
        )
        setContent {
            HiCarTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = Palette.Background) {
                    AppRoot(controller, settings, identity, actions, wireless, wirelessStart, onExit = ::exitApp)
                }
            }
        }
        requestCarLocationIfNeeded()
        if (savedInstanceState == null) handleLaunch(intent)
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(this, usbAttached, IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED), ContextCompat.RECEIVER_NOT_EXPORTED)
        if (wirelessPrefs.wiredOff) {
            // 「关闭有线」：不检测插线、不自动开有线，只用无线。
            Log.i(TAG, "关闭有线：不检测插线")
        } else {
            // 回到前台时手机插着：当作刚插上。还没同意过 VPN 授权时不自动弹授权框（拒绝后回到前台会一直弹），等用户点首页的按钮。
            controller.startIfPlugged { if (VpnConsent.isGranted(this)) requestStart(StartKind.PLUGGED) }
        }
        wireless.onAppForeground()
        startDefaultScan()
    }

    /**
     * 启动默认直接进扫码连接界面：没插线（或关了有线）时自动开始无线扫码，界面一开就是二维码和配对码。
     * 手机插着时交给有线，不重复开无线。只做一次，用户点了停止不再自动重开。
     */
    private fun startDefaultScan() {
        if (defaultScanStarted) return
        // 车机这会儿不在用（熄火断电 / 灭屏）就别开广播：进程被系统拉起来、车主已经走了，广播会一直向手机发邀请。
        // 不置位 defaultScanStarted，等下次亮屏/回到前台再看一眼，正常上车照旧自动扫码。
        val carState = SleepSignals.current(this, wirelessPrefs.powerSignalUsable)
        if (carState.asleep) {
            Log.i(TAG, "启动：${carState.detail}，车机不在用，不自动扫码（要连请点「开始连接」）")
            return
        }
        defaultScanStarted = true
        if (controller.state.value.phase != Phase.IDLE || wireless.state.value.phase != WirelessPhase.IDLE) return
        if (!wirelessPrefs.wiredOff && controller.phonePlugged()) {
            Log.i(TAG, "启动：手机插着，走有线通道，不自动扫码")
            return
        }
        // 0.3.55：启动不再自动开广播。0.3.54 及以前这里直接 wirelessStart.start(byUser = false)，
        // 界面一打开就向手机发邀请（12-18 日志：用户还在首页、什么都没点，广播就已经 ADVERTISING，
        // 手机上直接跳出 HiCar 连接提示）。现在只把二维码/等待界面摆好，等用户点「开始连接」才广播。
        Log.i(TAG, "启动：不自动广播，等用户点「开始连接」（0.3.55 起启动不再自动扫码，避免没点就收到广播）")
    }

    /** 「插线时不再弹窗」强制定为开（连接方式设置项已移除，内部功能写死）。已经开着就不重复写组件状态。 */
    private fun forceUsbAutoConnect() {
        if (UsbAutoConnect.isEnabled(this)) return
        Log.i(TAG, "连接方式写死：强制打开「插线时不再弹窗」")
        UsbAutoConnect.setEnabled(this, true)
    }

    override fun onStop() {
        unregisterReceiver(usbAttached)
        super.onStop()
    }

    /**
     * 界面开着时插上华为 / 荣耀手机：确认是真插线（不是手机切换模式的重新枚举）就开始有线（「插线时不再弹窗」关着时
     * 系统不拉起本应用，靠这里）。
     */
    private val usbAttached = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // 「关闭有线」：插线完全不理会，只用无线。
            if (wirelessPrefs.wiredOff) return
            @Suppress("DEPRECATION")
            val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE) ?: return
            if (UsbDescriber.phoneMode(device) == PhoneUsbMode.NOT_A_PHONE) return
            controller.checkPlug { real ->
                if (real) {
                    Log.i(TAG, "界面开着时插上了手机（${UsbDescriber.summary(device)}）")
                    requestStart(StartKind.PLUGGED)
                } else {
                    Log.i(TAG, "设备接入（${UsbDescriber.summary(device)}）：在连接中或手机没拔够时间，多半是切换模式，不算插线")
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunch(intent)
    }

    private fun handleLaunch(intent: Intent?) {
        if (BootStart.isBootLaunch(intent)) {
            if (wirelessPrefs.wiredOff) {
                Log.i(TAG, "开机自动打开：关闭有线，不等插线，直接进无线扫码")
            } else if (BootStart.waitForCable(this)) {
                Log.i(TAG, "开机自动打开：开始等插线")
                requestStart(StartKind.BOOT)
            } else {
                Log.i(TAG, "开机自动打开：不等插线（插线时由系统拉起本应用再开始有线），无线自动连手机")
            }
        } else if (intent?.action == BootStartPolicy.ACTION_SHOW_PROJECTION) {
            Log.i(TAG, "开机静默连接：手机连上了，界面带到前台")
        } else {
            handleUsbAttach(intent)
        }
    }

    private fun handleUsbAttach(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        // 「关闭有线」：插线拉起也只走无线。
        if (wirelessPrefs.wiredOff) {
            Log.i(TAG, "关闭有线：忽略插线拉起")
            return
        }
        // 任务最初是插线拉起的话，从「最近任务」重开时系统会把那次的 Intent 再给一遍，那不是插线。
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        // 被「设备接入」拉起，说明用户在系统框里同意过用本应用打开手机：之后有线会话先等系统自动授权。
        settings.usbAttachAccepted = true
        Log.i(TAG, "插线拉起")
        // 真插线（闸门开着）按插线优先办；重新枚举照旧交给调度忽略。
        controller.checkPlug { real -> requestStart(if (real) StartKind.PLUGGED else StartKind.USB_ATTACHED) }
    }

    private fun requestStart(kind: StartKind) {
        if (kind == StartKind.PLUGGED) {
            // 插线优先，但手机已经连着无线（正在连、投屏中）时不管插线：多半是在充电。
            if (wireless.phoneOnWireless) {
                Log.i(TAG, "手机已经连着无线，插线不开始有线")
                return
            }
        } else if (wireless.blocksWired) {
            // 两种连接同时只能有一种：用户点开始时给出原因。
            Log.i(TAG, "无线连接正在进行，不开始有线连接（$kind）")
            if (kind == StartKind.START) controller.reportBlocked(Notice.StartFailed(getString(R.string.wireless_notice_wireless_active)))
            return
        }
        pendingStart = kind
        askNextPermission()
    }

    /** 开始前的运行时权限按顺序问，每样只自动问一次；问完（同意与否）接着 [continueStart]。 */
    /** 车机 GPS 采集默认开：没定位权限就先申请，已授权就直接开。 */
    private fun requestCarLocationIfNeeded() {
        if (!settings.carLocationEnabled) {
            Log.i(TAG, "车机 GPS 采集已在设置里关掉")
            return
        }
        if (!CarLocationFeed.hasPermission(this)) {
            locationPermission.launch(Manifest.permission.ACCESS_FINE_LOCATION)
            return
        }
        CarLocationFeed.start(this)
    }

    private fun askNextPermission() {
        if (pendingStart == null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !settings.notificationPermissionAsked &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            settings.notificationPermissionAsked = true
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        val audio = AudioPreferences(this)
        if (audio.micEnabled && !audio.micPermissionAsked && !MicPermission.granted(this)) {
            audio.micPermissionAsked = true
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        continueStart()
    }

    private fun continueStart() {
        val kind = pendingStart ?: return
        when (val consent = VpnConsent.check(this)) {
            VpnConsent.Status.Granted -> {
                pendingStart = null
                dispatch(kind)
            }
            is VpnConsent.Status.NeedsUserConsent -> try {
                vpnConsent.launch(consent.intent)
            } catch (e: ActivityNotFoundException) {
                pendingStart = null
                controller.reportBlocked(Notice.VpnUnavailable(getString(R.string.vpn_dialog_missing)))
            }
            is VpnConsent.Status.Unavailable -> {
                pendingStart = null
                controller.reportBlocked(Notice.VpnUnavailable(consent.reason))
            }
        }
    }

    private fun dispatch(kind: StartKind) {
        // 无线还在等手机的话先让出：真插线时扫码等待、车机在拨也让；点开始、开机等插线时只让自动进入的等回连。
        wireless.yieldToWired(plugged = kind == StartKind.PLUGGED)
        when (kind) {
            StartKind.START, StartKind.BOOT -> controller.start()
            StartKind.USB_ATTACHED, StartKind.PLUGGED -> controller.onUsbAttached()
        }
    }

    /**
     * 退出应用（首页按返回键）：停掉正在进行的连接，按设置页「启动」组里的「退出时重新打开车机热点」决定要不要把车机热点
     * 按车机里存的配置重新打开，然后结束本进程。这一项默认关，关着时只停连接、直接退出，不碰热点。
     *
     * 重开热点只经车机本机的网络 ADB 调系统的 `startTethering`（见 [AppExit]）：用系统里存着的名称、密码、频段，
     * 不读、不打印、也不改热点名称和密码，也不申请 ADB 授权（不弹「允许调试吗」）。ADB 没开、没授权时只记日志，
     * 照样退出，不挡车主下车。
     */
    private fun exitApp() {
        if (exiting) return
        exiting = true
        val reopenHotspot = wirelessPrefs.carHotspotRebuild
        Log.i(
            TAG,
            "退出应用：停连接，" +
                (if (reopenHotspot) "按原配置重开车机热点" else "不重开车机热点（开关关着）") +
                "，然后结束进程",
        )
        Toast.makeText(
            this,
            if (reopenHotspot) R.string.app_exit_restart_hotspot else R.string.app_exit_plain,
            Toast.LENGTH_SHORT,
        ).show()
        // 先让无线那边完整收手（停广播、注销蓝牙入口与休眠监听、停定时重试、记下「用户退出了」），
        // 再让连接收尾（拆直连组、断有线），最后开热点：直连组和热点抢同一块 WiFi。
        // 宏普达这类车机熄火不是关机：不把广播真停掉，锁车以后手机还会收到「要连 HiCar」。
        // 等无线那边真的收完手（有上限，收不完也照样退出，不挡车主下车）。
        val stopped = CountDownLatch(1)
        wireless.shutdown { stopped.countDown() }
        try {
            stopped.await(EXIT_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            Log.w(TAG, "退出应用：等无线收手被中断，直接继续")
        }
        controller.stop()
        Thread({
            if (reopenHotspot) {
                val result = AppExit.reopenCarHotspot(this)
                Log.i(TAG, "退出应用：${AppExit.describe(result)}")
                if (result != AdbSwitchResult.DONE && result != AdbSwitchResult.ALREADY_ON) {
                    Log.i(TAG, "退出应用：车机里存的热点配置没有改动")
                }
            }
            runOnUiThread {
                finishAndRemoveTask()
                Process.killProcess(Process.myPid())
                exitProcess(0)
            }
        }, "app-exit").start()
    }

    private companion object {
        const val TAG = "HiCar-App"

        /** 退出时最多等无线收手这么久：等不到也照样退，不挡车主下车。 */
        const val EXIT_WAIT_MS = 1_500L
    }
}

private enum class Screen { HOME, SETTINGS, PROJECTION }

@Composable
private fun AppRoot(
    controller: ConnectionController,
    settings: AppSettings,
    identity: IdentityLoader.Result,
    actions: HomeActions,
    wireless: WirelessController,
    wirelessStart: WirelessStartFlow,
    onExit: () -> Unit,
) {
    val state by controller.state.collectAsState()
    val decoder by controller.decoder.collectAsState()
    val touchResets by controller.touchResets.collectAsState()
    val wState by wireless.state.collectAsState()
    val wDecoder by wireless.decoder.collectAsState()
    val wTouchResets by wireless.touchResets.collectAsState()
    val wirelessProjecting = wState.phase == WirelessPhase.PROJECTING
    var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
    // 投屏页显示的是哪种连接的画面。
    var projectionWireless by rememberSaveable { mutableStateOf(false) }
    // 已经自动切到投屏页的那次连接：用户按返回回到首页后，同一次连接不再强拉回去。
    var autoShownAttempt by remember { mutableIntStateOf(0) }
    var autoShownWireless by remember { mutableIntStateOf(0) }
    val context = LocalContext.current
    // 首页右侧的「关闭有线」：值存在无线偏好里，关闭后不再检测有线、只用无线。
    val homePrefs = remember(context) { WirelessPreferences(context) }
    var wiredOff by remember { mutableStateOf(homePrefs.wiredOff) }
    // 进设置页时「下次连接才生效」各项的值；回首页时对比，正在进行的连接用不上的改动弹框提醒。
    var settingsOnEntry by remember { mutableStateOf<Map<PendingSetting, String>?>(null) }
    var reconnectReminder by remember { mutableStateOf<List<PendingSetting>>(emptyList()) }
    var reminderWhileProjecting by remember { mutableStateOf(false) }
    val openSettings = {
        settingsOnEntry = pendingSettingsSnapshot(context, settings)
        screen = Screen.SETTINGS
    }

    LaunchedEffect(state.phase, state.attempt, wState.phase, wState.attempt) {
        when {
            wirelessProjecting && autoShownWireless != wState.attempt -> {
                autoShownWireless = wState.attempt
                projectionWireless = true
                screen = Screen.PROJECTION
            }
            state.phase == Phase.PROJECTING && autoShownAttempt != state.attempt -> {
                autoShownAttempt = state.attempt
                projectionWireless = false
                screen = Screen.PROJECTION
            }
            // 投屏结束回首页（首页两栏各自写着结束原因）。
            screen == Screen.PROJECTION && projectionWireless && !wirelessProjecting -> screen = Screen.HOME
            screen == Screen.PROJECTION && !projectionWireless && state.phase != Phase.PROJECTING -> screen = Screen.HOME
            // 要输连接码时回首页，免得用户停在设置页看不到。
            state.phase == Phase.PAIRING && screen == Screen.SETTINGS -> screen = Screen.HOME
        }
    }
    // 设置可能改了：空闲时照回到前台一样看要不要自动连接；正在进行的连接（含还在等手机的）不重开，改动要重新连接才生效，提醒一下。
    val closeSettings = {
        val before = settingsOnEntry
        settingsOnEntry = null
        if (before != null) {
            reconnectReminder = ReconnectReminder.changed(
                before,
                pendingSettingsSnapshot(context, settings),
                wiredActive = ReconnectReminder.wiredUsesOldSettings(state.phase),
                wirelessActive = ReconnectReminder.wirelessUsesOldSettings(wState.phase),
            )
            reminderWhileProjecting = state.phase == Phase.PROJECTING || wirelessProjecting
        }
        wireless.onSettingsClosed()
        screen = Screen.HOME
    }
    // 返回键：设置页、投屏页都回上一级；投屏时连接保持，可以再回到投屏画面。
    BackHandler(enabled = screen != Screen.HOME) {
        when (screen) {
            Screen.SETTINGS -> closeSettings()
            else -> screen = Screen.HOME
        }
    }
    // 首页按返回键就是退出：停连接、按原配置重开车机热点，然后结束进程（见 [MainActivity.exitApp]）。
    BackHandler(enabled = screen == Screen.HOME) { onExit() }

    when (screen) {
        Screen.HOME -> HomeScreen(
            wired = state,
            wireless = wState,
            identity = identity,
            actions = actions,
            wirelessActions = WirelessActions(
                onStart = wirelessStart::start,
                onStop = wireless::stop,
                onShowProjection = {
                    if (wirelessProjecting) {
                        projectionWireless = true
                        screen = Screen.PROJECTION
                    }
                },
                onOpenSettings = openSettings,
                onOpenAppSettings = wirelessStart::openAppSettings,
                onEnableBluetooth = wirelessStart::requestEnableBluetooth,
                onResetTrustStore = wireless::resetTrustStoreAndStart,
            ),
            onShowProjection = {
                if (state.phase == Phase.PROJECTING) {
                    projectionWireless = false
                    screen = Screen.PROJECTION
                }
            },
            onOpenSettings = openSettings,
            onExit = onExit,
            wiredOff = wiredOff,
            onWiredOffChange = { off ->
                homePrefs.wiredOff = off
                wiredOff = off
                if (off) {
                    // 关闭有线：有线会话停掉，立刻回到无线扫码（没在扫码就开一次）。
                    Log.i("HiCar-App", "关闭有线：停有线，只用无线")
                    controller.stop()
                    if (wireless.state.value.phase == WirelessPhase.IDLE) wirelessStart.start()
                } else {
                    // 重新打开有线：手机正插着、手机也没连着无线时，和用户点「连接」一样开始连。
                    Log.i("HiCar-App", "重新检测有线")
                    if (controller.state.value.phase == Phase.IDLE && !wireless.phoneOnWireless && actions.phonePlugged()) {
                        actions.onStart()
                    }
                }
            },
        )
        Screen.SETTINGS -> {
            val screenSpec = remember { com.pojianhuaidao.hc.connection.DisplayArea.screenFor(context, settings.fullScreen) }
            val systemBluetooth = remember { DeviceInfo.localBluetoothAddress(context) }
            // 「已配对手机」：记着的手机台数一变（配对成功多一台、删掉一台）就重读一次，列表跟着刷新。
            // 0.3.59：删掉一台「待重配」的手机时台数（trustedPeerCount）不变，光靠台数列表不动，所以再挂一个
            // 删除成功后自增的修订号，删谁都立刻重读。
            var deviceRevision by remember { mutableStateOf(0) }
            val deviceCount = wState.rememberedPeers
            val devices = remember(deviceCount, deviceRevision) { wireless.connectedDevices() }
            SettingsScreen(
                settings = settings,
                screen = screenSpec,
                systemBluetoothAddress = systemBluetooth,
                devices = devices,
                onAddDevice = {
                    // 去首页，首页强制显示二维码和连接码（MANUAL_ADD）；配对完成后首页自己回到只显二维码。
                    wireless.requestManualAdd()
                    closeSettings()
                },
                onForgetDevice = { device ->
                    wireless.forgetDevice(device.authId) { removed -> if (removed) deviceRevision++ }
                },
                onBack = closeSettings,
            )
        }
        Screen.PROJECTION -> if (projectionWireless) {
            ProjectionScreen(wState.projection, wDecoder, wTouchResets, onInput = wireless::sendInput)
        } else {
            ProjectionScreen(state, decoder, touchResets, onInput = controller::sendInput)
        }
    }
    if (reconnectReminder.isNotEmpty() && screen == Screen.HOME) {
        ReconnectReminderDialog(reconnectReminder, reminderWhileProjecting) { reconnectReminder = emptyList() }
    }
}
