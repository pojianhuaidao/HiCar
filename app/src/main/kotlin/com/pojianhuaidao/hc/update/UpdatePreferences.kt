package com.pojianhuaidao.hc.update

import android.content.Context
import com.pojianhuaidao.hc.BuildConfig

/**
 * 更新的本地状态：上次什么时候查的、查到的最新发布是什么、车主忽略过哪个版本、要不要每天自动查。
 *
 * 单独一个 SharedPreferences 文件，不跟 [com.pojianhuaidao.hc.settings.AppSettings] 混在一起——这张表随时可丢弃。
 */
internal class UpdatePreferences(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 每天自动查一次，默认开。 */
    var autoCheckEnabled: Boolean
        get() = bool(KEY_AUTO_CHECK, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CHECK, value).apply()

    /** 上次检查的时间点（毫秒），0 表示装好后还没查过。 */
    val lastCheckAt: Long get() = long(KEY_LAST_CHECK_AT, 0L)

    /** 上次检查是失败还是成功。 */
    val lastCheckFailed: Boolean get() = bool(KEY_LAST_FAILED, false)

    /** 上次检查的结果或失败原因，直接可以显示。 */
    val lastCheckNote: String get() = string(KEY_LAST_NOTE)

    /** 车主点过「忽略这个版本」的版本号。 */
    var skippedVersionCode: Int
        get() = int(KEY_SKIPPED_CODE, 0)
        set(value) = prefs.edit().putInt(KEY_SKIPPED_CODE, value).apply()

    /** 上次查到的那个发布；没查过或查不到时为 null。 */
    fun latestRelease(): UpdateChecker.Release? {
        val apkUrl = string(KEY_APK_URL)
        if (apkUrl.isEmpty()) return null
        return UpdateChecker.Release(
            tag = string(KEY_TAG),
            versionName = string(KEY_VERSION_NAME),
            versionCode = int(KEY_VERSION_CODE, 0),
            publishedAt = long(KEY_PUBLISHED_AT, 0L),
            apkUrl = apkUrl,
            apkName = string(KEY_APK_NAME),
            apkSize = long(KEY_APK_SIZE, 0L),
        )
    }

    /** 真能升上去的那个发布：比当前版本新，且不是车主忽略掉的版本。 */
    fun pendingRelease(): UpdateChecker.Release? {
        val release = latestRelease() ?: return null
        if (release.versionCode in 1..skippedVersionCode) return null
        return release.takeIf { it.isNewerThan(BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME) }
    }

    /** 把一次检查的结果落盘。失败时保留上次查到的发布信息，只是加上失败说明。 */
    fun record(result: UpdateChecker.Result) {
        val editor = prefs.edit().putLong(KEY_LAST_CHECK_AT, System.currentTimeMillis())
        when (result) {
            is UpdateChecker.Result.Failed -> {
                editor.putBoolean(KEY_LAST_FAILED, true).putString(KEY_LAST_NOTE, result.reason)
            }
            is UpdateChecker.Result.Found -> {
                editor.putBoolean(KEY_LAST_FAILED, false).putString(KEY_LAST_NOTE, "")
                editor.putRelease(result.release)
            }
            is UpdateChecker.Result.Current -> {
                editor.putBoolean(KEY_LAST_FAILED, false).putString(KEY_LAST_NOTE, "")
                result.release?.let { editor.putRelease(it) }
            }
        }
        editor.apply()
    }

    private fun android.content.SharedPreferences.Editor.putRelease(release: UpdateChecker.Release) = apply {
        putString(KEY_TAG, release.tag)
        putString(KEY_VERSION_NAME, release.versionName)
        putInt(KEY_VERSION_CODE, release.versionCode)
        putLong(KEY_PUBLISHED_AT, release.publishedAt)
        putString(KEY_APK_URL, release.apkUrl)
        putString(KEY_APK_NAME, release.apkName)
        putLong(KEY_APK_SIZE, release.apkSize)
    }

    // 读的这几种都走同一条兜底：键缺失、存的类型和现在要的不一致（老版本或别处写过不同类型），
    // 一律回落到默认值。原来直接 getInt/getLong 遇到类型不一致会抛 ClassCastException，
    // 那是「点检查更新就闪退」最省事的一条路径，不能留给实车。
    private fun bool(key: String, fallback: Boolean): Boolean =
        runCatching { prefs.getBoolean(key, fallback) }.getOrDefault(fallback)

    private fun int(key: String, fallback: Int): Int =
        runCatching { prefs.getInt(key, fallback) }.getOrDefault(fallback)

    private fun long(key: String, fallback: Long): Long =
        runCatching { prefs.getLong(key, fallback) }.getOrDefault(fallback)

    private fun string(key: String): String =
        runCatching { prefs.getString(key, "") }.getOrNull().orEmpty()

    private companion object {
        const val FILE = "update_state"
        const val KEY_AUTO_CHECK = "auto_check"
        const val KEY_LAST_CHECK_AT = "last_check_at"
        const val KEY_LAST_FAILED = "last_check_failed"
        const val KEY_LAST_NOTE = "last_check_note"
        const val KEY_SKIPPED_CODE = "skipped_version_code"
        const val KEY_TAG = "latest_tag"
        const val KEY_VERSION_NAME = "latest_version_name"
        const val KEY_VERSION_CODE = "latest_version_code"
        const val KEY_PUBLISHED_AT = "latest_published_at"
        const val KEY_APK_URL = "latest_apk_url"
        const val KEY_APK_NAME = "latest_apk_name"
        const val KEY_APK_SIZE = "latest_apk_size"
    }
}
