package com.pojianhuaidao.hc.diagnostics

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import com.pojianhuaidao.hc.wifi.LocalAdbShell
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 华为近场（nearby）服务自检。
 *
 * 0.3.66：0.3.65 只报了「服务存在、试绑被 SecurityException 拒绝」，看不出为什么被拒。绑定校验发生在
 * bindService 的权限检查阶段，卡的是 serviceInfo.permission，所以这里补四件事：
 * 1）服务声明的权限名；2）该权限的 protectionLevel；3）本应用有没有这个权限；4）双方签名是否相同。
 * 另外用本机 ADB（只连 127.0.0.1:5555，不弹授权框）把 dumpsys package com.huawei.nearby 里相关的
 * 权限与 service 段导出来做交叉证据。结果同时落到 filesDir，诊断日志导出时会带上最近一次。
 */
object NearbyServiceProbe {
    private const val NEARBY_PACKAGE = "com.huawei.nearby"
    private const val NEARBY_ACTION = "com.huawei.nearby.NEARBY_SERVICE"
    private const val NEARBY_SERVICE = "com.huawei.nearby.NearbyService"
    private const val OEM_PACKAGE = "com.huawei.authagent"
    private const val BIND_TIMEOUT_MILLIS = 3000L
    private const val REPORT_FILE = "nearby-probe.txt"

    /** shell 导出最多留这么多字符，免得一段 dumpsys 把诊断日志撑爆。 */
    private const val DUMP_LIMIT = 6000

    /** 权限保护级别里的位，直接用字面量，避免高版本才有的常量在低版本编译报错。 */
    private const val PROTECTION_MASK_BASE = 0xf
    private const val FLAG_SYSTEM = 0x10
    private const val FLAG_DEVELOPMENT = 0x20
    private const val FLAG_APPOP = 0x40
    private const val FLAG_PRE23 = 0x80
    private const val FLAG_INSTALLER = 0x100
    private const val FLAG_VERIFIER = 0x200
    private const val FLAG_PREINSTALLED = 0x400
    private const val FLAG_SETUP = 0x800
    private const val FLAG_INSTANT = 0x1000
    private const val FLAG_EPHEMERAL = 0x2000
    private const val FLAG_INCIDENT = 0x4000
    private const val FLAG_RUNTIME = 0x8000
    private const val FLAG_OEM = 0x10000
    private const val FLAG_VENDOR_PRIVILEGED = 0x20000

    private const val SUCCESS_PREFIX = "成功"

    data class Report(val text: String, val bound: Boolean)

    fun run(context: Context): Report {
        val app = context.applicationContext
        val pm = app.packageManager
        val lines = ArrayList<String>(10)
        lines += "系统近场包：" + describePackage(pm, NEARBY_PACKAGE)
        lines += "原厂 HiCar 包：" + describePackage(pm, OEM_PACKAGE)
        lines += "服务登记：" + describeService(pm)
        val permission = servicePermission(pm)
        lines += "服务权限：" + describePermission(pm, app, permission)
        lines += "签名对比：" + compareSigner(pm, app.packageName, NEARBY_PACKAGE)
        val bindText = bindOnce(app)
        lines += "试绑结果：" + bindText
        lines += "本应用：" + app.packageName + "（uid " + app.applicationInfo.uid + "）"
        lines += "判定：" + verdict(pm, app, permission)
        lines += "----- shell 取证（只读）-----"
        lines += shellEvidence(app)
        val text = lines.joinToString("\n")
        save(app, text)
        return Report(text, bindText.startsWith(SUCCESS_PREFIX))
    }

