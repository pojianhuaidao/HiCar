package com.pojianhuaidao.hc.update

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException

/**
 * 下载新版本的 APK 并交给系统安装器。走应用私有缓存 + FileProvider，不需要存储权限；
 * Android 8 起还得先让车主允许本应用安装应用（未知来源开关）。
 */
internal object UpdateInstaller {

    private const val TAG = "HiCar-Update"

    /** 下载下来的安装包放在缓存里，装完系统自己清。 */
    private const val DIR = "update"
    private const val FILE_NAME = "HiCar-update.apk"

    sealed class Result {
        /** 还没允许安装未知来源的应用，得先去设置里打开。 */
        object NeedPermission : Result()

        /** 安装器已经调起来了。 */
        object Started : Result()

        data class Failed(val reason: String) : Result()
    }

    /** 未知来源安装的开关开没开。 */
    fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    /** 打开本应用的「安装未知应用」授权页。 */
    fun openPermissionSettings(context: Context) {
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + context.packageName))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
            .onFailure { Log.w(TAG, "打不开安装未知应用的设置页", it) }
    }

    /** 后台下载并调起安装，结果回主线程。 */
    fun downloadAndInstall(context: Context, release: UpdateChecker.Release, onDone: (Result) -> Unit) {
        val app = context.applicationContext
        if (!canInstall(app)) {
            onDone(Result.NeedPermission)
            return
        }
        Thread(
            {
                val result = try {
                    install(app, download(app, release))
                    Result.Started
                } catch (e: IOException) {
                    Log.w(TAG, "下载新版本失败", e)
                    Result.Failed(e.message ?: "下载安装包失败")
                } catch (e: Exception) {
                    Log.w(TAG, "安装新版本失败", e)
                    Result.Failed(e.message ?: "调不起系统安装器")
                } catch (e: OutOfMemoryError) {
                    // 车机内存紧，边下边解出错也在这一层收口：能读的提示比进程直接崩掉强。
                    Log.w(TAG, "内存不够，下载/安装新版本失败", e)
                    Result.Failed("内存不够，装不了这个安装包")
                }
                // 回调里再出任何问题也不能把下载线程弄死，更不能让界面停在「下载中」。
                Handler(Looper.getMainLooper()).post { runCatching { onDone(result) } }
            },
            "HiCar-UpdateDownload",
        ).start()
    }

    private fun download(app: Context, release: UpdateChecker.Release): File {
        val dir = File(app.cacheDir, DIR)
        if (!dir.exists() && !dir.mkdirs()) throw IOException("建不了下载目录")
        val file = File(dir, FILE_NAME)
        if (file.exists()) file.delete()
        UpdateChecker.openStream(release.apkUrl).use { input ->
            file.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                }
            }
        }
        // 下到的文件比一个正常的 APK 还小，肯定是出错了（网络断了、被拦截了）。
        if (file.length() < 1024 * 1024) throw IOException("下载到的安装包不完整（" + file.length() + " 字节）")
        return file
    }

    private fun install(app: Context, file: File) {
        if (!file.exists() || file.length() <= 0L) throw IOException("安装包不存在或者是空文件")
        val authority = app.packageName + ".fileprovider"
        // FileProvider 没配对、路径没在 file_paths 里声明，这里会抛 IllegalArgumentException；
        // 原来它直接冲出去把下载线程弄死，界面只会看到一闪。包一层，换成能读的提示。
        val uri = try {
            FileProvider.getUriForFile(app, authority, file)
        } catch (e: Exception) {
            Log.w(TAG, "取安装包的 file:// 地址失败（FileProvider 授权）", e)
            throw IOException("取不到安装包的文件地址（FileProvider 授权失败）", e)
        }
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        // 有的车机安装器只认 clipData 里带的 URI，光设 data 拿不到读权限，最后报「解析安装包出错」。
        intent.clipData = ClipData.newRawUri("", uri)
        val handler = try {
            app.packageManager.resolveActivity(intent, 0)
        } catch (e: Exception) {
            Log.w(TAG, "查系统安装器失败", e)
            null
        }
        if (handler == null) {
            Log.w(TAG, "系统里没有可处理 APK 的安装器：$intent")
            throw IOException("系统里没有可用的安装器（车机把安装器裁掉了？）")
        }
        Log.i(TAG, "调起系统安装器：$authority，安装包 " + file.length() + " 字节")
        try {
            app.startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "起不来系统安装器", e)
            throw IOException("起不来系统安装器：" + (e.message ?: e.javaClass.simpleName), e)
        }
    }
}
