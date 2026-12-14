package com.pojianhuaidao.hc.connection

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import com.pojianhuaidao.hc.platform.media.DisplayRefreshRate
import java.io.File
import java.net.NetworkInterface
import java.util.Locale

/** 从系统读车机的蓝牙地址和屏幕参数。 */
internal object DeviceInfo {
    private const val TAG = "HiCar-Bluetooth"

    /** 读到过一次就记下来：这次所有办法都读不到时接着用上次的，免得身份地址变来变去。 */
    private const val CACHE_FILE = "hicar-bluetooth-address"
    private const val CACHE_KEY = "address"

    private const val ANDROID_12 = 31
    private const val ANDROID_13 = 33

    /**
     * 各车机放蓝牙地址的系统属性，按顺序试。第一个是原来就支持的 `persist.sys.bt_addr`；
     * 后面几个是常见车机把出厂地址写在 boot / vendor 属性里的情况；最后一段是 FYT/SYU 平台
     * （宏普达 7870 这类车机）自己的命名空间——这台机器上蓝牙由 MCU 管，地址多半在 `sys.lsecbt.*`、
     * `persist.syu.*`、`persist.fyt.*` 里，AOSP 那套属性名在整机镜像里是零命中。
     *
     * 这份清单只求「常见名字先试」，真正保证不漏的是 [enumeratedPropertyAddress] 的全量枚举。
     */
    private val ADDRESS_PROPERTIES = listOf(
        BluetoothAddressPolicy.SYSTEM_PROPERTY_KEY,
        "ro.boot.btmacaddr",
        "persist.service.bdroid.bdaddr",
        "ro.vendor.bt.bdaddr",
        "ro.bt.bdaddr",
        "sys.lsecbt.mac",
        "ro.lsec.bt.mac",
        "persist.syu.bt.mac",
        "persist.fyt.bt_mac",
        "ro.vendor.btmacaddr",
        "persist.vendor.btmacaddr",
        "persist.bluetooth.bdaddr",
    )

    /** `getprop` 一次调用的超时：车机开机初期属性服务可能很慢，但不能把界面卡住。 */
    private const val GETPROP_TIMEOUT_MS = 200L

    /** 读本机（车机）蓝牙地址，读不到返回 null；所有办法都读不到时退回上次读到的值。详见 [localBluetoothAddressChoice]。 */
    fun localBluetoothAddress(context: Context): String? = localBluetoothAddressChoice(context).address

