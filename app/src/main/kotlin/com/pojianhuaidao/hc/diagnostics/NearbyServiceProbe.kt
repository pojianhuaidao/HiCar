package com.pojianhuaidao.hc.diagnostics

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 华为近场（nearby）服务自检。
 *
 * 手机侧的 HiCar 只把蓝牙通道交给系统近场服务（`com.huawei.nearby`）分发的 socket，不会主动连车机上
 * 任何第三方 APK 自己登记的 RFCOMM 服务。所以「认证前手机就关闭蓝牙通道」的根因，是本机在近场体系里
 * 不可见：手机的连接请求没人接，超时后手机自己收掉通道。
 *
 * 这条修法的前提是本机能绑上 `com.huawei.nearby/.NearbyService`。本类只做只读探测：查包、查服务导出
 * 状态，再试绑一次、读回 binder 描述符，拿到结果立刻解绑；不改任何系统状态，也不建立连接。
 */
object NearbyServiceProbe {

    private const val NEARBY_PACKAGE = "com.huawei.nearby"
    private const val NEARBY_ACTION = "com.huawei.nearby.NEARBY_SERVICE"
    private const val NEARBY_SERVICE = "com.huawei.nearby.NearbyService"
    private const val OEM_PACKAGE = "com.huawei.authagent"
    private const val BIND_TIMEOUT_MILLIS = 3000L

    /** [text] 是要显示给用户的多行结果；[bound] 表示试绑是否成功。 */
    data class Report(val text: String, val bound: Boolean)

    /**
     * 跑一次探测。里面有最多 [BIND_TIMEOUT_MILLIS] 的阻塞等待，**不要在主线程调用**。
     */
    fun run(context: Context): Report {
        val pm = context.packageManager
        val lines = ArrayList<String>(5)
        lines += "系统近场包：" + describePackage(pm, NEARBY_PACKAGE)
        lines += "原厂 HiCar 包：" + describePackage(pm, OEM_PACKAGE)
        lines += "服务登记：" + describeService(pm)
        val bindText = bindOnce(context)
        lines += "试绑结果：" + bindText
        return Report(lines.joinToString("\n"), bindText.startsWith(SUCCESS_PREFIX))
    }

    private const val SUCCESS_PREFIX = "成功"

    @Suppress("DEPRECATION")
    private fun describePackage(pm: PackageManager, name: String): String = try {
        val info = pm.getPackageInfo(name, 0)
        val version = info.versionName ?: "?"
        val target = info.applicationInfo?.targetSdkVersion ?: 0
        "已安装（版本 $version，targetSdk $target）"
    } catch (e: PackageManager.NameNotFoundException) {
        "未安装"
    } catch (e: Exception) {
        "读取失败（${e.javaClass.simpleName}）"
    }

    @Suppress("DEPRECATION")
    private fun describeService(pm: PackageManager): String {
        val intent = Intent(NEARBY_ACTION).setPackage(NEARBY_PACKAGE)
        val found = try {
            @Suppress("DEPRECATION")
            pm.queryIntentServices(intent, PackageManager.GET_SERVICES or PackageManager.MATCH_DISABLED_COMPONENTS)
        } catch (e: Exception) {
            return "查询失败（${e.javaClass.simpleName}: ${e.message}）"
        }
        if (found.isEmpty()) return "没有接受 $NEARBY_ACTION 的服务"
        return found.joinToString("；") { info ->
            val service = info.serviceInfo
            "${service.name}（exported=${service.exported}，enabled=${service.enabled}）"
        }
    }

    private fun bindOnce(context: Context): String {
        val app = context.applicationContext
        val intent = Intent(NEARBY_ACTION).setComponent(ComponentName(NEARBY_PACKAGE, NEARBY_SERVICE))
        val latch = CountDownLatch(1)
        val outcome = AtomicReference("没有回调（${BIND_TIMEOUT_MILLIS}ms 超时，通常是被服务端拒绝）")
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                outcome.set(
                    if (service == null) {
                        "回调了但没有 binder"
                    } else {
                        SUCCESS_PREFIX + "（binder=" + describeBinder(service) + "）"
                    },
                )
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                // 探测期间不关心断开：绑定成功后马上解绑。
            }
        }
        val bound = try {
            app.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        } catch (e: SecurityException) {
            return "被拒绝（SecurityException: ${e.message}）"
        } catch (e: Exception) {
            return "抛异常（${e.javaClass.simpleName}: ${e.message}）"
        }
        if (!bound) return "bindService 返回 false（服务不可用或不允许绑定）"
        try {
            latch.await(BIND_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        try {
            app.unbindService(connection)
        } catch (e: Exception) {
            // 没绑上时解绑会抛，忽略。
        }
        return outcome.get()
    }

    private fun describeBinder(service: IBinder): String = try {
        service.interfaceDescriptor ?: "无描述符"
    } catch (e: Exception) {
        "读取失败（${e.javaClass.simpleName}）"
    }
}
