package com.pojianhuaidao.hc.identity

import android.content.Context
import android.content.pm.PackageManager
import com.pojianhuaidao.hc.BuildConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「装的是哪一份包」的自证信息：版本、构建类型、这份安装包的安装时间。
 *
 * 连接参数缺失/不能用时显示在提示里，用来分辨车机上跑的是不是刚装的那一份：
 * 安装时间对不上，说明这次安装没生效（旧包还在，例如覆盖安装被系统拒绝）。
 */
object BuildStamp {

    /** 例如 `0.2.6（206，debug）· 安装于 11-26 10:42`。 */
    fun of(context: Context): String {
        val head = "${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}，${BuildConfig.BUILD_TYPE}）"
        val installedAt = installedAt(context) ?: return "$head · 安装时间读不到"
        return "$head · 安装于 $installedAt"
    }

    private fun installedAt(context: Context): String? = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(info.lastUpdateTime))
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }
}
