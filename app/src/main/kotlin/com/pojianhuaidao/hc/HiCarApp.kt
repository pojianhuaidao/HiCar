package com.pojianhuaidao.hc

import android.app.Application
import com.pojianhuaidao.hc.connection.ConnectionController
import com.pojianhuaidao.hc.connection.Phase
import com.pojianhuaidao.hc.core.auth.AuthDiagnostics
import com.pojianhuaidao.hc.core.auth.AuthCompatFlags
import com.pojianhuaidao.hc.diagnostics.LogRecorder
import com.pojianhuaidao.hc.location.CarLocationFeed
import com.pojianhuaidao.hc.platform.log.Log
import com.pojianhuaidao.hc.platform.wifi.ShellHotspotHolder
import com.pojianhuaidao.hc.settings.AppSettings
import com.pojianhuaidao.hc.settings.CarHotspotAutoReader
import com.pojianhuaidao.hc.settings.WirelessPreferences
import com.pojianhuaidao.hc.startup.BootStart
import com.pojianhuaidao.hc.startup.ProjectionSurfacer
import com.pojianhuaidao.hc.update.UpdateScheduler
import com.pojianhuaidao.hc.wireless.LePairingNames
import com.pojianhuaidao.hc.wifi.CarHotspotAuto
import com.pojianhuaidao.hc.wifi.ScanPause
import com.pojianhuaidao.hc.wifi.ShellHotspotProbe
import com.pojianhuaidao.hc.wifi.createCarHotspotAuto
import com.pojianhuaidao.hc.wifi.createScanPause
import com.pojianhuaidao.hc.wireless.WirelessController

class HiCarApp : Application() {

    /** 有线投屏的总调度，进程内唯一。 */
    val connection: ConnectionController by lazy { ConnectionController(this) }

    private val wirelessLazy = lazy {
        WirelessController(
            this,
            wiredActive = { connection.state.value.active },
            // 有线在准备或等插线、车机上又没插着手机：只是在等插线，认识的手机蓝牙连上时让给无线。
            wiredWaitingForPhone = {
                connection.state.value.phase in WIRED_WAITING_PHASES && !BootStart.phonePlugged(this)
            },
            stopWiredWaiting = { connection.stop() },
            resumeWiredWaiting = { connection.start() },
            phoneOnCable = { BootStart.phonePlugged(this) },
        ).also { controller ->
            controller.addHostListener { surfacer.onStateChanged() }
        }
    }

    /** 无线投屏的总调度，进程内唯一；和有线互斥（有线在进行时不开始）。 */
    val wireless: WirelessController by wirelessLazy

    /** 无线调度已经建了才返回它：只想看一眼状态时不为此去建。 */
    internal val wirelessIfCreated: WirelessController? get() = if (wirelessLazy.isInitialized()) wireless else null

    /** 「连接时暂停车机 WiFi 扫描」（可选，默认关）。 */
    internal val scanPause: ScanPause by lazy { createScanPause(this) }

    /** 「自动打开车机热点」（可选，默认关）。 */
    internal val carHotspotAuto: CarHotspotAuto by lazy { createCarHotspotAuto(this) }

    /** 本应用有没有界面在前台。 */
    internal val uiVisibility = UiVisibility()

    /** 开机静默连接：手机连上时把界面带到前台（静默关着时什么都不做）。 */
    private val surfacer by lazy { ProjectionSurfacer(this) }

    override fun onCreate() {
        // 0.3.64 A/B 双包：认证库外层 oper_type 与取证日志由构建计划注入，见 AuthCompatFlags。
        AuthCompatFlags.hiChainOperType = BuildConfig.HICHAIN_OPER_TYPE
        AuthCompatFlags.forensicLogging = BuildConfig.FORENSIC_LOGGING
        super.onCreate()
        // 一启动就开始记自己的日志（「设置 → 诊断 → 导出诊断日志」用），越早越能把启动过程记全。
        LogRecorder.start(this)
        // 0.3.35 全量诊断包：认证层（纯 JVM 模块，不能直接用安卓日志）把 STS 全量参数交给这里，
        // 与其它运行日志进同一份文件，导出诊断时一次带全，便于离线复算免码回连的 17。
        AuthDiagnostics.sink = { message -> Log.i("HiCarAuth", message) }
        // 车机 GPS（0.3.31 起默认开）：启动即开始采，坐标进运行日志与诊断报告；没定位权限时由界面去申请
        if (AppSettings(this).carLocationEnabled) CarLocationFeed.start(this)
        registerActivityLifecycleCallbacks(uiVisibility)
        // 有线开始时无线让出等回连，有线结束后无线再回到等待。
        connection.addHostListener {
            wireless.onWiredChanged()
            surfacer.onStateChanged()
        }
        // 「补全手机蓝牙配对」上次没改回去的车机蓝牙名称（进程中途没了）：现在改回去，蓝牙关着就等它打开。
        LePairingNames.restoreIfNeeded(this, "应用启动")
        // 上次暂停了车机 WiFi 扫描、没来得及恢复（进程中途没了）：现在恢复。
        scanPause.recover("应用启动")
        // 上次自动打开的车机热点没来得及关：现在关掉。
        carHotspotAuto.recover("应用启动")
        val wirelessPrefs = WirelessPreferences(this)
        // 0.3.41：装回「热点名称、密码、BSSID 的本机 ADB（shell 身份）来源」。
        // 0.3.10「移除车机 ADB 授权申请」时把这里整段删掉了，软热点读取的第一行就成了
        // `SoftApConfigReader.adbShell` 里的 `ShellHotspotHolder.source ?: return null`——永远短路返回 null，
        // 车主在设置页点「读取热点」时那条申请授权、弹「允许调试吗」的路一次都跑不到（0.3.37 只加了文案没装实现）。
        // 这里只装配来源，**不预取**：开机和后台不会向车机要授权、不会弹框；只有车主亲手触发的路径
        // （进无线设置页、点读取、点开始连接、导出诊断）才会经 readAskingApproval() 让车机弹一次「允许调试吗」。
        ShellHotspotHolder.source = ShellHotspotProbe(this)
        if (wirelessPrefs.carHotspot &&
            (wirelessPrefs.carHotspotName.isEmpty() || wirelessPrefs.carHotspotPassword.isEmpty())
        ) {
            CarHotspotAutoReader.warmUp(this)
        }
        // 检查更新：把「每天一次」的闹钟接上（重启会清掉闹钟，这里补），离上次检查已超过一天就当场查一次。
        UpdateScheduler.ensureScheduled(this)
    }

    private companion object {
        /** 有线还没接上手机的阶段：准备中、等插线。 */
        val WIRED_WAITING_PHASES = setOf(Phase.PREPARING, Phase.WAITING_FOR_PHONE)
    }
}
