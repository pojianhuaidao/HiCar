package io.github.gcbond.openhc.connection

import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import io.github.gcbond.openhc.platform.log.Log
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 车机对手机「自报的名字」只在这里定一次。
 *
 * 车上同时存在两套蓝牙名字，来源不同：
 *  1. 蓝牙适配器名（`BluetoothAdapter.getName()`，即系统设置里的蓝牙名）—— 方案商写的是型号串，
 *     例如 `uis7870sc_2h10_nosec`；
 *  2. 固件出厂名 —— 蓝牙控制器广播、手机扫描列表里看到的那个，例如 `HUAWEI HiCar`，
 *     通常挂在系统属性上（`bluetooth.device.default_name` 一类）。
 *
 * 0.3.38 把「适配器名优先」当成统一口径，结果手机端的记录名变成了型号串，与车主在手机上看到的
 * 名字对不上。0.3.40 改回「出厂名优先」：
 *  - 系统属性里有像车机名的值（含 HiCar / HUAWEI）就用它；
 *  - 没有就用身份资产里的名字（手机端习惯看到的那个）；
 *  - 型号串只在两者都拿不到时兜底，且会在日志里标明是兜底。
 *
 * 二维码 `devicename`、握手应答 `CAR_BRAND`、会话里 101 设备信息与 102 服务声明都取这里的值，
 * 四个出口同源，扫一个名、连上另一个名的情况不会再出现。
 */
internal object CarName {

    private const val TAG = "HiCar-CarName"

    /** 一次 `getprop` 的兜底等待：属性服务偶尔慢，但不能卡住连接。 */
    private const val GETPROP_TIMEOUT_MS = 700L

    /** 各方案商把出厂蓝牙名挂的位置，按常见程度排；命中哪个用哪个。 */
    private val NAME_PROPERTIES = listOf(
        "bluetooth.device.default_name",
        "ro.bluetooth.name",
        "ro.bluetooth.default_name",
        "ro.bluetooth.device_name",
        "persist.bluetooth.name",
        "persist.vendor.bluetooth.name",
        "vendor.bluetooth.name",
        "persist.sys.bt.name",
        "ro.bt.device.name",
        "persist.sys.bd.name",
        "bluetooth.name",
    )

    /**
     * 手机端该看到的名字：出厂名 > 身份资产名 > 适配器名。
     *
     * [identityName] 是身份资产里的 `host.deviceName`（车机出厂标定名），拿不到传 null。
     * [adapter] 是蓝牙适配器，读不到传 null（没权限或没蓝牙）。
     */
    fun forPhone(context: Context, adapter: BluetoothAdapter?, identityName: String?): String? {
        val picked = pick(context, adapter, identityName)
        Log.i(TAG, "车机名：用「${picked.name ?: "空"}」，来源=${picked.source}；候选=" + picked.facts.joinToString("；") { "${it.first}=${it.second}" })
        return picked.name
    }

    /** 诊断导出用：各路候选的实际值，方便车主对着手机核对。 */
    fun candidates(context: Context, adapter: BluetoothAdapter?, identityName: String?): List<Pair<String, String>> =
        pick(context, adapter, identityName).let { picked ->
            picked.facts + listOf("最终采用" to "${picked.name ?: "空"}（来源：${picked.source}）")
        }

    private data class Picked(val name: String?, val source: String, val facts: List<Pair<String, String>>)

    private fun pick(context: Context, adapter: BluetoothAdapter?, identityName: String?): Picked {
        val dump = propertyDump()
        val facts = ArrayList<Pair<String, String>>()

        // 1. 明确挂在出厂名属性上的值：只认像车机名的（含 HiCar / HUAWEI），别的属性值可能是乱码。
        val namedProps = NAME_PROPERTIES.mapNotNull { key ->
            val value = dump[key]?.trim()
            if (value.isNullOrEmpty()) null else key to value
        }
        namedProps.forEach { (key, value) -> facts += key to value }
        namedProps.firstOrNull { looksLikeCarName(it.second) }?.let { (key, value) ->
            return Picked(value, "系统属性 $key", facts)
        }

        // 2. OEM 自建的属性名（`ro.fyt.*` 这类），key 里带 bt/bluetooth 且带 name，值像车机名才算。
        val otherProps = dump.entries
            .filter { (key, _) -> !NAME_PROPERTIES.contains(key) && isNameKey(key) }
            .map { it.key to it.value.trim() }
            .filter { it.second.isNotEmpty() }
        otherProps.take(8).forEach { (key, value) -> facts += key to value }
        otherProps.firstOrNull { looksLikeCarName(it.second) }?.let { (key, value) ->
            return Picked(value, "系统属性 $key", facts)
        }

        // 3. 身份资产里的名字：车机出厂标定的那个，手机端历来看到的就是它。
        val identity = identityName?.trim()?.takeIf { it.isNotEmpty() }
        if (identity != null) {
            facts += "身份资产 deviceName" to identity
            return Picked(identity, "身份资产", facts)
        }

        // 4. 适配器名兜底：多数车机这是方案商型号串，车主在手机上不认这个名字。
        val adapterValue = adapterName(context, adapter)
        if (adapterValue != null) {
            val note = if (looksLikeModelCode(adapterValue)) "型号串兜底" else "蓝牙适配器兜底"
            facts += "蓝牙适配器名" to adapterValue
            return Picked(adapterValue, note, facts)
        }

        facts += "蓝牙适配器名" to "（读不到）"
        return Picked(null, "读不到（上层退回身份资产）", facts)
    }

