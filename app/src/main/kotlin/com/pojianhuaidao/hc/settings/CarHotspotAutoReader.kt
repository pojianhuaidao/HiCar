package com.pojianhuaidao.hc.settings

import android.content.Context
import android.os.SystemClock
// 0.3.36：热点逐路读取必须用应用自己的日志（进诊断文件）。原来用 android.util.Log，诊断文件只收应用日志，
// 「热点读取：…」这些行一条都没落进去，车主导出的日志里看不出热点到底是哪一层被拒。
import com.pojianhuaidao.hc.platform.log.Log
import com.pojianhuaidao.hc.platform.wifi.SoftApConfigReader
import com.pojianhuaidao.hc.platform.wifi.WifiBand
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 车机自带热点的名称和密码：直接读车机系统里保存的热点配置（只读，不改车机的热点设置）。
 *
 * 读取要走系统属性、配置文件、系统设置几层兜底，最长约 1.5 秒，不能压在连接流程所在的主线程上，所以先在
 * 后台读一次缓存起来，连接时只取缓存；缓存超过 [TTL_MS] 就当没读过，顺手在后台再读一次。
 *
 * 0.3.45：读到一次真值就存到本机，以后读不到时拿存下的那份兜底。现场（12-14 08:45）车机重启后网络 ADB
 * 授权失效，几路读取同时被拒、热点却明明开着，App 直接报「读不到热点配置」，连接根本起不来；存一份真值
 * 就能绕开这个死结。读得到真值时以真值优先，真值会覆盖它。
 */
internal object CarHotspotAutoReader {

    /** 缓存多久算过期：够覆盖一次上车连接，又能让用户改完车机热点名后重开 App 生效。 */
    private const val TTL_MS = 5 * 60_000L

    /** 兜底值的有效期：车机热点名和密码会随原厂 HiCar 连接而变，太久以前的留着只会把手机引错。 */
    private const val LAST_GOOD_TTL_MS = 7L * 24 * 60 * 60_000

    /** 逐路读取经过写进诊断日志用的 tag（道理同 [SoftApConfigReader]：读不到时必须能看出是哪一步被拒）。 */
    private const val TAG = "HiCar-Hotspot"

    /**
     * 0.3.46：兜底值只用一次的判定窗口。同一次连接里反复取用是正常的（一次连接会读好几遍），
     * 超过这个时间还在拿这份旧值，说明它已经被反复拿去试过了，不该再兜底。
     */
    private const val LAST_GOOD_ONE_SHOT_MS = 60_000L

    private const val PREFS = "hicar_car_hotspot_last_good"
    private const val KEY_NAME = "name"
    private const val KEY_PASS = "pass"
    private const val KEY_BAND = "band"
    private const val KEY_CHANNEL = "channel"
    private const val KEY_SECURITY = "security"
    private const val KEY_AT = "at"

    private val lock = Any()

    private var cached: SoftApConfigReader.Result? = null
    private var cachedAt = 0L
    private var reading = false

    /** 存兜底值用的 application context：只在 [warmUp] 里记一次，避免把 Activity 之类的引用留住。 */
    @Volatile
    private var appContext: Context? = null

    /** 兜底值读出来以后在内存留一份，省得每次判定都去读一遍 SharedPreferences。 */
    private var lastGood: SoftApConfigReader.Result? = null
    private var lastGoodChecked = false

    /** 兜底值只写一次日志，别每次判定都刷一行。 */
    private var lastGoodLogged = false

    /** 0.3.46：这份兜底值第一次被拿去用的时刻（0 表示这次还没用过）。 */
    private var lastGoodUsedAt = 0L

    /** 读到的车机热点，还没读到或已过期就是 null。只读缓存，不阻塞调用方。 */
    fun cached(): SoftApConfigReader.Result? = synchronized(lock) {
        val result = cached
        if (result != null && SystemClock.elapsedRealtime() - cachedAt <= TTL_MS) return result
        return storedLastGood()
    }

