package com.pojianhuaidao.hc.update

import android.util.Log
import com.pojianhuaidao.hc.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * 检查更新：只读本仓库（[REPO_PATH]）在 GitHub 上的最新发布，不引第三方库，直接用 HttpURLConnection。
 *
 * 版本号以发布附件 BUILD_INFO.txt 里的「版本 x.y.z（code）」为准；没有这个附件的老发布退回按 tag 里的版本名比。
 * 要联网、慢，调用方必须放到后台线程上跑。
 */
internal object UpdateChecker {

    private const val TAG = "HiCar-Update"

    /** 更新来源仓库。 */
    const val REPO_PATH = "pojianhuaidao/openHC"

    private const val RELEASES_URL = "https://api.github.com/repos/$REPO_PATH/releases?per_page=20"

    /** CI 每次构建都刷新这一个滚动发布，附件名固定，优先取它。 */
    private const val ROLLING_TAG = "latest-build"
    private const val ROLLING_APK = "hicar-release-latest.apk"
    private const val BUILD_INFO = "BUILD_INFO.txt"

    private const val CONNECT_TIMEOUT_MS = 8000
    private const val READ_TIMEOUT_MS = 12000
    private const val MAX_INFO_BYTES = 64 * 1024

    /** BUILD_INFO.txt 第一行：「版本 0.4.0（400）」。 */
    private val BUILD_INFO_VERSION = Regex("""版本\s*([0-9A-Za-z._-]+)\s*[（(]\s*(\d+)""")

    /** tag 里的版本名：build-12-0.4.0、HiCar-0.4.0-release-ab12cd。 */
    private val VERSION_IN_TAG = Regex("""\d+\.\d+(?:\.\d+)?""")

    /** 一次发布里我们关心的东西。 */
    data class Release(
        val tag: String,
        val versionName: String,
        val versionCode: Int,
        val publishedAt: Long,
        val apkUrl: String,
        val apkName: String,
        val apkSize: Long,
    ) {
        /** 版本号拿不到时（附件缺 BUILD_INFO）只能按版本名判断。 */
        fun isNewerThan(currentCode: Int, currentName: String): Boolean =
            if (versionCode > 0) versionCode > currentCode else versionName != currentName
    }

    sealed class Result {
        /** 有比当前更新的发布。 */
        data class Found(val release: Release) : Result()
        /** 已经是最新（[release] 为服务端认识的最新发布，可能为 null）。 */
        data class Current(val release: Release?) : Result()
        /** 没查到。[reason] 是可以直接显示给车主的一句话。 */
        data class Failed(val reason: String) : Result()
    }

    /** 检查一次。联网，放到后台线程调用。 */
    fun check(): Result {
        val release = try {
            latestRelease()
        } catch (e: IOException) {
            Log.w(TAG, "检查更新失败", e)
            return Result.Failed(describe(e))
        } catch (e: Exception) {
            Log.w(TAG, "检查更新失败", e)
            return Result.Failed("检查更新出错：" + (e.message ?: e.javaClass.simpleName))
        }
        if (release == null) return Result.Failed("没有找到可下载的发布包")
        return if (release.isNewerThan(BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME)) {
            Result.Found(release)
        } else {
            Result.Current(release)
        }
    }

    /** 打开一个下载流，调用方自己关。 */
    fun openStream(url: String): InputStream {
        val connection = connect(url)
        val code = connection.responseCode
        if (code !in 200..299) {
            connection.disconnect()
            throw IOException("下载失败（HTTP $code）")
        }
        return connection.inputStream
    }

    /** 连上一个地址，超时和请求头都在这里统一设。 */
    fun connect(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            requestMethod = "GET"
            instanceFollowRedirects = true
            // GitHub 的接口不带 User-Agent 会直接 403。
            setRequestProperty("User-Agent", "HiCar/" + BuildConfig.VERSION_NAME)
            setRequestProperty("Accept", "application/vnd.github+json")
        }

    /** 读一个小文本（发布列表、BUILD_INFO），读 [maxBytes] 就停。 */
    fun readText(stream: InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        stream.use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                out.write(buffer, 0, read)
                if (out.size() >= maxBytes) break
            }
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun getText(url: String, maxBytes: Int = MAX_INFO_BYTES): String {
        val connection = connect(url)
        try {
            val code = connection.responseCode
            if (code !in 200..299) {
                throw IOException(
                    when (code) {
                        404 -> "找不到发布（HTTP 404：仓库可能还是私有的，或者还没发布过）"
                        403 -> "被 GitHub 拒绝（HTTP 403，可能是访问太频繁）"
                        else -> "GitHub 返回 HTTP $code"
                    },
                )
            }
            return readText(connection.inputStream, maxBytes)
        } finally {
            connection.disconnect()
        }
    }

