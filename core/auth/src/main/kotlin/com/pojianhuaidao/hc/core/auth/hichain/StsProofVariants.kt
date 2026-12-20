/*
 * 0.3.62：STS 服务端证明签名的「口径变体」。
 *
 * 背景：免码回连时手机以 `0x8080 / errorCode=17` 拒绝本机证明。本机按官方 hichain
 * `generate_sts_response_sign` 的口径（字段顺序 epk_self + id_self + epk_peer + id_peer、
 * 直接签原文、id 用 64 字节 ASCII 十六进制）签名，且离线自验通过，手机仍拒。
 * 官方实现只确认了「顺序 + 原文直签」，id 的编码（ASCII 还是二进制）与是否需要预哈希
 * 在不同分支实现里出现过差异，只看日志无法判定手机按哪一套验。
 *
 * 所以把签名口径做成可轮换的变体：手机每拒一次（17），上层就把 [current] 推进一格
 * 并持久化，下一次连接自动换一套口径再试。任一套口径让手机会话跑起来后，上层把它锁定，
 * 之后固定使用。这样不用手机侧日志也能定位到手机真正接受的口径。
 *
 * 诊断里会写明本次用的是第几号变体（见 [authStartResponse] 的日志行），拿到日志即可复盘。
 */
package com.pojianhuaidao.hc.core.auth.hichain

object StsProofVariants {

    /** 变体总数，[current] 按此取模轮换。 */
    const val COUNT = 6

    /**
     * 历史口径（0.3.30 及以前）：先对 `epk_self + id_self + epk_peer + id_peer` 做 SHA-256 再签。
     *
     * 只在 `rawProof = false` 时使用——测试向量和离线复算走这条，生产一律走 [current]。
     */
    const val HISTORY = 1

    /**
     * 当前使用的变体序号。由 app 层在读配置时写入、在手机拒绝后推进。
     * 允许任意线程读写：写只发生在一次连接收尾，读只在签名前。
     */
    @Volatile
    var current: Int = 0

    /** 变体是否直接签拼接原文（false = 先 SHA-256 再签）。 */
    fun isRaw(variant: Int): Boolean = when (variant) {
        1, 4 -> false
        else -> true
    }

    /** 证明里 id 字段是否解码成二进制再拼（false = 保留 64 字节 ASCII 十六进制）。 */
    fun isBinaryId(variant: Int): Boolean = variant == 3 || variant == 4 || variant == 5

    /** 证明里的拼接形态：true = `epk_self + id_self + epk_peer + id_peer`（官方口径），false = 公钥成对在前 `epk_self + epk_peer + id_self + id_peer`。 */
    fun isSelfFirst(variant: Int): Boolean = variant != 2 && variant != 5

    /**
     * 按变体决定 id 字段的字节表示。
     * [id] 是本机或对端的 64 字节 ASCII 十六进制 authId。
     */
    fun encodeId(id: ByteArray, variant: Int): ByteArray {
        if (!isBinaryId(variant)) return id
        val bytes = decodeHex(String(id, Charsets.US_ASCII).trim(), id.size) ?: return id
        return bytes
    }

    /** 按变体拼出待签名的证明原文。 */
    fun buildProof(
        selfEphemeralPublic: ByteArray,
        selfId: ByteArray,
        peerEphemeralPublic: ByteArray,
        peerId: ByteArray,
        variant: Int,
        selfFirst: Boolean = isSelfFirst(variant),
    ): ByteArray = if (selfFirst) {
        selfEphemeralPublic + selfId + peerEphemeralPublic + peerId
    } else {
        selfEphemeralPublic + peerEphemeralPublic + selfId + peerId
    }

    /** 诊断用的口径描述。 */
    fun describe(variant: Int): String =
        "#$variant(" +
            (if (isRaw(variant)) "raw" else "sha256") + "," +
            (if (isBinaryId(variant)) "id=bin" else "id=ascii") + "," +
            (if (isSelfFirst(variant)) "self-first" else "self-epk-pair") + ")"

    /** 下一个变体序号（轮换用）。 */
    fun next(variant: Int): Int = (variant + 1) % COUNT
}

