package com.pojianhuaidao.hc

import android.app.Application
import com.pojianhuaidao.hc.connection.ConnectionController
import com.pojianhuaidao.hc.core.auth.AuthDiagnostics
import com.pojianhuaidao.hc.diagnostics.LogRecorder
import com.pojianhuaidao.hc.location.CarLocationFeed
import com.pojianhuaidao.hc.platform.log.Log
import com.pojianhuaidao.hc.settings.AppSettings
import com.pojianhuaidao.hc.startup.ProjectionSurfacer
import com.pojianhuaidao.hc.update.UpdateScheduler

/** 0.4.0：只留 USB 有线，无线调度（WirelessController / 扫描暂停 / 车机热点自动）已全部移除。 */
class HiCarApp : Application() {

    /** 有线投屏的总调度，进程内唯一。 */
    val connection: ConnectionController by lazy { ConnectionController(this) }

    /** 本应用有没有界面在前台。 */
    internal val uiVisibility = UiVisibility()

    /** 开机静默连接：手机连上时把界面带到前台（静默关着时什么都不做）。 */
    private val surfacer by lazy { ProjectionSurfacer(this) }

    override fun onCreate() {
        super.onCreate()
        // 一启动就开始记自己的日志（「设置 → 诊断 → 导出诊断日志」用），越早越能把启动过程记全。
        LogRecorder.start(this)
        // 0.3.35 全量诊断包：认证层（纯 JVM 模块，不能直接用安卓日志）把 STS 全量参数交给这里，
        // 与其它运行日志进同一份文件，导出诊断时一次带全，便于离线复算免码回连的 17。
        AuthDiagnostics.sink = { message -> Log.i("HiCarAuth", message) }
        // 车机 GPS（0.3.31 起默认开）：启动即开始采，坐标进运行日志与诊断报告；没定位权限时由界面去申请
        if (AppSettings(this).carLocationEnabled) CarLocationFeed.start(this)
        registerActivityLifecycleCallbacks(uiVisibility)
        connection.addHostListener { surfacer.onStateChanged() }
        // 检查更新：把「每天一次」的闹钟接上（重启会清掉闹钟，这里补），离上次检查已超过一天就当场查一次。
        UpdateScheduler.ensureScheduled(this)
    }
}
