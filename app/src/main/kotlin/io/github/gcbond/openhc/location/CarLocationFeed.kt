package io.github.gcbond.openhc.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.OnNmeaMessageListener
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 车机 GPS 采集，0.3.31 起默认开启。
 *
 * 为什么只采在车机侧、不往手机发坐标（0.3.42 按原版 APK 逐项复核过的证据，不是猜）：
 * - 原版 HUAWEI HiCar 2.1 的 com.syu.gps.LocationService 也是 requestLocationUpdates("gps", 1000L, ...)
 *   + addNmeaListener，onLocationChanged 是空方法，onNmeaMessage 里只把 $GPGGA 的第 9 个字段（海拔）解析完就丢掉，
 *   解析失败才打一条 NMEA 日志。**这个类本身没有接线**：AndroidManifest 里没有对应的 <service> 声明，
 *   全量 smali（8615 个）里没有任何类引用或实例化它。也就是说原版这段定位代码是死代码，不存在「原版把 GPS 喂给手机」的实现。
 * - DMSDP 层只有常量没有实现：com.huawei.dmsdpsdk.DMSDPConfig 里 DEVICE_SERVICE_TYPE_GPS = 0x10、
 *   DISCOVER_SERVICE_FILTER_GPS = 0x10，但 com.huawei / com.syu 业务代码零引用；
 *   APK 内也没有 native so（解包后无 lib 目录）承载 GPS 上行。要发坐标只能自行实现 DMSDP GPS 服务，
 *   手机侧认的字节格式没有参考实现可对照。
 * - 原版车机发手机的业务数据唯一入口是 HiCarAdapter.sendCarData(dataType, byte[])，字节码里 dataType 被
 *   限定在 500..599（HiCarAdapter.sendCarData 里 const 500 / const 599，越界打 "dataType out of range"），
 *   全 dex 实际用到的 18 个值：500 音量、501 日夜、502 品牌图标、503 导航顶栏、504 通话可用、506 手刹、
 *   509 call、511 shareData、514 requestAAData、515 mediaDataResp、523 虚拟 modem、528 requestAIData、
 *   529 requestApp、530 senceDataResp、531 messageMetaData、532 castFailed/authorized、543 videoKey、560 音频能力。
 *   这 18 个里没有位置类型，503 只是「导航顶栏」（DataReceiveHelper.sendNaviTop 组 Result JSON 后发 503），
 *   不含经纬度。所以这里不去伪造一条 HiCar 协议里没有定义的坐标上报。
 *
 * 采集到的东西进两处：LogRecorder 抓到的运行日志（设置→诊断→导出诊断日志可直接看到），以及导出报告里的
 * 独立「车机 GPS」段，用来判断这台车机的 GPS 到底能不能用、精度多少、几颗星。
 */
object CarLocationFeed {

    private const val TAG = "CarLocation"

    /** 原版同样用 1 秒一次的 gps provider。 */
    private const val MIN_TIME_MS = 1000L

    @Volatile private var started = false
    @Volatile private var fixCount = 0
    @Volatile private var lastFix = ""
    @Volatile private var lastNmea = ""
    @Volatile private var lastError = ""
    @Volatile private var satellites = -1
    @Volatile private var usedInFix = -1
    @Volatile private var startedAt = 0L

    private var locationManager: LocationManager? = null
    private var locationListener: LocationListener? = null
    private var nmeaListener: OnNmeaMessageListener? = null
    private var gnssCallback: GnssStatus.Callback? = null

    /** 有没有定位权限（Android 6 起要运行时申请）。 */
    fun hasPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /**
     * 开始采集；已经在采、或者没权限就什么都不做并返回 false。
     *
     * 权限在函数入口先查一遍（[hasPermission]），下面每个系统调用都套 runCatching，
     * 所以这里不需要 lint 再要求一次 checkPermission。
     */
    @SuppressLint("MissingPermission")
    fun start(context: Context): Boolean {
        if (started) return true
        val app = context.applicationContext
        if (!hasPermission(app)) {
            lastError = "没有定位权限（ACCESS_FINE_LOCATION）：车机 GPS 采集没有开始"
            Log.i(TAG, lastError)
            return false
        }
        val lm = app.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        if (lm == null) {
            lastError = "这台车机没有 LocationManager：车机 GPS 采集没有开始"
            Log.i(TAG, lastError)
            return false
        }
        val handler = Handler(Looper.getMainLooper())
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                fixCount++
                lastFix = describe(location)
                Log.i(TAG, "FIX $lastFix")
            }

            override fun onProviderEnabled(provider: String) {
                Log.i(TAG, "定位 provider 打开：$provider")
            }

            override fun onProviderDisabled(provider: String) {
                Log.i(TAG, "定位 provider 关闭：$provider")
            }