    /**
     * 读本机（车机）蓝牙地址，并说明是从哪儿读到的（界面按这个显示来源）。
     *
     * 按可靠性从高到低：
     * 1. **车机自己写的地址文件**：`bt.bdaddr_path` 这类属性指向的文件（宏普达 7870 是 `/mnt/vendor/btmac.txt`，
     *    读不到再试 `/data/btmac.txt`、vendor / odm 上那几个常见位置）。这是 vendor 的蓝牙 HAL 开机时用的
     *    那一份，就是车机的出厂地址。
     * 2. **系统属性**（`persist.sys.bt_addr`、`ro.boot.btmacaddr`、`sys.lsecbt.*` 等，见 [ADDRESS_PROPERTIES]）。
     * 3. **全量属性枚举**：不知道车机把地址写进哪个属性名时，扫一遍 `getprop` 的全部属性，按 key 语义择优。
     *    这一级是专治「属性名猜不到」的：FYT/SYU 平台的 `sys.lsecbt.*` / `persist.syu.bt*` 不用预先知道名字。
     * 4. **蓝牙适配器**：安卓 11（30）及以下 `getAddress()` 还给真地址；安卓 12（31）起公开接口只给占位值，
     *    只能走 Secure 设置、系统内部接口（安卓 13 上 `getIdentityAddress()`）；再不行看网卡。
     * 5. 上次读到的值（缓存）。
     *
     * 每个候选地址都要过 [BluetoothAddressPolicy.normalize]（挡掉占位、格式不对）。「本地管理」位为 1 的地址
     * 不再被否决——车机地址是厂商写死的，这一位不代表它是随机地址——只在多处候选择优时排后面。
     */
    fun localBluetoothAddressChoice(context: Context): BluetoothChoice {
        btmacFileAddress()?.let { return BluetoothChoice(remember(context, it), BluetoothSource.BTMAC_FILE) }
        val sdk = Build.VERSION.SDK_INT
        if (sdk < ANDROID_12) {
            probe("蓝牙适配器（公开接口）") { publicAdapterAddress() }
                ?.let { return BluetoothChoice(remember(context, it), BluetoothSource.ADAPTER) }
        }
        probe("系统属性") { propertyAddress() }
            ?.let { return BluetoothChoice(remember(context, it), BluetoothSource.SYSTEM_PROPERTY) }
        probe("系统属性（全量枚举）") { enumeratedPropertyAddress() }
            ?.let { return BluetoothChoice(remember(context, it), BluetoothSource.SYSTEM_PROPERTY) }
        probe("Secure 设置") { secureAddress(context) }
            ?.let { return BluetoothChoice(remember(context, it), BluetoothSource.ADAPTER) }
        probe("蓝牙服务（内部接口）") { serviceAddress(sdk) }
            ?.let { return BluetoothChoice(remember(context, it), BluetoothSource.ADAPTER) }
        probe("网卡地址") { interfaceAddress() }
            ?.let { return BluetoothChoice(remember(context, it), BluetoothSource.ADAPTER) }
        cached(context)?.let { return BluetoothChoice(it, BluetoothSource.CACHE) }
        return BluetoothChoice(null, BluetoothSource.UNAVAILABLE)
    }

    /**
     * 车机自己写在文件里的出厂蓝牙地址：先看 `bt.bdaddr_path` 这类属性指向的路径，再试 [BluetoothAddressPolicy.BTMAC_FILES]。
     * 文件里一般就一行地址。读不到（没有权限、文件不在、内容是占位值）返回 null，交给后面的办法。
     */
    private fun btmacFileAddress(): String? {
        val paths = LinkedHashSet<String>()
        for (key in BluetoothAddressPolicy.BTMAC_FILE_PROPERTY_KEYS) {
            systemProperty(key)?.trim()?.takeIf { it.isNotEmpty() }?.let { paths.add(it) }
        }
        paths.addAll(BluetoothAddressPolicy.BTMAC_FILES)
        // 本地管理地址不再丢掉：先记下来，后面要是没有更「干净」的地址就用它。
        var localManaged: String? = null
        for (path in paths) {
            val text = try {
                val file = File(path)
                if (!file.isFile) {
                    Log.i(TAG, "取车机蓝牙地址：$path 不在，跳过")
                    continue
                }
                file.readText()
            } catch (e: SecurityException) {
                Log.i(TAG, "取车机蓝牙地址：没有权限读 $path，跳过")
                continue
            } catch (e: Exception) {
                Log.i(TAG, "取车机蓝牙地址：读 $path 失败（${e.javaClass.simpleName}），跳过")
                continue
            }
            val address = BluetoothAddressPolicy.parseAddressFile(text)
            if (address == null) {
                Log.i(TAG, "取车机蓝牙地址：$path 里没有能认的地址，跳过")
                continue
            }
            if (BluetoothAddressPolicy.isLocallyAdministered(address)) {
                Log.i(TAG, "取车机蓝牙地址：$path 里是本地管理地址（$address），排后面")
                if (localManaged == null) localManaged = address
                continue
            }
            Log.i(TAG, "取车机蓝牙地址：车机的蓝牙地址文件 $path 读到 $address")
            return address
        }
        localManaged?.let { Log.i(TAG, "取车机蓝牙地址：文件里只有本地管理地址，先用 $it") }
        return localManaged
    }

