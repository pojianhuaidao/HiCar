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
import com.pojianhuaidao.hc.connection.Notice
import com.pojianhuaidao.hc.connection.Phase
import com.pojianhuaidao.hc.connection.UsbAutoConnect
import com.pojianhuaidao.hc.platform.log.Log
import com.pojianhuaidao.hc.platform.net.VpnConsent
import com.pojianhuaidao.hc.platform.usb.PhoneUsbMode
import com.pojianhuaidao.hc.platform.usb.UsbDescriber
import com.pojianhuaidao.hc.settings.AppSettings
import com.pojianhuaidao.hc.settings.AudioPreferences
import com.pojianhuaidao.hc.startup.BootStart
import com.pojianhuaidao.hc.startup.BootStartPolicy
import com.pojianhuaidao.hc.ui.HomeActions
import com.pojianhuaidao.hc.ui.HomeScreen
import com.pojianhuaidao.hc.ui.HiCarTheme
import com.pojianhuaidao.hc.ui.Palette
import com.pojianhuaidao.hc.ui.ProjectionScreen
import com.pojianhuaidao.hc.ui.SettingsScreen
import com.pojianhuaidao.hc.ui.systemNightMode
import kotlin.system.exitProcess

/**
 * 唯一的界面：首页、设置、全屏投屏页。连接本身在 [ConnectionController] 和前台服务里，界面关掉不影响。
 *
 * 0.4.0：只做 USB 有线（无线扫码、蓝牙回连、车机热点那一套已全部删除）。
 *
 * 插线拉起：设置「插线时不再弹窗」打开后（见 UsbAutoConnect），清单里给华为、荣耀手机声明的 USB 设备过滤器才生效，
 * 插线时系统会问用不用本应用打开，勾了「默认」以后就直接拉起来（经 [onNewIntent] 或 [onCreate]）。
 * 会话中途手机重新枚举也会再拉一次，由调度按状态忽略。
 *
 * 开机自动打开：设置打开后，开机广播接收器打开本界面（见 [BootStart]），这里当作点了「开始」，进入等插线。
 * 「开机静默连接」开着时开机不打开本界面，等待在后台开始；手机连上时用 SHOW_PROJECTION 把本界面带到前台，
 * 这时不开始任何连接，投屏页由下面按连接状态自己切过去。
 *
 * 开始之前要的授权按顺序拿：通知权限（安卓 13 起，只问一次，拒绝了也照常连接）→ 录音权限（开着车机麦克风时，
 * 只自动问一次，拒绝了照常连接、不声明麦克风）→ VPN 授权（有线连接必需）。
 *
 * 首页只有一张「连接手机」卡片（[HomeScreen]）：插着数据线点「开始连接」或由系统插线拉起都走有线。
 */
class MainActivity : ComponentActivity() {

    /**
     * 开始有线的来由。START：点了按钮；BOOT：开机等插线；USB_ATTACHED：系统按「设备接入」拉起（闸门关着的重新枚举也会来）；
     * PLUGGED：确认真插上了手机（界面开着时的设备接入、或回到前台时手机插着），插线优先。
     */
    private enum class StartKind { START, USB_ATTACHED, BOOT, PLUGGED }

    private lateinit var settings: AppSettings

    private var pendingStart: StartKind? = null

    /** 已经在退出：返回键、按钮连点两次也只退一次。 */
    private var exiting = false