            @Deprecated("Android 29 起不再回调")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        }
        val requested = runCatching {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, MIN_TIME_MS, 0f, listener, Looper.getMainLooper())
        }
        if (requested.isFailure) {
            lastError = "requestLocationUpdates(gps) 失败：${name(requested.exceptionOrNull())}"
            Log.i(TAG, lastError)
            return false
        }
        // addNmeaListener / registerGnssStatusCallback 都是 API 24 起；minSdk 23 所以要判版本。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val nmea = OnNmeaMessageListener { message, _ ->
                // 只留定位句，GSV 之类的别把内存刷满
                if (message.startsWith("\$GPGGA") || message.startsWith("\$GNGGA") || message.startsWith("\$GNRMC")) {
                    lastNmea = message.trim()
                }
            }
            runCatching { lm.addNmeaListener(nmea, handler) }
                .onFailure { Log.i(TAG, "addNmeaListener 失败：${name(it)}") }
            nmeaListener = nmea
            val callback = object : GnssStatus.Callback() {
                override fun onSatelliteStatusChanged(status: GnssStatus) {
                    var used = 0
                    for (i in 0 until status.satelliteCount) {
                        if (status.usedInFix(i)) used++
                    }
                    satellites = status.satelliteCount
                    usedInFix = used
                }
            }
            runCatching { lm.registerGnssStatusCallback(callback, handler) }
                .onFailure { Log.i(TAG, "registerGnssStatusCallback 失败：${name(it)}") }
            gnssCallback = callback
        }
        locationManager = lm
        locationListener = listener
        started = true
        startedAt = System.currentTimeMillis()
        lastError = ""
        Log.i(TAG, "车机 GPS 采集已开始：provider=gps，每秒一次，NMEA 与卫星状态同时监听")
        return true
    }

    /** 停止采集（进程要退的时候用得上；采集本身不占屏幕，正常情况一直开着）。 */
    @SuppressLint("MissingPermission")
    fun stop() {
        if (!started) return
        val lm = locationManager
        locationListener?.let { runCatching { lm?.removeUpdates(it) } }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            nmeaListener?.let { runCatching { lm?.removeNmeaListener(it) } }
            gnssCallback?.let { runCatching { lm?.unregisterGnssStatusCallback(it) } }
        }
        locationManager = null
        locationListener = null
        nmeaListener = null
        gnssCallback = null
        started = false
        Log.i(TAG, "车机 GPS 采集已停止")
    }

    /** 诊断报告里的一行摘要。 */
    fun factLine(context: Context): String {
        if (!hasPermission(context)) return "没有定位权限（ACCESS_FINE_LOCATION），采集不可用"
        if (!started) return "已授权但还没在采（${lastError.ifBlank { "应用启动后会自动开始" }}）"
        return if (fixCount == 0) {
            "在采，还没有定位（已 ${seconds()} 秒，卫星 ${satelliteText()}）"
        } else {
            "在采，${seconds()} 秒内 ${fixCount} 次定位；${lastFix}"
        }
    }

    /** 导出报告里的「车机 GPS」段。 */
    fun snapshot(context: Context): String = buildString {
        appendLine("定位权限：${if (hasPermission(context)) "已授予" else "没有授予"}")
        appendLine("采集状态：${if (started) "在采（gps provider，每秒一次）" else "没在采"}")
        if (lastError.isNotBlank()) appendLine("异常：$lastError")
        if (startedAt > 0 && started) appendLine("开始时间：${clock(startedAt)}，已运行 ${seconds()} 秒")
        appendLine("定位次数：$fixCount")
        appendLine("卫星：${satelliteText()}")
        appendLine("最近一次定位：${lastFix.ifBlank { "还没有" }}")
        appendLine("最近一条 NMEA：${lastNmea.ifBlank { "还没有" }}")
        // 0.3.42：按原版 APK 反编译结果如实写，不再只说「类型限定 500..599」。两条证据一起摆出来：
        // ① 原版里唯一碰定位的类是 com.syu.gps.LocationService（LocationListener + OnNmeaMessageListener，
        //    只解析 $GPGGA 第 9 字段海拔，onLocationChanged 是空方法），它在 AndroidManifest 里没有 <service> 声明，
        //    smali 里也没有任何类引用/实例化它——原版里这就是一段没有接线的死代码，它没有任何上行调用。
        // ② DMSDP 层确实定义过 DEVICE_SERVICE_TYPE_GPS = 0x10，但只有常量定义，com.huawei / com.syu 业务代码零引用，
        //    也没有 native so 承载这件事。所以「原版怎么把 GPS 喂给手机」在 APK 里找不到可照搬的实现。
        append(
            "发送到手机：不发（原版也没有可照搬的实现）。反编译依据：原版唯一的定位类 com.syu.gps.LocationService " +
                "只解析 NMEA 里程/海拔且方法体为空、未在 Manifest 注册、无任何类引用；DMSDP 只定义了服务类型 0x10 而没有实现。" +
                "往手机发坐标需要自行实现 DMSDP GPS 服务（serviceType=0x10）并用手机侧认的字节格式，无参考实现可对照。",
        )
    }

    private fun describe(location: Location): String = buildString {
        append("lat=").append(String.format(Locale.US, "%.6f", location.latitude))
        append(" lng=").append(String.format(Locale.US, "%.6f", location.longitude))
        if (location.hasAccuracy()) append(" acc=").append(String.format(Locale.US, "%.1fm", location.accuracy))
        if (location.hasAltitude()) append(" alt=").append(String.format(Locale.US, "%.1fm", location.altitude))
        if (location.hasSpeed()) append(" spd=").append(String.format(Locale.US, "%.2fm/s", location.speed))
        if (location.hasBearing()) append(" brg=").append(String.format(Locale.US, "%.0f°", location.bearing))
        append(" time=").append(clock(location.time))
        append(" provider=").append(location.provider ?: "?")
    }

    private fun satelliteText(): String = when {
        satellites < 0 -> "读不到卫星状态"
        else -> "可见 $satellites 颗，参与定位 $usedInFix 颗"
    }

    private fun seconds(): Long = if (startedAt <= 0) 0 else (System.currentTimeMillis() - startedAt) / 1000

    private fun clock(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(millis))

    private fun name(error: Throwable?): String =
        error?.message?.takeIf { it.isNotBlank() } ?: error?.javaClass?.simpleName ?: "未知"
}
