package com.pojianhuaidao.hc.startup

import com.pojianhuaidao.hc.connection.Phase

// 设置「开机静默连接」的判定：开机广播进来以后走哪条路、后台等待建立起来没有、什么时候把界面带到前台。
// 本文件是纯逻辑，不引用安卓类，由 JVM 单元测试覆盖；接线见 SilentConnect.kt。
//
// 本应用只做 USB 有线：静默开着时开机不打开界面，直接在后台起前台服务等插线（等于点了「开始」）。
// 等插线期间前台服务的通知一直在；手机连上开始投屏、或者要车主看车机屏幕（首次配对的连接码、
// 关掉手机 USB 调试的提示）时，才把界面带到前台。开机广播是系统允许后台应用起前台服务的场合之一。

/** 收到开机广播以后走哪条路。 */
enum class BootRoute {
    /** 静默关着：照旧打开界面。 */
    OPEN_UI,

    /** 静默开着，但安装包里的车机固定参数不能用：打开界面（首页有提示）。 */
    UI_FOR_IDENTITY,

    /** 静默开着、该等插线，但还没同意 VPN 授权：打开界面（授权框只能从界面弹）。 */
    UI_FOR_VPN,

    /** 在后台等插线。 */
    SILENT_WIRED,
    ;

    /** 这条路要打开界面。 */
    val opensUi: Boolean get() = this != SILENT_WIRED
}

/** 静默开机后，后台等待现在怎样了。 */
enum class SilentCheck {
    /** 还没定，接着看。 */
    PENDING,

    /** 在后台等着了：前台服务已经进了前台。 */
    WAITING,

    /** 后台开始不了（缺条件、前台服务起不来）：改为打开界面，由首页说明原因。 */
    OPEN_UI,
}

/** 看后台等待时的一份快照。 */
class SilentSnapshot(
    /** 有线要求了前台、服务也真的进了前台。 */
    val wiredWaiting: Boolean,
    /** 有线开始不了，回到了空闲并带着原因。 */
    val wiredBlocked: Boolean,
)

object SilentConnectPolicy {

    /** 握着开机广播等后台等待建立的上限（毫秒）。到点还没建立的按 [check] 的规则收尾。 */
    const val SETTLE_LIMIT_MS = 5_000L

    /** 握着开机广播期间每隔多久看一次。 */
    const val POLL_MS = 250L

    /**
     * 开机走哪条路。[silent] 关着时一律照旧打开界面（与没有这个设置时完全相同）。
     *
     * 凡是只有界面才补得上的前提（身份参数、VPN 授权）缺了，就打开界面，不在后台什么都不做。
     */
    fun route(
        silent: Boolean,
        identityLoaded: Boolean,
        vpnGranted: Boolean,
    ): BootRoute = when {
        !silent -> BootRoute.OPEN_UI
        !identityLoaded -> BootRoute.UI_FOR_IDENTITY
        else -> wiredRoute(vpnGranted)
    }

    /** 走等插线：有 VPN 授权就在后台等，没有就打开界面（授权框只能从界面弹）。 */
    fun wiredRoute(vpnGranted: Boolean): BootRoute = if (vpnGranted) BootRoute.SILENT_WIRED else BootRoute.UI_FOR_VPN

    /**
     * 后台等待建立起来没有。[deadlineReached]：已经握了 [SETTLE_LIMIT_MS]。
     * 服务进了前台算等上了；开始不了、或到点还没进前台，打开界面。
     */
    fun check(route: BootRoute, s: SilentSnapshot, deadlineReached: Boolean): SilentCheck = when (route) {
        BootRoute.SILENT_WIRED -> when {
            s.wiredWaiting -> SilentCheck.WAITING
            s.wiredBlocked || deadlineReached -> SilentCheck.OPEN_UI
            else -> SilentCheck.PENDING
        }
        else -> SilentCheck.OPEN_UI
    }

    /** 等上了以后记下的开机结果。 */
    fun outcome(route: BootRoute, check: SilentCheck): BootOutcome? = when (check) {
        SilentCheck.WAITING -> if (route == BootRoute.SILENT_WIRED) BootOutcome.SILENT_WIRED else null
        SilentCheck.PENDING, SilentCheck.OPEN_UI -> null
    }
}

/**
 * 静默开着时什么时候把界面带到前台：手机连上开始投屏，或者要车主看车机屏幕
 * （首次配对的连接码、关掉手机 USB 调试的提示）。
 *
 * 同一次连接里同一件事只看一次：第一次看到时界面已经在前台（它自己会切页面），之后车主离开了也不再带；
 * 静默关着时看到的也算看过。只在一个线程上调用。
 */
class SilentSurfaceTracker {

    enum class What {
        /** 开始投屏。 */
        PROJECTION,

        /** 车机上显示了连接码，要车主在手机上输。 */
        PIN,

        /** 插着的手机开着 USB 调试，要车主关掉。 */
        USB_DEBUGGING,
    }

    data class Surface(val attempt: Int, val what: What)

    private val seen = HashSet<Surface>()
    private var lastWiredAttempt = 0

    /**
     * 有线状态变了时调用。返回要带到前台的那件事；不用带返回 null。
     * [silent] 只在真要带的那一刻才问（读系统设置有开销）。
     */
    fun observe(
        uiVisible: Boolean,
        wiredPhase: Phase,
        wiredAttempt: Int,
        silent: () -> Boolean,
    ): Surface? {
        if (wiredAttempt != lastWiredAttempt) {
            seen.clear()
            lastWiredAttempt = wiredAttempt
        }
        val what = wiredCandidate(wiredPhase) ?: return null
        val surface = Surface(wiredAttempt, what)
        if (!seen.add(surface)) return null
        if (uiVisible) return null
        return if (silent()) surface else null
    }

    private fun wiredCandidate(phase: Phase): What? = when (phase) {
        Phase.PROJECTING -> What.PROJECTION
        Phase.PAIRING -> What.PIN
        Phase.USB_DEBUGGING_ON -> What.USB_DEBUGGING
        else -> null
    }
}
