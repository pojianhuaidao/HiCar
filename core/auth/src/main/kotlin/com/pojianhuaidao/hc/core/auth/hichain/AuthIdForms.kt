package com.pojianhuaidao.hc.core.auth.hichain

/**
 * 0.3.72：authId 的两种字节形态——**十六进制文本（64 字节 ASCII）** 与 **二进制（32 字节）**。
 *
 * 为什么必须显式区分（本轮 17 的根因）：
 * 手机侧的 authId 在报文里一律以 64 位十六进制字符串出现，hichain 内部换算成 32 字节二进制去查对端记录
 * （手机日志 `AuthMetaGetPeerMetaNodeIdByPeerAuthId# not found by authId` 就是按 32 字节的键查不到）。
 * 本机以前用 `config.peerAuthId.toByteArray(US_ASCII)` 把那一串十六进制**当成 64 个字符**当键：
 *
 * - 交换阶段（0x0003 EXCHANGE）解析出来的 `authId` 走 `requireHex`，是**解码后的 32 字节**，配对就是按这个 32 字节落库的；
 * - 免码门禁（`findPeer` / `pairingVerifiedAt` / `isReconnectPending`）、STS 证明里的 `id_peer`、
 *   失败后 `removePeer` 用的却是 64 字节 ASCII。
 *
 * 于是同一台手机在本机手里有**两把不同的键**：配对时写 32 字节，回连时按 64 字节查——查不到，门禁永远不放行；
 * 即便放行，STS 证明里 `id_peer` 拼成 64 字节，手机按 32 字节算，验签必然不过（`0x8080 / errorCode=17`）。
 *
 * 本对象只做形态换算与形态无关比较，不改变任何 authId 的语义值。
 */
object AuthIdForms {

    /** 十六进制文本形态的长度：32 字节 authId 写成十六进制是 64 个字符。 */
    const val HEX_LENGTH = 64

    /** 二进制形态的长度。 */
    const val BINARY_LENGTH = 32

    /**
     * 线上（协议/存储主键）形态：十六进制文本一律换算成二进制。
     *
     * 长度不是 64、或含非十六进制字符的 authId（历史遗留 / 第三方取值）原样返回，不做猜测性转换。
     */
    fun toWire(id: ByteArray): ByteArray {
        if (id.size != HEX_LENGTH) return id.copyOf()
        val out = ByteArray(BINARY_LENGTH)
        for (i in 0 until BINARY_LENGTH) {
            val hi = hexValue(id[i * 2])
            val lo = hexValue(id[i * 2 + 1])
            if (hi < 0 || lo < 0) return id.copyOf()
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    /** 字符串入口：先按 ASCII 取字节再换算。 */
    fun toWire(id: String): ByteArray = toWire(id.toByteArray(Charsets.US_ASCII))

    /** 是否是「64 位十六进制文本」形态。 */
    fun isHexText(id: ByteArray): Boolean =
        id.size == HEX_LENGTH && id.all { hexValue(it) >= 0 }

    /** 是否是二进制形态。 */
    fun isBinary(id: ByteArray): Boolean = id.size == BINARY_LENGTH

    /**
     * 形态无关的相等判断：先比原字节，不同再把两侧都换算到线上形态比一次。
     *
     * 用于兼容 0.3.71 及以前落库的旧记录——那些记录的键可能是 ASCII 形态，不能因为换形态就全部作废。
     */
    fun sameId(a: ByteArray, b: ByteArray): Boolean {
        if (a.contentEquals(b)) return true
        return toWire(a).contentEquals(toWire(b))
    }

    /** 诊断用的形态描述，例如 `bin(32B)` / `hex(64B)`。 */
    fun describe(id: ByteArray): String = when {
        isHexText(id) -> "hex(64B)"
        isBinary(id) -> "bin(32B)"
        else -> "raw(${id.size}B)"
    }

    /** 诊断用的可读文本：十六进制文本形态原样输出，二进制形态转成大写十六进制。 */
    fun toText(id: ByteArray): String = when {
        isHexText(id) -> String(id, Charsets.US_ASCII)
        else -> buildString(id.size * 2) {
            for (b in id) {
                val v = b.toInt() and 0xFF
                append(HEX_DIGITS[v ushr 4])
                append(HEX_DIGITS[v and 0x0F])
            }
        }
    }

    private fun hexValue(b: Byte): Int {
        val v = b.toInt() and 0xFF
        return when (v) {
            in 0x30..0x39 -> v - 0x30
            in 0x41..0x46 -> v - 0x41 + 10
            in 0x61..0x66 -> v - 0x61 + 10
            else -> -1
        }
    }

    private val HEX_DIGITS = "0123456789ABCDEF".toCharArray()
}