/*
 * 0.3.61：STS 服务端证明签名的「口径变体」。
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
 * 0.3.61 起变体按三位比特编码，正好覆盖 2（id 编码）× 2（拼接顺序）× 2（是否预哈希）= 8 种：
 *
 * | 变体 | id 编码 | 拼接顺序 | 签名对象        |
 * |------|---------|----------|-----------------|
 * | 0    | ASCII64 | self-first | 原文（0.3.60 现场口径） |
 * | 1    | raw32   | self-first | 原文            |
 * | 2    | ASCII64 | 公钥成对 | 原文            |
 * | 3    | raw32   | 公钥成对 | 原文            |
 * | 4    | ASCII64 | self-first | SHA-256        |
 * | 5    | raw32   | self-first | SHA-256        |
 * | 6    | ASCII64 | 公钥成对 | SHA-256         |
 * | 7    | raw32   | 公钥成对 | SHA-256         |
 *
 * 诊断里会写明本次用的是第几号变体（见 STS-START 日志行），拿到日志即可复盘。
 */
package com.pojianhuaidao.hc.core.auth.hichain

object StsProofVariants {

    /** 变体总数，[current] 按此取模轮换。 */
    const val COUNT = 8

    /** 本机 / 对端 authId 的 ASCII 十六进制长度（32 字节原始 id 的十六进制写法）。 */
    private const val ASCII_ID_LENGTH = 64

    /** 变体位：1 = 证明里的 id 解码成 32 字节二进制，0 = 保留 64 字节 ASCII 十六进制。 */
    private const val FLAG_BINARY_ID = 1

    /** 变体位：1 = 两个公钥成对在前（epk_self + epk_peer + id_self + id_peer）。 */
    private const val FLAG_PAIR_ORDER = 2

    /** 变体位：1 = 先对拼接串做 SHA-256 再签。 */
    private const val FLAG_SHA256 = 4

    /**
     * 历史口径（0.3.30 及以前）：SHA-256 + ASCII id + 官方顺序，等同变体 #4。
     *
     * 只在 `rawProof = false` 时使用——测试向量和离线复算走这条，生产一律走 [current]。
     */
    const val HISTORY = FLAG_SHA256

    /**
     * 当前使用的变体序号。由 app 层在读配置时写入、在手机拒绝后推进。
     * 允许任意线程读写：写只发生在一次连接收尾，读只在签名前。
     */
    @Volatile
    var current: Int = 0

    /**
     * 0.3.65：口径穷举期间为 true —— 手机以 17 拒掉本机证明时，认证层**不删**本机侧配对记录（只标待重配）。
     *
     * 12-23 07:32 现场日志暴露的死结：17 一回来就 `removePeer`，本机配对记录变 0 台；下一次连接手机
     * 仍按旧记录免码回连，本机却因为没有记录直接判 NotTrusted 收尾，于是变体只能停在第 0 套，
     * 每往下试一套都得人工重新 PIN 配对一次。穷举期间保留记录，下一趟仍是 TRUSTED_RECONNECT，
     * 才可能把 8 套口径真正走完。由 app 层在每次连接开始前按 [com.pojianhuaidao.hc.wireless.StsVariantStore]
     * 的穷举状态置位；穷举结束（跑通或 8 套全被拒）恢复 false，回到 0.3.22 起的「17 后作废记录」。
     */
    @Volatile
    var keepPairingRecordOnReject: Boolean = false

    /** 变体是否直接签拼接原文（false = 先 SHA-256 再签）。 */
    fun isRaw(variant: Int): Boolean = (variant and FLAG_SHA256) == 0

    /** 证明里 id 字段是否解码成二进制再拼（false = 保留 64 字节 ASCII 十六进制）。 */
    fun isBinaryId(variant: Int): Boolean = (variant and FLAG_BINARY_ID) != 0

    /** 证明里的拼接形态：true = `epk_self + id_self + epk_peer + id_peer`（官方口径），false = 公钥成对在前 `epk_self + epk_peer + id_self + id_peer`。 */
    fun isSelfFirst(variant: Int): Boolean = (variant and FLAG_PAIR_ORDER) == 0

    /**
     * 按变体决定 id 字段的字节表示。
     * [id] 是本机或对端的 64 字节 ASCII 十六进制 authId；已经是二进制（32 字节）的原样返回，
     * 免得调用方编码过一次后再被二次解码。
     */
    fun encodeId(id: ByteArray, variant: Int): ByteArray {
        if (!isBinaryId(variant)) return id
        if (id.size != ASCII_ID_LENGTH) return id
        val bytes = decodeHex(String(id, Charsets.US_ASCII).trim(), ASCII_ID_LENGTH / 2) ?: return id
        return bytes
    }

    /** 按变体拼出待签名的证明原文（id 由本函数按变体编码，调用方传原始 authId 即可）。 */
    fun buildProof(
        selfEphemeralPublic: ByteArray,
        selfId: ByteArray,
        peerEphemeralPublic: ByteArray,
        peerId: ByteArray,
        variant: Int,
        selfFirst: Boolean = isSelfFirst(variant),
    ): ByteArray {
        val self = encodeId(selfId, variant)
        val peer = encodeId(peerId, variant)
        return if (selfFirst) {
            selfEphemeralPublic + self + peerEphemeralPublic + peer
        } else {
            selfEphemeralPublic + peerEphemeralPublic + self + peer
        }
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