    /**
     * 读一个系统属性。
     *
     * 不再反射隐藏类 `android.os.SystemProperties`：安卓 9 起非公开接口受限，安卓 13 上非系统应用调它
     * 常常直接被拦，而原来的实现是静默吞异常 → 属性通道整条消失、日志里看不出任何东西。
     * 改成跑系统的 `/system/bin/getprop`，它对普通应用可执行、不要权限，属性在不在都如实返回。
     * 真读不到时这里会打日志（诊断盲区补上）。
     */
    private fun systemProperty(key: String): String? {
        val output = runGetprop(key)
        if (output == null) {
            Log.i(TAG, "取车机蓝牙地址：getprop $key 执行失败")
            return null
        }
        return output.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.takeIf { it.isNotEmpty() }
    }

    /**
     * 跑 `/system/bin/getprop`（不给参数时输出全部属性），带 [GETPROP_TIMEOUT_MS] 超时，超时就杀掉。
     * 起不来或超时返回 null。用工作线程 + join 超时是为了照顾 minSdk 23（`Process.waitFor(timeout)` 要 26）。
     */
    private fun runGetprop(vararg keys: String): String? {
        val process = try {
            ProcessBuilder(listOf("/system/bin/getprop") + keys).redirectErrorStream(true).start()
        } catch (e: Exception) {
            Log.i(TAG, "取车机蓝牙地址：起不了 getprop（${e.javaClass.simpleName}）")
            return null
        }
        val output = StringBuilder()
        val collector = Thread {
            try {
                process.inputStream.bufferedReader().use { reader -> output.append(reader.readText()) }
            } catch (e: Exception) {
                Log.i(TAG, "取车机蓝牙地址：读 getprop 输出失败（${e.javaClass.simpleName}）")
            }
        }
        collector.isDaemon = true
        collector.start()
        try {
            collector.join(GETPROP_TIMEOUT_MS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        val timedOut = collector.isAlive
        process.destroy()
        if (timedOut) {
            Log.i(TAG, "取车机蓝牙地址：getprop 超时（${GETPROP_TIMEOUT_MS}ms），按读不到处理")
            return null
        }
        return output.toString()
    }

    /** 全量 `getprop` 只跑一次：进程启动后第一次用到时读，结果一直用到进程结束。 */
    private val propertyDump: Map<String, String> by lazy { readPropertyDump() }

    /** `/system/bin/getprop` 的全量输出 → `key → value`。兼容 `[key]: [value]` 和 `key=value` 两种写法。 */
    private fun readPropertyDump(): Map<String, String> {
        val output = runGetprop() ?: return emptyMap()
        val dump = LinkedHashMap<String, String>()
        for (line in output.lineSequence()) {
            val text = line.trim()
            if (text.isEmpty()) continue
            val key: String
            val value: String
            if (text.startsWith("[") && text.contains("]: [")) {
                key = text.substringAfter('[').substringBefore(']')
                value = text.substringAfter("]: [").substringBeforeLast(']')
            } else {
                val separator = text.indexOf('=')
                if (separator <= 0) continue
                key = text.substring(0, separator).trim()
                value = text.substring(separator + 1).trim()
            }
            if (key.isNotEmpty()) dump[key] = value
        }
        Log.i(TAG, "取车机蓝牙地址：getprop 全量读到 ${dump.size} 条属性")
        return dump
    }

    /**
     * 不知道车机把地址写进哪个属性时，扫一遍全部属性：key 里带 bt / blue / bdaddr / lsec / syu / fyt，
     * 值是能认的地址。按 key 像「本机蓝牙地址」的程度排序（见 [BluetoothAddressPolicy.propertyKeyRank]），
     * 本地管理地址排后面。这样 `sys.lsecbt.mac`、`persist.syu.bt.mac` 之类不用预先知道名字也能命中。
     */
    private fun enumeratedPropertyAddress(): String? {
        val dump = propertyDump
        if (dump.isEmpty()) {
            Log.i(TAG, "取车机蓝牙地址：全量属性没读到，跳过枚举")
            return null
        }
        val candidates = dump.entries
            .mapNotNull { entry ->
                if (!BluetoothAddressPolicy.looksLikeAddressProperty(entry.key)) return@mapNotNull null
                val address = BluetoothAddressPolicy.normalize(entry.value) ?: return@mapNotNull null
                Log.i(TAG, "取车机蓝牙地址：属性 ${entry.key} 的值像地址（$address）")
                entry.key to address
            }
            .sortedWith(
                compareBy(
                    { BluetoothAddressPolicy.propertyKeyRank(it.first) },
                    { if (BluetoothAddressPolicy.isLocallyAdministered(it.second)) 1 else 0 },
                ),
            )
        val best = candidates.firstOrNull() ?: return null
        Log.i(TAG, "取车机蓝牙地址：全量枚举选中属性 ${best.first} → ${best.second}")
        return best.second
    }

    /** 跑一个候选来源：读、校验、记日志；不合格返回 null，让调用方试下一个。 */
    private inline fun probe(label: String, read: () -> String?): String? {
        val raw = try {
            read()
        } catch (e: SecurityException) {
            Log.i(TAG, "取车机蓝牙地址：$label 没有权限")
            null
        } catch (e: Exception) {
            Log.i(TAG, "取车机蓝牙地址：$label 失败（${e.javaClass.simpleName}）")
            null
        } ?: return null
        val address = BluetoothAddressPolicy.normalize(raw)
        if (address == null) {
            Log.i(TAG, "取车机蓝牙地址：$label 读到占位值或格式不对（$raw）")
            return null
        }
        if (BluetoothAddressPolicy.isLocallyAdministered(address)) {
            Log.i(TAG, "取车机蓝牙地址：$label 读到的是本地管理地址（$address），没有更干净的就用它")
        } else {
            Log.i(TAG, "取车机蓝牙地址：$label 读到 $address")
        }
        return address
    }

    private fun remember(context: Context, address: String): String {
        val prefs = context.applicationContext.getSharedPreferences(CACHE_FILE, Context.MODE_PRIVATE)
        if (prefs.getString(CACHE_KEY, null) != address) prefs.edit().putString(CACHE_KEY, address).apply()
        return address
    }

    private fun cached(context: Context): String? {
        val stored = context.applicationContext.getSharedPreferences(CACHE_FILE, Context.MODE_PRIVATE)
            .getString(CACHE_KEY, null) ?: return null
        val address = BluetoothAddressPolicy.normalize(stored) ?: return null
        Log.i(TAG, "取车机蓝牙地址：这次都读不到，用上次读到的 $address")
        return address
    }

    /**
     * 安卓 12 以下可用：`getAddress()` 直接给本机地址（没有蓝牙权限时抛 [SecurityException]，由 [probe] 接住）。
     */
    @SuppressLint("HardwareIds", "MissingPermission")
    private fun publicAdapterAddress(): String? = BluetoothAdapter.getDefaultAdapter()?.address

    /**
     * 读系统属性（[ADDRESS_PROPERTIES]），返回第一个有效的。逐个打日志：哪个属性没值、哪个值不能认，
     * 车机上 `adb logcat -s HiCar-Bluetooth:I` 就能直接看出断在哪一级。
     */
    private fun propertyAddress(): String? {
        for (key in ADDRESS_PROPERTIES) {
            val value = systemProperty(key)?.trim()
            if (value.isNullOrEmpty()) {
                Log.i(TAG, "取车机蓝牙地址：系统属性 $key 没有值，跳过")
                continue
            }
            val address = BluetoothAddressPolicy.normalize(value)
            if (address == null) {
                Log.i(TAG, "取车机蓝牙地址：系统属性 $key 是占位值或格式不对（$value），跳过")
                continue
            }
            Log.i(TAG, "取车机蓝牙地址：系统属性 $key 读到 $address")
            return address
        }
        return null
    }

    /**
     * 部分车机把地址写进 `Settings.Secure.bluetooth_address`（安卓 6 起基本没人写这个键了），
     * 读不到再看 `Settings.Global` 里的同名键——个别车机改的是后者。
     */
    @Suppress("DEPRECATION")
    private fun secureAddress(context: Context): String? {
        val secure = Settings.Secure.getString(context.contentResolver, "bluetooth_address")
        if (!secure.isNullOrBlank()) return secure
        val global = Settings.Global.getString(context.contentResolver, "bluetooth_address")
        if (!global.isNullOrBlank()) {
            Log.i(TAG, "取车机蓝牙地址：Settings.Global.bluetooth_address 有值")
            return global
        }
        return null
    }

    /**
     * 系统内部接口：`BluetoothAdapter.getService()` 拿到 `IBluetooth`，再回调一个取地址的方法。
     * 安卓 13（33）起 `getAddress()` 已经不在 `IBluetooth` 里，先试新的 `getIdentityAddress()`；都要求系统签名权限。
     */
    @SuppressLint("PrivateApi")
    private fun serviceAddress(sdk: Int): String? {
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return null
        val getService = BluetoothAdapter::class.java.getDeclaredMethod("getService")
        getService.isAccessible = true
        val service = getService.invoke(adapter) ?: return null
        val names = if (sdk >= ANDROID_13) listOf("getIdentityAddress", "getAddress") else listOf("getAddress")
        for (name in names) {
            val value = try {
                service.javaClass.getMethod(name).invoke(service) as? String
            } catch (e: NoSuchMethodException) {
                null
            }
            if (!value.isNullOrBlank()) return value
        }
        return null
    }

    /**
     * 蓝牙网卡的硬件地址（`NetworkInterface.hardwareAddress`）：蓝牙网络接口的 MAC 一般就是适配器地址。
     * 只认名字以 `bt` 开头的接口；随机地址会被 [probe] 的「本地管理位」检查挡掉。
     */
    private fun interfaceAddress(): String? {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        for (nic in interfaces) {
            val name = nic.name ?: continue
            if (!name.startsWith("bt")) continue
            val bytes = try {
                nic.hardwareAddress
            } catch (e: Exception) {
                null
            } ?: continue
            if (bytes.isEmpty()) continue
            val text = bytes.joinToString(":") { String.format(Locale.US, "%02X", it) }
            if (BluetoothAddressPolicy.normalize(text) != null) return text
        }
        return null
    }

    /**
     * 不带 Context 的读取（设置页展示、诊断日志用）：属性清单、全量属性枚举、`bt.bdaddr_path` 指向的文件，
     * 取第一个合格地址；读不到返回 null。带 Context 的场景请用 [localBluetoothAddress]，它还会读缓存和系统服务。
     */
    fun systemBluetoothAddress(): String? =
        BluetoothAddressPolicy.firstValid(ADDRESS_PROPERTIES.map { systemProperty(it) })
            ?: enumeratedPropertyAddress()
            ?: btmacFileAddress()

    /** 默认屏幕（车机主屏）的实际像素、DPI 和按刷新率算出的帧率。 */
    fun screen(context: Context): ScreenSpec {
        val display = (context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        val size = Point()
        if (display != null) {
            // getRealSize/getRealMetrics 在安卓 12 被标为过时（新接口要界面 Context），但仍然返回整块屏幕的实际像素，
            // 应用 Context 上也能用。
            @Suppress("DEPRECATION")
            display.getRealSize(size)
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
        }
        if (size.x <= 0 || size.y <= 0) {
            val fallback = context.resources.displayMetrics
            size.set(fallback.widthPixels, fallback.heightPixels)
            metrics.densityDpi = fallback.densityDpi
        }
        val dpi = if (metrics.densityDpi > 0) metrics.densityDpi else DisplayMetrics.DENSITY_DEFAULT
        return ScreenSpec(size.x, size.y, dpi, DisplayRefreshRate.declaredFps(context))
    }
}