    private val controller: ConnectionController get() = (application as HiCarApp).connection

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
     * 从最近任务里划掉本应用（系统直接 finish）也按退出办：停连接、结束进程。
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
                    AppRoot(controller, settings, identity, actions, onExit = ::exitApp)
                }
            }
        }
        requestCarLocationIfNeeded()
        if (savedInstanceState == null) handleLaunch(intent)
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(this, usbAttached, IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED), ContextCompat.RECEIVER_NOT_EXPORTED)
        // 回到前台时手机插着：当作刚插上。还没同意过 VPN 授权时不自动弹授权框（拒绝后回到前台会一直弹），等用户点首页的按钮。
        controller.startIfPlugged { if (VpnConsent.isGranted(this)) requestStart(StartKind.PLUGGED) }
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
            if (BootStart.waitForCable(this)) {
                Log.i(TAG, "开机自动打开：开始等插线")
                requestStart(StartKind.BOOT)
            } else {
                Log.i(TAG, "开机自动打开：不等插线（插线时由系统拉起本应用再开始有线）")
            }
        } else if (intent?.action == BootStartPolicy.ACTION_SHOW_PROJECTION) {
            Log.i(TAG, "开机静默连接：手机连上了，界面带到前台")
        } else {
            handleUsbAttach(intent)
        }
    }

    private fun handleUsbAttach(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        // 任务最初是插线拉起的话，从「最近任务」重开时系统会把那次的 Intent 再给一遍，那不是插线。
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        // 被「设备接入」拉起，说明用户在系统框里同意过用本应用打开手机：之后有线会话先等系统自动授权。
        settings.usbAttachAccepted = true
        Log.i(TAG, "插线拉起")
        // 真插线（闸门开着）按插线优先办；重新枚举照旧交给调度忽略。
        controller.checkPlug { real -> requestStart(if (real) StartKind.PLUGGED else StartKind.USB_ATTACHED) }
    }

    private fun requestStart(kind: StartKind) {
        // 0.4.0：只有有线，插线优先、点开始和开机等插线都走同一条路。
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
        when (kind) {
            StartKind.START, StartKind.BOOT -> controller.start()
            StartKind.USB_ATTACHED, StartKind.PLUGGED -> controller.onUsbAttached()
        }
    }

    /**
     * 退出应用（首页按返回键）：停掉正在进行的连接，然后结束本进程。
     * 0.4.0：只做 USB 有线，无线收手与「退出时重开车机热点」已删除，不再碰车机的 WiFi / 热点。
     */
    private fun exitApp() {
        if (exiting) return
        exiting = true
        Log.i(TAG, "退出应用：停连接，然后结束进程")
        Toast.makeText(this, R.string.app_exit_plain, Toast.LENGTH_SHORT).show()
        controller.stop()
        Thread({
            runOnUiThread {
                finishAndRemoveTask()
                Process.killProcess(Process.myPid())
                exitProcess(0)
            }
        }, "app-exit").start()
    }

    private companion object {
        const val TAG = "HiCar-App"
    }
}

private enum class Screen { HOME, SETTINGS, PROJECTION }

@Composable
private fun AppRoot(
    controller: ConnectionController,
    settings: AppSettings,
    identity: IdentityLoader.Result,
    actions: HomeActions,
    onExit: () -> Unit,
) {
    val state by controller.state.collectAsState()
    val decoder by controller.decoder.collectAsState()
    val touchResets by controller.touchResets.collectAsState()
    var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
    // 已经自动切到投屏页的那次连接：用户按返回回到首页后，同一次连接不再强拉回去。
    var autoShownAttempt by remember { mutableIntStateOf(0) }
    val context = LocalContext.current
    val openSettings = { screen = Screen.SETTINGS }

    LaunchedEffect(state.phase, state.attempt) {
        when {
            state.phase == Phase.PROJECTING && autoShownAttempt != state.attempt -> {
                autoShownAttempt = state.attempt
                screen = Screen.PROJECTION
            }
            // 投屏结束回首页。
            screen == Screen.PROJECTION && state.phase != Phase.PROJECTING -> screen = Screen.HOME
            // 要输连接码时回首页，免得用户停在设置页看不到。
            state.phase == Phase.PAIRING && screen == Screen.SETTINGS -> screen = Screen.HOME
        }
    }
    // 返回键：设置页回上一级；投屏时连接保持，可以再回到投屏画面。
    BackHandler(enabled = screen != Screen.HOME) { screen = Screen.HOME }
    // 首页按返回键就是退出：停连接、结束进程（见 [MainActivity.exitApp]）。
    BackHandler(enabled = screen == Screen.HOME) { onExit() }

    when (screen) {
        Screen.HOME -> HomeScreen(
            wired = state,
            identity = identity,
            actions = actions,
            onShowProjection = { if (state.phase == Phase.PROJECTING) screen = Screen.PROJECTION },
            onOpenSettings = openSettings,
            onExit = onExit,
        )
        Screen.SETTINGS -> {
            val screenSpec = remember { com.pojianhuaidao.hc.connection.DisplayArea.screenFor(context, settings.fullScreen) }
            SettingsScreen(
                settings = settings,
                screen = screenSpec,
                onBack = { screen = Screen.HOME },
            )
        }
        Screen.PROJECTION -> ProjectionScreen(state, decoder, touchResets, onInput = controller::sendInput)
    }
}
