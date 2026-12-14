package com.pojianhuaidao.hc.connection

import com.pojianhuaidao.hc.core.common.identity.BluetoothAddress
import java.util.Locale

/** 车机蓝牙地址是从哪儿读到的。 */
enum class BluetoothSource {
    /** 车机把出厂地址写在文件里：`bt.bdaddr_path` 属性指向的 `/mnt/vendor/btmac.txt`，读不到再读 `/data/btmac.txt`。 */
    BTMAC_FILE,

    /** 车机系统属性（`persist.sys.bt_addr`、`ro.boot.btmacaddr` 等）。 */
    SYSTEM_PROPERTY,

    /** 蓝牙适配器：公开的 `getAddress()`、Secure 设置、内部服务、网卡地址。 */
    ADAPTER,

    /** 这次都读不到，用的是上次读到的值。 */
    CACHE,

    /** 车主在设置里手填的地址（有线连接才允许，无线一律用真实读到的地址）。 */
    MANUAL,

    /** 都没有：按取不到处理（线上发 `02:00:00:00:00:00`，设备 ID 按退化规则算），有线照样能连。 */
    UNAVAILABLE,
}

/**
 * 选定的车机蓝牙地址。[address] 是大写、冒号分隔的文本；取不到时为 null。
 *
 * 地址一律自动读，界面不给车主填：地址参与 carInfo、控制通道握手、认证身份和设备信息里的本机标识，
 * 填错了手机就把车机当成另一台车，扫码、回连、认证全对不上。
 */
data class BluetoothChoice(val address: String?, val source: BluetoothSource)

/**
 * 车机蓝牙地址怎么定。纯逻辑。
 *
 * 安卓 6.0 起普通应用读不到本机蓝牙地址（系统只给 `02:00:00:00:00:00`），所以按可靠性从高到低逐级试：
 * 车机自己写在文件里的出厂地址 → 系统属性 → 蓝牙适配器（公开接口、Secure 设置、内部服务、网卡）→ 上次读到的值。
 * 详见 [DeviceInfo]。
 */
object BluetoothAddressPolicy {
    const val SYSTEM_PROPERTY_KEY = "persist.sys.bt_addr"

    /**
     * 车机把「蓝牙地址文件」的路径写在哪个属性里。宏普达 7870（安卓 13）上是 `bt.bdaddr_path`：
     * vendor 的蓝牙 HAL 开机时读它指向的文件，把里面的地址当成车机蓝牙地址。
     */
    val BTMAC_FILE_PROPERTY_KEYS = listOf(
        "bt.bdaddr_path",
        "persist.vendor.bt.bdaddr_path",
        "ro.vendor.bt.bdaddr_path",
        "ro.bt.bdaddr_path",
        "vendor.bt.bdaddr_path",
        "persist.vendor.bt.bdaddr",
    )

    /**
     * 拿不到属性（或被系统拦了）时按顺序试的默认位置：前两个和 AOSP 蓝牙栈的目的地一致，
     * 后面几个是 vendor / odm 分区上放出厂地址的常见位置。
     */
    val BTMAC_FILES = listOf(
        "/mnt/vendor/btmac.txt",
        "/data/btmac.txt",
        "/vendor/btmac.txt",
        "/odm/etc/btmac.txt",
        "/data/vendor/bt/btmac.txt",
        "/mnt/vendor/persist/btmac.txt",
    )

    /** 全 0、全 F：属性没初始化或读错了。 */
    private val INVALID = setOf("00:00:00:00:00:00", "FF:FF:FF:FF:FF:FF", BluetoothAddress.UNAVAILABLE)

    /** 按优先级从候选中挑第一个能用的；都不行时返回 [BluetoothSource.UNAVAILABLE]。 */
    fun firstUsable(vararg candidates: BluetoothChoice?): BluetoothChoice {
        for (candidate in candidates) {
            val raw = candidate?.address ?: continue
            val address = normalize(raw) ?: continue
            return BluetoothChoice(address, candidate.source)
        }
        return BluetoothChoice(null, BluetoothSource.UNAVAILABLE)
    }

    /** 文本里出现的蓝牙地址：6 组两位十六进制，用 `:` 或 `-` 隔开，前后不能紧贴别的十六进制字符。 */
    private val MAC_IN_TEXT = Regex("(?i)(?<![0-9a-f])[0-9a-f]{2}(?:[:-][0-9a-f]{2}){5}(?![0-9a-f])")

    /**
     * 蓝牙地址文件的内容 → 地址。
     *
     * 不假设文件里只有一行纯地址：厂商常写成 `BTMAC=AA:BB:CC:DD:EE:FF`，也可能前面有注释、有二进制头、
     * 地址在第 2 行、或整个文件是 NVRAM dump。所以先按全文正则找第一个能认的地址；找不到再把每行当单值试
     * （兼容不带分隔的 12 位十六进制、`0x` 前缀、行尾 `#` 注释）。`\r\n` 和 UTF-8 BOM 一并兼容。
     * 认不出来返回 null。
     */
    fun parseAddressFile(text: String?): String? {
        val body = text?.removePrefix("\uFEFF").orEmpty()
        if (body.isBlank()) return null
        for (match in MAC_IN_TEXT.findAll(body)) {
            normalize(match.value)?.let { return it }
        }
        for (line in body.lineSequence()) {
            val token = line.substringBefore('#').substringBefore(';').trim()
            if (token.isEmpty()) continue
            normalize(token)?.let { return it }
            normalize(token.removePrefix("0x").removePrefix("0X"))?.let { return it }
        }
        return null
    }