    /**
     * 在后台线程读一次车机热点并更新缓存。已经在读就不重复起线程；已有新缓存时除非 [force] 不重读。
     *
     * [askApproval] 为真时允许车机弹「允许调试吗」向本应用申请授权（车主已同意）——只给车主亲手触发的路径用：
     * 进无线设置页、点开始连接、导出诊断。开机自动、后台预热一律传 false，不能把授权框甩到车主脸上。
     */
    fun warmUp(context: Context, force: Boolean = false, askApproval: Boolean = false) {
        val app = context.applicationContext
        appContext = app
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
            if (result != null && result.confident && result.networkName.isNotEmpty()) remember(app, result)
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
            lastGood = null
            lastGoodChecked = false
            lastGoodLogged = false
            lastGoodUsedAt = 0L
        }
    }

    /** 把这次真读到的热点配置存到本机，供以后读不到时兜底。口令只落在应用自己的私有目录里。 */
    private fun remember(context: Context, result: SoftApConfigReader.Result) {
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_NAME, result.networkName)
                .putString(KEY_PASS, result.passphrase)
                .putString(KEY_BAND, result.band?.name)
                .putInt(KEY_CHANNEL, result.channel)
                .putInt(KEY_SECURITY, result.securityType ?: -1)
                .putLong(KEY_AT, System.currentTimeMillis())
                .apply()
            synchronized(lock) {
                lastGood = null
                lastGoodChecked = false
                lastGoodUsedAt = 0L
            }
        }
    }

    /** 上一次存下来的热点配置；没存过、或存得太久，返回 null。 */
    private fun storedLastGood(): SoftApConfigReader.Result? {
        if (lastGoodChecked) return lastGood
        val app = appContext ?: return null
        lastGoodChecked = true
        lastGood = runCatching {
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val name = prefs.getString(KEY_NAME, null).orEmpty()
            val pass = prefs.getString(KEY_PASS, "").orEmpty()
            val at = prefs.getLong(KEY_AT, 0L)
            if (name.isEmpty() || at <= 0L) return@runCatching null
            val age = System.currentTimeMillis() - at
            if (age < 0L || age > LAST_GOOD_TTL_MS) return@runCatching null
            val band = prefs.getString(KEY_BAND, null)
                ?.let { value -> WifiBand.values().firstOrNull { it.name == value } }
            val security = prefs.getInt(KEY_SECURITY, -1).takeIf { it >= 0 }
            SoftApConfigReader.Result(
                name,
                pass,
                band,
                SoftApConfigReader.Source.LAST_GOOD,
                prefs.getInt(KEY_CHANNEL, 0),
                security,
            )
        }.getOrNull()
        val stored = lastGood
        if (stored != null) {
            // 0.3.46：这份兜底只当一次用。原厂 HiCar 每次连过车机，车机热点名和密码都会换一套，
            // 旧值拿去连只会一遍遍失败（还会白开一轮热点），所以用过一次之后不再兜底，改成提示车主手填。
            val usedAt = lastGoodUsedAt
            if (usedAt == 0L) {
                lastGoodUsedAt = SystemClock.elapsedRealtime()
                Log.i(
                    TAG,
                    "热点读取：这次读不到车机热点，用本机存下的上次那份兜底（存于 " + stamp(app) +
                        "，名称长度 " + stored.networkName.length +
                        (if (stored.passphrase.isEmpty()) "，无密码" else "，有密码") +
                        "）：原厂 HiCar 连过就会换热点，这份只当这一次",
                )
            } else if (SystemClock.elapsedRealtime() - usedAt > LAST_GOOD_ONE_SHOT_MS) {
                Log.i(TAG, "热点读取：上次存下的车机热点已经不当兜底了（原厂 HiCar 连过就会换热点名和密码），请在设置页手填车机设置里显示的热点名和密码")
                lastGood = null
                return null
            }
        }
        lastGoodLogged = stored != null
        return stored
    }

    /**
     * 0.3.46：这份兜底值确定没用了（用它连过一次没连上）：把本机存的那份删掉，下次只提示车主手填。
     * 不删的话，旧热点名和密码会一直拿去重试，车机热点其实早就被原厂 HiCar 换过了。
     */
    fun forgetLastGood(reason: String) {
        val app = appContext ?: return
        runCatching {
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
            synchronized(lock) {
                lastGood = null
                lastGoodChecked = true
                lastGoodUsedAt = 0L
                lastGoodLogged = true
                cached = null
                cachedAt = 0L
            }
            Log.i(TAG, "热点读取：本机存下的上次那份车机热点作废（$reason）：原厂 HiCar 连过就会换热点，请在设置页手填车机设置里显示的热点名和密码")
        }.onFailure { Log.i(TAG, "热点读取：清本机存下的车机热点失败（${it.message}）") }
    }

    /** 这次连接用没用上「上次存下的车机热点」兜底（用上且没连成，就该把它作废）。 */
    fun usedLastGood(): Boolean = synchronized(lock) { lastGoodUsedAt != 0L }

    private fun stamp(context: Context): String = runCatching {
        val at = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_AT, 0L)
        if (at <= 0L) "未知时间" else SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(at))
    }.getOrDefault("未知时间")
}
