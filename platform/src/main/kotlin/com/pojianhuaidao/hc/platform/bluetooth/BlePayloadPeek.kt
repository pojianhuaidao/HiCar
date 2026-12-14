package com.pojianhuaidao.hc.platform.bluetooth

import com.pojianhuaidao.hc.core.common.identity.HostIdentity
import com.pojianhuaidao.hc.core.nearby.BleAdvertisement
import com.pojianhuaidao.hc.core.nearby.NearbySession

/**
 * 0.3.23：诊断用工具。把当前 BLE 广播载荷取成十六进制，并按对端解析逻辑回读车型标识，
 * 再把经典通道（USB/无线发现用的 carInfo）真实生成一遍，分别取两条通道对外声称的
 * modelId / subModelId，用来证明两条通道同源、没有谁各自拆字符串拆歪。
 */
object BlePayloadPeek {

    /** 诊断时用的占位地址与端口：只为把 carInfo 完整生成出来，不参与实际连接。 */
    private const val PROBE_HOST_IP = "192.168.66.100"
    private const val PROBE_PORT = 8888

    fun payloadHex(host: HostIdentity, sequence: Int = 0): String =
        hex(BleAdvertisement.payload(host, sequence))

    fun readBackModelIds(host: HostIdentity, sequence: Int = 0): String {
        val ids = BleAdvertisement.readModelIds(BleAdvertisement.payload(host, sequence))
            ?: return "载荷回读失败（长度或标签不符，说明广播载荷本身已经不对）"
        return "回读 modelId=${ids.modelId}，subModelId=${ids.subModelId}"
    }

    /**
     * 经典通道的发现标识：按真实逻辑生成 carInfo（BLE 之外的另一个入口），再把其中
     * 车型编号（tag 0x01，3 字节）与子编号（tag 0x02，1 字节）抠出来。
     *
     * 这里是按 carInfo 的公开布局遍历 TLV，不依赖 nearby 模块的 internal 类型。
     */
    fun classicDiscoveryIds(host: HostIdentity): String {
        val data = runCatching { NearbySession.carInfo(host, null, PROBE_HOST_IP, PROBE_PORT) }
            .getOrElse { return "carInfo 生成失败：${it.message ?: it::class.simpleName}" }
        val model = tlv(data, 0x01)
            ?: return "carInfo 里找不到车型编号（长度 ${data.size} 字节，布局可能变了）"
        val sub = tlv(data, 0x02) ?: return "carInfo 里找不到子编号（长度 ${data.size} 字节，布局可能变了）"
        return "车型编号=${hex(model)}，子编号=${hex(sub)}（carInfo ${data.size} 字节）"
    }

    /** 在 carInfo 的 TLV 区里取指定 tag 的值；找不到或长度异常返回 null。 */
    private fun tlv(data: ByteArray, want: Int): ByteArray? {
        // "hwnearby"(8) + 总长(2) + 固定头(9) 之后才是 TLV。
        var i = 8 + 2 + 9
        while (i + 1 < data.size) {
            val tag = data[i].toInt() and 0xFF
            val len = data[i + 1].toInt() and 0xFF
            val start = i + 2
            if (start + len > data.size) return null
            if (tag == want) return data.copyOfRange(start, start + len)
            i = start + len
        }
        return null
    }

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
}
