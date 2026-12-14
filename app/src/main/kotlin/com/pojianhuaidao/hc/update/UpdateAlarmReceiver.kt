package com.pojianhuaidao.hc.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 自动检查更新的闹钟到点了：查一次（放到后台线程，用 goAsync 顶着，免得进程被提前回收），
 * 查完 [UpdateScheduler.runCheck] 会自己排下一次。
 */
class UpdateAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val app = context.applicationContext
        val pending = goAsync()
        Thread(
            {
                try {
                    UpdateScheduler.runCheck(app, auto = true)
                } finally {
                    pending.finish()
                }
            },
            "HiCar-UpdateAlarm",
        ).start()
    }
}