    /** 系统的「附近设备」权限：安卓 12 起读蓝牙名要它。 */
    @android.annotation.SuppressLint("MissingPermission")
    private fun adapterName(context: Context, adapter: BluetoothAdapter?): String? {
        if (adapter == null) return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val granted = ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) return null
        }
        return runCatching { adapter.name }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
    }

    /** `HUAWEI HiCar`、`Huawei Hicar`、`HUAWEI. HiCar` 都算；只有这两家字样才算「像车机名」。 */
    private fun looksLikeCarName(value: String): Boolean {
        val flat = value.replace(" ", "").replace(".", "").replace("-", "").replace("_", "").lowercase(Locale.US)
        return flat.contains("hicar") || flat.contains("huawei")
    }

    /** `uis7870sc_2h10_nosec` 这种方案商型号串。 */
    private fun looksLikeModelCode(value: String): Boolean {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return false
        val onlyCode = trimmed.all { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' }
        if (!onlyCode) return false
        val lower = trimmed.lowercase(Locale.US)
        return lower.contains("uis") || lower.contains("_sc") || lower.contains("7870") || lower.contains("_2h")
    }

    private fun isNameKey(key: String): Boolean {
        val lower = key.lowercase(Locale.US)
        val bluetoothish = lower.contains("bluetooth") || lower.startsWith("ro.bt") || lower.contains(".bt.")
        return bluetoothish && lower.contains("name")
    }

    /**
     * 全量 `getprop` → `key → value`，进程里只跑一次。
     *
     * 不用反射隐藏类 `android.os.SystemProperties`（安卓 9 起非公开接口受限），改用系统的
     * `/system/bin/getprop`：普通应用可执行、不要权限。
     */
    @Volatile
    private var cached: DumpCache? = null

    private class DumpCache(val value: Map<String, String>)

    private fun propertyDump(): Map<String, String> {
        cached?.let { return it.value }
        synchronized(this) {
            cached?.let { return it.value }
            val dump = readPropertyDump()
            cached = DumpCache(dump)
            return dump
        }
    }

    private fun readPropertyDump(): Map<String, String> {
        val output = runGetprop() ?: return emptyMap()
        val dump = LinkedHashMap<String, String>()
        output.lineSequence().forEach { line ->
            val text = line.trim()
            if (text.isEmpty()) return@forEach
            val key: String
            val value: String
            if (text.startsWith("[") && text.contains("]: [")) {
                val close = text.indexOf("]: [")
                key = text.substring(1, close)
                value = text.substring(close + 4, text.length - 1)
            } else {
                val separator = text.indexOf('=')
                if (separator <= 0) return@forEach
                key = text.substring(0, separator)
                value = text.substring(separator + 1)
            }
            dump[key] = value
        }
        return dump
    }

    /** 跑 `/system/bin/getprop`（不给参数就是全量），带超时，超时就杀掉。 */
    private fun runGetprop(): String? {
        val process = try {
            ProcessBuilder(listOf("/system/bin/getprop")).redirectErrorStream(true).start()
        } catch (e: Exception) {
            Log.i(TAG, "车机名：起不了 getprop（${e.javaClass.simpleName}）")
            return null
        }
        val output = StringBuilder()
        val collector = Thread {
            try {
                process.inputStream.bufferedReader().use { reader ->
                    val buffer = CharArray(8192)
                    while (true) {
                        val read = reader.read(buffer)
                        if (read <= 0) break
                        output.append(buffer, 0, read)
                    }
                }
            } catch (_: Exception) {
                // 进程被超时杀掉时会抛，按已读到的算
            }
        }
        collector.isDaemon = true
        collector.start()
        collector.join(GETPROP_TIMEOUT_MS)
        if (collector.isAlive) {
            runCatching { process.destroy() }
            collector.join(TimeUnit.MILLISECONDS.toMillis(200))
            Log.i(TAG, "车机名：getprop 超时（${GETPROP_TIMEOUT_MS}ms），按读到的算")
        }
        return runCatching { output.toString() }.getOrNull()
    }
}