    /**
     * 第一个字节的「本地管理」位为 1：这类地址一般是软件编出来的（网卡随机地址）。
     *
     * 但车机的出厂地址是厂商写死的，这一位为 1 并不代表它是假的，所以**不再用它否决候选**，
     * 只在多个候选择优时把这类地址排后面（见 [propertyKeyRank] 的调用方）。
     */
    fun isLocallyAdministered(address: String): Boolean =
        BluetoothAddress.parse(address)[0].toInt() and 0x02 != 0

    /** 全量枚举系统属性时，只看 key 里带这些词的项。 */
    private val ADDRESS_PROPERTY_HINTS = Regex("(?i)bt|blue|bdaddr|lsec|syu|fyt")

    /** 属性名是否可能放的是蓝牙地址（全量枚举的第一步筛选）。 */
    fun looksLikeAddressProperty(key: String): Boolean = ADDRESS_PROPERTY_HINTS.containsMatchIn(key)

    /**
     * 属性名像「本机蓝牙地址」的程度，越小越像，同级再按值是否本地管理地址排。
     *
     * 这么排序是为了不用预先知道具体属性名：宏普达 7870（FYT/SYU 平台）上很可能是 `sys.lsecbt.*` /
     * `persist.syu.bt*`，AOSP 上则是 `bt.bdaddr_path` 那一套。
     */
    fun propertyKeyRank(key: String): Int {
        val lower = key.lowercase(Locale.US)
        return when {
            "btmac" in lower || "bdaddr" in lower -> 0
            lower.endsWith(".mac") || lower.endsWith("_mac") || lower.endsWith(".macaddr") -> 1
            ("bt" in lower || "blue" in lower) && "addr" in lower -> 2
            "lsec" in lower || "syu" in lower || "fyt" in lower -> 3
            else -> 4
        }
    }

    /**
     * 整理成 `AA:BB:CC:DD:EE:FF`：接受冒号或 `-` 分隔、大小写，也接受不带分隔的 12 位十六进制；
     * 前后空白去掉。格式不对，或是全 0、全 F、`02:00:00:00:00:00` 这类占位值，返回 null。
     */
    fun normalize(text: String?): String? {
        val trimmed = text?.trim() ?: return null
        val withSeparators = if (trimmed.length == 12 && trimmed.all { it.isAsciiHex() }) {
            trimmed.chunked(2).joinToString(":")
        } else {
            trimmed
        }
        val bytes = try {
            BluetoothAddress.parse(withSeparators)
        } catch (e: IllegalArgumentException) {
            return null
        }
        val formatted = BluetoothAddress.format(bytes)
        return formatted.takeIf { it !in INVALID }
    }

    private fun Char.isAsciiHex() = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    /** 设置页展示用：按顺序读的几个系统属性。 */
    val SYSTEM_PROPERTY_KEYS = listOf(SYSTEM_PROPERTY_KEY, "persist.vehicle.bt.mac_addr")

    /** 一组候选值里第一个有效的地址（按 [normalize] 判定）；都无效返回 null。 */
    fun firstValid(values: List<String?>): String? = values.firstNotNullOfOrNull { normalize(it) }

    /**
     * 有线连接用的地址：手填优先，其次系统属性。
     * 有线走 USB，地址只影响身份标识，手填错了顶多是手机把车机当成另一台车，不会连不上，所以保留手填。
     */
    fun choose(systemProperty: String?, manual: String?): BluetoothChoice {
        normalize(manual)?.let { return BluetoothChoice(it, BluetoothSource.MANUAL) }
        normalize(systemProperty)?.let { return BluetoothChoice(it, BluetoothSource.SYSTEM_PROPERTY) }
        return BluetoothChoice(null, BluetoothSource.UNAVAILABLE)
    }

    /**
     * 无线连接用的地址：系统属性（或适配器、btmac 文件读到的）优先，手填次之。
     *
     * 与 [choose] 只差一处：**手填**的地址如果是「本地管理」地址（首字节 bit1 为 1，即 `x2` / `x6` / `xA` / `xE` 开头），
     * 一律不用。这类地址是软件随手编的，手机上照它去连车机不会有任何反应——二维码里带这种地址，表现就是扫了没反应、
     * 或者手机把车机当成一台不存在的设备。从系统里读到的地址即使是本地管理位也照用，那是适配器自己报的真值。
     */
    fun chooseForWireless(systemProperty: String?, manual: String?): BluetoothChoice {
        normalize(systemProperty)?.let { return BluetoothChoice(it, BluetoothSource.SYSTEM_PROPERTY) }
        normalize(manual)?.let { picked ->
            if (!runCatching { isLocallyAdministered(picked) }.getOrDefault(false)) {
                return BluetoothChoice(picked, BluetoothSource.MANUAL)
            }
        }
        return BluetoothChoice(null, BluetoothSource.UNAVAILABLE)
    }
}