    /** 挑出最新发布：优先滚动页 latest-build，没有就按发布时间取最近的一个。 */
    /**
     * 挑出最该推荐的那个发布：滚动包（[ROLLING_TAG]，CI 每次构建都会重写）加最近两个正式发布，
     * 各自读 BUILD_INFO 拿版本号，比 versionCode 大、并列取发布时间新的。这样即使滚动包落后，
     * 也不会漏掉刚发的正式包；名字带 debug 的资产（自用测试包）不进候选。
     */
    private fun latestRelease(): Release? {
        val array = JSONArray(getText(RELEASES_URL, 512 * 1024))
        var best: Release? = null
        for (item in candidates(array)) {
            val release = runCatching { parseRelease(item) }.getOrNull() ?: continue
            val current = best
            if (current == null ||
                release.versionCode > current.versionCode ||
                (release.versionCode == current.versionCode && release.publishedAt > current.publishedAt)
            ) {
                best = release
            }
        }
        return best
    }

    /** 候选发布：滚动发布在前，其后是按发布时间倒序的正式发布（最多两个）。 */
    private fun candidates(array: JSONArray): List<JSONObject> {
        var rolling: JSONObject? = null
        val official = ArrayList<JSONObject>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            if (item.optBoolean("draft")) continue
            if (!hasUsableApk(item)) continue
            if (item.optString("tag_name") == ROLLING_TAG) {
                if (rolling == null) rolling = item
                continue
            }
            if (item.optBoolean("prerelease")) continue
            official.add(item)
        }
        official.sortByDescending { publishedAt(it) }
        val result = ArrayList<JSONObject>()
        rolling?.let { result.add(it) }
        result.addAll(official.take(2))
        return result
    }

    /** 真包才认：.apk 结尾，且不是自用的 debug 测试包。 */
    private fun isUsableApkName(name: String): Boolean =
        name.endsWith(".apk", ignoreCase = true) && !name.contains("debug", ignoreCase = true)

    private fun hasUsableApk(item: JSONObject): Boolean {
        val assets = item.optJSONArray("assets") ?: return false
        for (index in 0 until assets.length()) {
            val asset = assets.optJSONObject(index) ?: continue
            if (isUsableApkName(asset.optString("name"))) return true
        }
        return false
    }

    /** 把一个发布解析成 [Release]：装包地址取有效 APK，版本号优先读 BUILD_INFO.txt。 */
    private fun parseRelease(item: JSONObject): Release? {
        val assets = item.optJSONArray("assets") ?: return null
        var apkUrl = ""
        var apkName = ""
        var apkSize = 0L
        var infoUrl = ""
        for (index in 0 until assets.length()) {
            val asset = assets.optJSONObject(index) ?: continue
            val name = asset.optString("name")
            if (isUsableApkName(name)) {
                // 滚动页的固定名优先，其余情况取第一个 APK。
                if (apkUrl.isEmpty() || name == ROLLING_APK) {
                    apkUrl = asset.optString("browser_download_url")
                    apkName = name
                    apkSize = asset.optLong("size")
                }
            } else if (name == BUILD_INFO) {
                infoUrl = asset.optString("browser_download_url")
            }
        }
        if (apkUrl.isEmpty()) return null

        val tag = item.optString("tag_name")
        var versionName = ""
        var versionCode = 0
        if (infoUrl.isNotEmpty()) {
            val info = runCatching { getText(infoUrl) }.getOrNull()
            val match = info?.let { BUILD_INFO_VERSION.find(it) }
            if (match != null) {
                versionName = match.groupValues[1]
                versionCode = match.groupValues[2].toIntOrNull() ?: 0
            }
        }
        if (versionName.isEmpty()) {
            versionName = VERSION_IN_TAG.find(tag)?.value ?: tag
            versionCode = 0
        }
        return Release(
            tag = tag,
            versionName = versionName,
            versionCode = versionCode,
            publishedAt = publishedAt(item),
            apkUrl = apkUrl,
            apkName = apkName,
            apkSize = apkSize,
        )
    }

    private fun publishedAt(item: JSONObject): Long {
        val text = item.optString("published_at").takeIf { it.isNotEmpty() }
            ?: item.optString("created_at").takeIf { it.isNotEmpty() }
            ?: return 0L
        return runCatching {
            val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            format.timeZone = TimeZone.getTimeZone("UTC")
            format.parse(text)?.time ?: 0L
        }.getOrDefault(0L)
    }

    /** 把网络异常翻译成给车主看的一句话。 */
    private fun describe(e: IOException): String = when (e) {
        is UnknownHostException -> "连不上 GitHub：检查一下车机的网络"
        is SocketTimeoutException -> "连接 GitHub 超时：网络太慢或不通"
        else -> e.message ?: "连不上更新服务器"
    }
}
