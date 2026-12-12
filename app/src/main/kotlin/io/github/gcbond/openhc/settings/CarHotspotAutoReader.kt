package io.github.gcbond.openhc.settings

import android.content.Context
import android.os.SystemClock
// 0.3.36：热点逐路读取必须用应用自己的日志（进诊断文件）。原来用 android.util.Log，诊断文件只收应用日志，
// 「热点读取：…」这些行一条都没落进去，车主导出的日志里看不出热点到底是哪一层被拒。
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.wifi.SoftApConfigReader

/**
 * 车机自带热点的名称和密码：直接读车机系统里保存的热点配置（只读，不改车机的热点设置）。
 *
 * 读取要走系统属性、配置文件、系统设置几层兜底，最长约 1.5 秒，不能压在连接流程所在的主线程上，所以先在
 * 后台读一次缓存起来，连接时只取缓存；缓存超过 [TTL_MS] 就当没读过，顺手在后台再读一次。
 */
internal object CarHotspotAutoReader {

    /** 缓存多久算过期：够覆盖一次上车连接，又能让用户改完车机热点名后重开 App 生效。 */
    private const val TTL_MS = 5 * 60_000L

    /** 逐路读取经过写进诊断日志用的 tag（道理同 [SoftApConfigReader]：读不到时必须能看出是哪一步被拒）。 */
    private const val TAG = "HiCar-Hotspot"

    private val lock = Any()

    private var cached: SoftApConfigReader.Result? = null
    private var cachedAt = 0L
    private var reading = false

    /** 读到的车机热点，还没读到或已过期就是 null。只读缓存，不阻塞调用方。 */
    fun cached(): SoftApConfigReader.Result? = synchronized(lock) {
        val result = cached ?: return null
        if (SystemClock.elapsedRealtime() - cachedAt > TTL_MS) return null
        result
    }

    /**
     * 在后台线程读一次车机热点并更新缓存。已经在读就不重复起线程；已有新缓存时除非 [force] 不重读。
     *
     * [askApproval] 为真时允许车机弹「允许调试吗」向本应用申请授权（车主已同意）——只给车主亲手触发的路径用：
     * 进无线设置页、点开始连接、导出诊断。开机自动、后台预热一律传 false，不能把授权框甩到车主脸上。
     */
    fun warmUp(context: Context, force: Boolean = false, askApproval: Boolean = false) {
        val app = context.applicationContext
        synchronized(lock) {
            if (reading) return
            if (!force && cached() != null) return
            reading = true
        }
        Thread({
            if (askApproval) Log.i(TAG, "车主触发的读取：向车机申请调试授权（车机会弹「允许调试吗」，请点允许）")
            val result = runCatching {
                SoftApConfigReader.read(
                    app,
                    log = { Log.i(TAG, "热点读取：$it") },
                    allowBlockingShell = true,
                    askShellApproval = askApproval,
                )
            }.getOrNull()
            Log.i(
                TAG,
                "后台读车机热点：" + (
                    result?.let { "读到（${it.source.label}，${it.band?.label ?: "频段未知"}）" }
                        ?: if (askApproval) {
                            "没读到（已申请调试授权，车主没点允许或车机没开网络 ADB，逐路原因见上面「热点读取」行）"
                        } else {
                            "没读到（逐路原因见上面「热点读取」行）"
                        }
                    ),
            )
            synchronized(lock) {
                cached = result
                cachedAt = SystemClock.elapsedRealtime()
                reading = false
            }
        }, "hicar-car-hotspot").start()
    }

    /** 车机热点名改了、或者上次没读到时，把缓存作废，下一次连接重新读。 */
    fun invalidate() {
        synchronized(lock) {
            cached = null
            cachedAt = 0L
        }
    }
}
