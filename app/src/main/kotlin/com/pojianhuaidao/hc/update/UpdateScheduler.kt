package com.pojianhuaidao.hc.update

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 自动检查更新的节拍器：每 [INTERVAL_MS] 用 AlarmManager 叫醒一次 [UpdateAlarmReceiver]，查完自动排下一次。
 *
 * 应用冷启动时也调一次 [ensureScheduled]——重启会把闹钟清掉，靠这一步补上；离上次检查已超过一天就当场查一次。
 * 用不精确的 [AlarmManager.setAndAllowWhileIdle]，误差几十分钟不要紧，也省得申请精确闹钟权限。
 */
internal object UpdateScheduler {

    private const val TAG = "HiCar-Update"

    /** 自动检查的间隔：一天一次。 */
    const val INTERVAL_MS = 24L * 60L * 60L * 1000L

    private const val REQUEST_CODE = 4101
    private const val ACTION_CHECK = "com.pojianhuaidao.hc.action.CHECK_UPDATE"

    /** 同一时刻只跑一个检查，自动的手动的撞上了就让后来者直接返回。 */
    private val running = AtomicBoolean(false)

    /** 应用启动时调用：把自动检查接上。 */
    fun ensureScheduled(context: Context) {
        val app = context.applicationContext
        val prefs = UpdatePreferences(app)
        if (!prefs.autoCheckEnabled) {
            cancel(app)
            return
        }
        val now = System.currentTimeMillis()
        val due = prefs.lastCheckAt + INTERVAL_MS
        if (prefs.lastCheckAt == 0L || now >= due) {
            checkNow(app, auto = true)
        } else {
            schedule(app, due - now)
        }
    }

    /** 排下一次自动检查（[delayMs] 之后）；重复调用只是覆盖触发时间。 */
    fun schedule(context: Context, delayMs: Long = INTERVAL_MS) {
        val app = context.applicationContext
        val alarm = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val triggerAt = System.currentTimeMillis() + delayMs.coerceAtLeast(60_000L)
        runCatching {
            alarm.setAndAllowWhileIdle(AlarmManager.RTC, triggerAt, pending(app))
        }.onFailure { Log.w(TAG, "排下一次自动检查失败", it) }
    }

    /** 取消已排的自动检查（车主关掉开关时）。 */
    fun cancel(context: Context) {
        val app = context.applicationContext
        val alarm = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        runCatching { alarm.cancel(pending(app)) }
    }

    /**
     * 立刻查一次（后台线程）。[auto] 为 true 表示是自动检查，发现新版本会发通知；
     * [onDone] 带着结果回主线程，给界面刷新用。
     */
    fun checkNow(context: Context, auto: Boolean, onDone: ((UpdateChecker.Result?) -> Unit)? = null) {
        val app = context.applicationContext
        Thread(
            {
                val result = runCheck(app, auto)
                if (onDone != null) {
                    Handler(Looper.getMainLooper()).post { onDone(result) }
                }
            },
            "HiCar-UpdateCheck",
        ).start()
    }

    /** 同步跑一次检查并落盘，返回结果；已经有检查在跑时返回 null。 */
    fun runCheck(context: Context, auto: Boolean): UpdateChecker.Result? {
        val app = context.applicationContext
        if (!running.compareAndSet(false, true)) return null
        try {
            val prefs = UpdatePreferences(app)
            val result = UpdateChecker.check()
            prefs.record(result)
            if (auto && result is UpdateChecker.Result.Found) {
                UpdateNotify.notifyFound(app, result.release)
            }
            return result
        } catch (e: Exception) {
            Log.w(TAG, "检查更新出错", e)
            return null
        } finally {
            running.set(false)
            if (UpdatePreferences(app).autoCheckEnabled) schedule(app)
        }
    }

    private fun pending(app: Context): PendingIntent {
        val intent = Intent(app, UpdateAlarmReceiver::class.java).setAction(ACTION_CHECK)
        return PendingIntent.getBroadcast(
            app,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
