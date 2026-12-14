package com.pojianhuaidao.hc.platform.wifi

import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.Executor

/**
 * 读热点的真实频率和 BSSID：挂系统的 `SoftApCallback`，回调交来的 `SoftApInfo` 带热点实际的频率和 BSSID。
 * 先试 `WifiManager.registerSoftApCallback`（这是系统 Tethering 热点，也就是车机自带热点的回调），
 * 不行再试 `registerLocalOnlyHotspotSoftApCallback`（只回报本应用自己申请的热点）。
 * 这两个都是系统接口（`@SystemApi`，要「附近的 WiFi 设备」权限），普通应用在不少系统上会被拦；
 * 方法和回调接口都用反射找，找不到、被系统拒绝、或者回调一直没来，[frequencyMhz]、[bssid] 就保持空，
 * 调用方据此在日志里标明「这个字段没有系统真值」。只在安卓 13 起尝试。
 *
 * 来由：有车主在安卓 13 车机上实测，本地热点开在 5 GHz 36 信道、BSSID 每次随机，推测的 2437 MHz 和占位 BSSID
 * 都让手机找不到网（手机按频率和 BSSID 精确找网）；据他说这个回调在他的车机上能用。
 *
 * 线程：[register]、[unregister]、[reset] 在调用方线程上调；系统的回调经 [executor] 交付，结果写进 @Volatile 字段。
 */
internal class HotspotInfoWatcher(
    private val wifi: WifiManager,
    private val executor: Executor,
    private val log: (String) -> Unit,
) {
    /** 系统回报的实际频率（MHz），还没回报为 0。 */
    @Volatile
    var frequencyMhz: Int = 0
        private set

    /** 系统回报的 BSSID（原样文本，用前按 [MacText.normalize] 过滤），还没回报为 null。 */
    @Volatile
    var bssid: String? = null
        private set

    /** 回调挂上了。挂不上时不必等它的回报。 */
    @Volatile
    var registered: Boolean = false
        private set

    private var callback: Any? = null
    private var callbackClass: Class<*>? = null

    /** 试过一次挂不上就不再试（同一台车机上结果不会变）。 */
    private var unavailable = false

    /** 实际用上的注册方法名（反注册要用配对的那个）。 */
    private var registerName: String? = null

    /** 每次申请热点前清掉上一次的回报：热点的 BSSID 每次随机，频率也可能变。 */
    fun reset() {
        frequencyMhz = 0
        bssid = null
    }

    /**
     * 等系统回报一次（挂上回调后系统会立刻把当前热点信息送一遍）。拿到 BSSID 或频率就返回 true。
     * 只等系统给的，不在这里做任何推断。
     */
    fun awaitInfo(timeoutMs: Long, stepMs: Long = 100L): Boolean {
        var waited = 0L
        while (waited < timeoutMs) {
            if (bssid != null || frequencyMhz > 0) return true
            SystemClock.sleep(stepMs)
            waited += stepMs
        }
        return bssid != null || frequencyMhz > 0
    }

    /** 挂上回调；已经挂上、安卓 13 以前、或者之前挂不上的，不再尝试。 */
    fun register() {
        if (registered || unavailable || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        try {
            val type = Class.forName(CALLBACK_CLASS)
            var last: Throwable? = null
            // 车机自带热点由系统 Tethering 管：要 registerSoftApCallback 才有它的回报。
            // registerLocalOnlyHotspotSoftApCallback 只回报本应用自己申请的热点，排在后面兜底。
            for (name in REGISTERS) {
                try {
                    val method = WifiManager::class.java.getMethod(name, Executor::class.java, type)
                    val proxy = Proxy.newProxyInstance(type.classLoader, arrayOf(type), Callback())
                    method.invoke(wifi, executor, proxy)
                    callback = proxy
                    callbackClass = type
                    registerName = name
                    registered = true
                    log("热点信息回调已挂上（$name）：系统会回报热点实际的频率和 BSSID")
                    return
                } catch (e: Throwable) {
                    last = e
                }
            }
            giveUp(last ?: IllegalStateException("没有可用的注册方法"))
        } catch (e: Throwable) {
            giveUp(e)
        }
    }

    /** 摘掉回调（热点收回时）。下次申请热点前再 [register]。 */
    fun unregister() {
        val held = callback ?: return
        val type = callbackClass ?: return
        val unregisterName = registerName?.let { UNREGISTERS[it] } ?: UNREGISTERS.getValue(REGISTERS.first())
        callback = null
        registerName = null
        registered = false
        try {
            WifiManager::class.java.getMethod(unregisterName, type).invoke(wifi, held)
        } catch (e: ReflectiveOperationException) {
            // 摘不掉也无妨：进程退出时系统会清掉。
        } catch (e: RuntimeException) {
            // 同上。
        }
    }

    private fun giveUp(e: Throwable) {
        unavailable = true
        val cause = (e as? InvocationTargetException)?.targetException ?: e
        log("挂不上热点信息回调（${REGISTERS.joinToString("/")} 都不成，${cause.javaClass.simpleName}：${cause.message}），热点的频率和 BSSID 拿不到系统真值")
    }

    /** 系统的回调：只关心热点信息变化，其余（状态、终端列表等）都不处理。 */
    private inner class Callback : InvocationHandler {
        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? = when (method.name) {
            "onInfoChanged" -> {
                onInfo(args?.firstOrNull())
                null
            }
            "equals" -> proxy === args?.firstOrNull()
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "HiCar-HotspotInfoWatcher"
            else -> null
        }
    }

    /** 新系统一次交来一组热点信息（双频热点有两个），老系统交一个；取第一个带频率的。 */
    private fun onInfo(arg: Any?) {
        val info = if (arg is List<*>) arg.firstOrNull { frequencyOf(it) > 0 } else arg
        if (info == null) return
        val frequency = frequencyOf(info)
        val reported = bssidOf(info)
        if (frequency > 0) frequencyMhz = frequency
        if (reported != null) bssid = reported
        log(
            "系统回报热点信息：频率 ${if (frequency > 0) "$frequency MHz" else "没给"}，" +
                "BSSID ${if (reported != null) MacText.mask(MacText.normalize(reported) ?: reported) else "没给"}",
        )
    }

    private fun frequencyOf(info: Any?): Int = try {
        (info?.javaClass?.getMethod("getFrequency")?.invoke(info) as? Int) ?: 0
    } catch (e: ReflectiveOperationException) {
        0
    } catch (e: RuntimeException) {
        0
    }

    private fun bssidOf(info: Any?): String? = try {
        info?.javaClass?.getMethod("getBssid")?.invoke(info)?.toString()
    } catch (e: ReflectiveOperationException) {
        null
    } catch (e: RuntimeException) {
        null
    }

    private companion object {
        const val CALLBACK_CLASS = "android.net.wifi.WifiManager\$SoftApCallback"

        /** 注册方法：先试系统热点回调（能看到车机自带热点），再试本地热点回调（只看到本应用申请的热点）。 */
        val REGISTERS = listOf("registerSoftApCallback", "registerLocalOnlyHotspotSoftApCallback")

        /** 注册方法 → 配对的反注册方法。 */
        val UNREGISTERS = mapOf(
            "registerSoftApCallback" to "unregisterSoftApCallback",
            "registerLocalOnlyHotspotSoftApCallback" to "unregisterLocalOnlyHotspotSoftApCallback",
        )
    }
}