    /** 最近一次自检结果（诊断日志导出时带上）；没跑过返回 null。 */
    fun lastReport(context: Context): String? {
        val file = File(context.applicationContext.filesDir, REPORT_FILE)
        if (!file.isFile) return null
        return try {
            file.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    private fun save(context: Context, text: String) {
        try {
            File(context.filesDir, REPORT_FILE).writeText(text, Charsets.UTF_8)
        } catch (e: Exception) {
            // 存不下不影响界面上的结果。
        }
    }

    fun describePackage(pm: PackageManager, name: String): String = try {
        val info = pm.getPackageInfo(name, 0)
        val version = info.versionName ?: "?"
        val target = info.applicationInfo?.targetSdkVersion ?: 0
        "已安装（版本 " + version + "，targetSdk " + target + "）"
    } catch (e: PackageManager.NameNotFoundException) {
        "未安装"
    } catch (e: Exception) {
        "查询失败（" + e.javaClass.simpleName + ": " + e.message + "）"
    }

    fun describeService(pm: PackageManager): String {
        val intent = Intent(NEARBY_ACTION).setPackage(NEARBY_PACKAGE)
        val found = try {
            pm.queryIntentServices(intent, PackageManager.GET_SERVICES or PackageManager.MATCH_DISABLED_COMPONENTS)
        } catch (e: Exception) {
            return "查询失败（" + e.javaClass.simpleName + ": " + e.message + "）"
        }
        if (found.isEmpty()) return "没有接受 " + NEARBY_ACTION + " 的服务"
        return found.joinToString("；") { info ->
            val service = info.serviceInfo
            service.name + "（exported=" + service.exported + "，enabled=" + service.enabled + "）"
        }
    }

    /** 服务声明的权限名；没声明返回 null（那就不是 bind 权限校验挡的）。 */
    private fun servicePermission(pm: PackageManager): String? {
        val intent = Intent(NEARBY_ACTION).setPackage(NEARBY_PACKAGE)
        val found = try {
            pm.queryIntentServices(intent, PackageManager.GET_SERVICES or PackageManager.MATCH_DISABLED_COMPONENTS)
        } catch (e: Exception) {
            return null
        }
        return found.firstOrNull()?.serviceInfo?.permission
    }

    private fun describePermission(pm: PackageManager, context: Context, permission: String?): String {
        if (permission == null || permission.isBlank()) {
            return "服务没有声明权限（被拒的原因不在 bind 权限校验）"
        }
        val declared = try {
            val info = pm.getPermissionInfo(permission, 0)
            "protectionLevel=" + protectionName(info.protectionLevel) +
                "（0x" + Integer.toHexString(info.protectionLevel) + "）"
        } catch (e: PackageManager.NameNotFoundException) {
            "系统里查不到这个权限的定义（可能只写在近场包内部）"
        } catch (e: Exception) {
            "权限信息读取失败（" + e.javaClass.simpleName + "）"
        }
        val granted = try {
            context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        } catch (e: Exception) {
            false
        }
        val self = if (granted) "本应用已有" else "本应用没有"
        val requested = try {
            val mine = pm.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
            val list = mine.requestedPermissions
            if (list != null && list.contains(permission)) "，清单里已声明" else "，清单里也没声明"
        } catch (e: Exception) {
            ""
        }
        return permission + "（" + declared + "；" + self + requested + "）"
    }

    private fun protectionName(level: Int): String {
        val base = when (level and PROTECTION_MASK_BASE) {
            0 -> "normal"
            1 -> "dangerous"
            2 -> "signature"
            3 -> "signatureOrSystem"
            4 -> "internal"
            else -> "0x" + Integer.toHexString(level and PROTECTION_MASK_BASE)
        }
        val flags = ArrayList<String>(4)
        if (level and FLAG_SYSTEM != 0) flags += "system"
        if (level and FLAG_VENDOR_PRIVILEGED != 0) flags += "vendorPrivileged"
        if (level and FLAG_DEVELOPMENT != 0) flags += "development"
        if (level and FLAG_APPOP != 0) flags += "appop"
        if (level and FLAG_PRE23 != 0) flags += "pre23"
        if (level and FLAG_INSTALLER != 0) flags += "installer"
        if (level and FLAG_VERIFIER != 0) flags += "verifier"
        if (level and FLAG_PREINSTALLED != 0) flags += "preinstalled"
        if (level and FLAG_SETUP != 0) flags += "setup"
        if (level and FLAG_INSTANT != 0) flags += "instant"
        if (level and FLAG_EPHEMERAL != 0) flags += "ephemeral"
        if (level and FLAG_INCIDENT != 0) flags += "incident"
        if (level and FLAG_RUNTIME != 0) flags += "runtime"
        if (level and FLAG_OEM != 0) flags += "oem"
        return if (flags.isEmpty()) base else base + "|" + flags.joinToString("|")
    }

    /** 两家签名摘要前 16 位；signature 级权限能不能拿到看这个。 */
    private fun compareSigner(pm: PackageManager, mine: String, other: String): String {
        val a = signerDigest(pm, mine)
        val b = signerDigest(pm, other)
        if (a == null || b == null) {
            return "读不到（本应用 " + (a ?: "无") + "，近场包 " + (b ?: "无") + "）"
        }
        return "本应用 " + a + "，近场包 " + b + "，" + if (a == b) "相同" else "不同"
    }

    @Suppress("DEPRECATION")
    private fun signerDigest(pm: PackageManager, pkg: String): String? = try {
        val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES)
        val sigs = info.signatures
        if (sigs == null || sigs.isEmpty()) null else sigs.joinToString(",") { sha256(it.toByteArray()).take(16) }
    } catch (e: Exception) {
        null
    }

    private fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val builder = StringBuilder(digest.size * 2)
        for (byte in digest) builder.append(String.format("%02x", byte))
        return builder.toString()
    }

    private fun verdict(pm: PackageManager, context: Context, permission: String?): String {
        if (permission == null || permission.isBlank()) {
            return "服务没声明权限，被拒原因另有出处（看 shell 段与运行日志）"
        }
        val level = try {
            pm.getPermissionInfo(permission, 0).protectionLevel
        } catch (e: Exception) {
            return "权限定义查不到，看 shell 段"
        }
        val base = level and PROTECTION_MASK_BASE
        val granted = try {
            context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        } catch (e: Exception) {
            false
        }
        return when {
            base == 2 || base == 3 ->
                "signature/privileged 级：第三方签名申请也拿不到，NearbySocket 正路走不通"
            granted ->
                "已有该权限仍被拒：另有前置校验（businessId 白名单或调用方身份校验）"
            base == 0 || base == 1 ->
                "normal/dangerous 级：声明并申请该权限后可以再试 NearbySocket 正路"
            else -> "级别未知（0x" + Integer.toHexString(level) + "），看 shell 段"
        }
    }

    fun bindOnce(context: Context): String {
        val app = context.applicationContext
        val intent = Intent(NEARBY_ACTION).setComponent(ComponentName(NEARBY_PACKAGE, NEARBY_SERVICE))
        val latch = CountDownLatch(1)
        val outcome = AtomicReference("没有回调（" + BIND_TIMEOUT_MILLIS + "ms 超时，通常是被服务端拒绝）")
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
            return "被拒绝（SecurityException: " + e.message + "）"
        } catch (e: Exception) {
            return "抛异常（" + e.javaClass.simpleName + ": " + e.message + "）"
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
        "读取失败（" + e.javaClass.simpleName + "）"
    }

    /**
     * 用本机 ADB（只连 127.0.0.1:5555）导 dumpsys：不弹授权框，拿不到就如实写原因。
     * 只读命令，不改任何设置。
     */
    fun shellEvidence(context: Context): String {
        val app = context.applicationContext
        val shell = LocalAdbShell(app, "HiCar-NearbyProbe")
        val command = "echo '== packages =='; pm list packages | grep -i nearby; " +
            "echo '== perms =='; pm list permissions -f 2>/dev/null | grep -i -A1 nearby; " +
            "echo '== dump =='; dumpsys package " + NEARBY_PACKAGE + " | grep -iE " +
            "'NearbyService|permission|protectionLevel|exported' | head -n 120"
        val out = try {
            shell.output(command, ask = false)
        } catch (e: Exception) {
            return "执行异常（" + e.javaClass.simpleName + ": " + e.message + "）"
        }
        if (out == null || out.isBlank()) {
            val reason = shell.lastFailure?.name ?: "无输出"
            return "取不到（" + reason + "）"
        }
        val trimmed = out.trim()
        return if (trimmed.length <= DUMP_LIMIT) trimmed else
            trimmed.take(DUMP_LIMIT) + "\n…（超过 " + DUMP_LIMIT + " 字符已截断）"
    }
}
