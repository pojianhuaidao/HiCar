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
 * 0.3.67 补一族：上面 8 套的拼接形态全按「本机（车机）在前」，而官方实现是两端共用一个拼装
 * 函数（peer 在前、self 在后）。本机做服务端时 peer 是手机，于是真正的原文应是
 * `epk_phone + id_phone + epk_car + id_car`——原 8 套一套都没覆盖到。新增变体：
 *
 * | 变体 | id 编码 | 拼接顺序 | 签名对象 |
 * |------|---------|----------|----------|
 * | 8    | ASCII64 | peer-first | 原文   |
 * | 9    | raw32   | peer-first | 原文   |
 * | 12   | ASCII64 | peer-first | SHA-256 |
 * | 13   | raw32   | peer-first | SHA-256 |
 *
 * （编号 8 起多占一位 [FLAG_PEER_FIRST]，所以 peer-first 的 SHA-256 两套落在 12/13；10/11 含
 * 「公钥成对」位但被 peer-first 覆盖，是空号，不进穷举表。）
 *
 * 推进顺序见 [ORDER]：0,1,2,3,8,9,4,5,6,7,12,13。
 *
 * 诊断里会写明本次用的是第几号变体（见 STS-START 日志行），拿到日志即可复盘。
 */
package com.pojianhuaidao.hc.core.auth.hichain

import com.pojianhuaidao.hc.core.auth.AuthCompatFlags

object StsProofVariants {

    /**
     * 变体**编号上界**（不是穷举套数，穷举套数看 [SWEEP]）。
     *
     * 0.3.61 的 8 套只覆盖「本机在前」的两种拼接；0.3.66 现场日志证明 #0/#1/#2 都被 17 拒，
     * 而 #3 之后的套数因为「拨号前读不到手机蓝牙名」被就地放弃，从没跑过。0.3.67 补上
     * **对端在前**这一族（见 [FLAG_PEER_FIRST]，编号 8/9/12/13），并把最可能的套数排到穷举最前面。
     * 读盘校验用 [isKnown]，别再拿本值当循环上界。
     */
    const val COUNT = 14

    /** 本机 / 对端 authId 的 ASCII 十六进制长度（32 字节原始 id 的十六进制写法）。 */
    private const val ASCII_ID_LENGTH = 64

    /** 变体位：1 = 证明里的 id 解码成 32 字节二进制，0 = 保留 64 字节 ASCII 十六进制。 */
    private const val FLAG_BINARY_ID = 1

    /** 变体位：1 = 两个公钥成对在前（epk_self + epk_peer + id_self + id_peer）。 */
    private const val FLAG_PAIR_ORDER = 2

    /** 变体位：1 = 先对拼接串做 SHA-256 再签。 */
    private const val FLAG_SHA256 = 4

    /**
     * 0.3.67 变体位：1 = 对端在前（`epk_peer + id_peer + epk_self + id_self`）。
     *
     * 为什么补这一族：官方 hichain 两端的证明原文是同一个函数拼的——`generate_sts_response_sign`
     * 里固定「peer 在前、self 在后」。本机做服务端时 peer 就是手机，所以按官方实现，服务端应答
     * 应当拼成 `epk_phone + id_phone + epk_car + id_car`；而 0.3.61 的 8 套全是「本机（车机）在前」，
     * 恰好把官方这一族漏掉了。置此位时 [FLAG_PAIR_ORDER] 不再生效。
     */
    private const val FLAG_PEER_FIRST = 8

    /**
     * 历史口径（0.3.30 及以前）：SHA-256 + ASCII id + 官方顺序，等同变体 #4。
     *
     * 只在 `rawProof = false` 时使用——测试向量和离线复算走这条，生产一律走 [current]。
     */
    const val HISTORY = FLAG_SHA256

    /**
     * 0.3.67：穷举推进顺序。
     *
     * 前四格是 0.3.61 的已验证套数（#0 是 0.3.60 现场口径，绝不退化），接着立刻插进对端在前那两套
     * （#8/#9，最可能被手机接受的口径），再回填剩下的「公钥成对」与 SHA-256 组合。
     * 现场从已存值继续推进：存量 #3 的下一格就是 #8，被拒一次即可试到 peer-first。
     */
    private val ORDER = intArrayOf(0, 1, 2, 3, 8, 9, 4, 5, 6, 7, 12, 13)

    /** 一轮穷举总共要试几套（= [ORDER] 长度，0.3.67 起 12）。 */
    val SWEEP: Int = ORDER.size

    /**
     * 0.3.71：固定口径（测试包用）。>= 0 时本机只用这一套口径，[current] 永远返回它、
     * 被手机 17 拒了也不推进，并且恒定保住本机配对记录（见 [keepPairingRecordOnReject]）。
     *
     * 为什么要有它：12 套口径靠车机自己一趟趟穷举，现场每趟都要等手机自己连上来，
     * 4 轮被动上限、17 冷却、记录作废这些收尾条件一叠加，常常一轮只试到一两套就被收口，
     * 车主守着车机测半小时还测不完。改成「一套口径一个包」后，车主装一个测一个，
     * 每个包只负责一套，17 当场就是结论，不用等自动推进。
     *
     * 由 app 层在启动时从 BuildConfig.STS_VARIANT 注入（-1 = 不固定，走穷举）。
     */
    @Volatile
    var forced: Int = -1

    /** 是否固定口径测试包。 */
    val isFixed: Boolean get() = forced >= 0

    /**
     * 0.3.73：是否按一轮 12 套口径自动穷举（手机 17 拒一次换一格）。
     *
     * 默认关。12 套已经被 0.3.71 的十二个固定口径包逐个证伪，车上再自动重拨只会把测试轮次烧掉，
     * 还会把证据搅混——这次要验的是「手机重配后，配对写入的 authId 与回连时报文里的 authId 是否同形」，
     * 中途自动换口径，17 到底该记在哪一套头上就说不清了。
     *
     * 关掉后口径钉在 [ANCHOR_VARIANT]（0.3.60 现场口径）；17 回来就是结论：不推进、不自动重拨、
     * 不作废本机配对记录，车主可以连着免码回连几趟取证。
     *
     * 单测用 `-Dhicar.stsSweep=true` 打开，穷举推进逻辑照旧可回归。
     */
    @Volatile
    var sweepEnabled: Boolean = System.getProperty("hicar.stsSweep", "false").toBoolean()

    /**
     * 0.3.73：口径是否已经钉死——固定口径测试包，或穷举关闭，任一成立。
     *
     * 钉死时的统一行为：口径不推进、17 不触发自动重拨、配对记录不作废。
     */
    val pinned: Boolean get() = isFixed || !sweepEnabled

    /** 0.3.73：关掉穷举时使用的锚点口径——变体 0，即 0.3.60 现场口径。 */
    const val ANCHOR_VARIANT = 0

    /**
     * 当前使用的变体序号。由 app 层在读配置时写入、在手机拒绝后推进。
     * 允许任意线程读写：写只发生在一次连接收尾，读只在签名前。
     *
     * 固定口径时（[isFixed]）读到的永远是 [forced]，写进来的值不影响它——
     * 这样 [com.pojianhuaidao.hc.wireless.StsVariantStore] 的读写盘逻辑不必为测试包分叉。
     */
    @Volatile
    var current: Int = 0
        get() = if (forced >= 0) forced else field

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

    /** 证明里的拼接形态：true = `epk_self + id_self + epk_peer + id_peer`，false = 公钥成对在前 `epk_self + epk_peer + id_self + id_peer`。置了 [FLAG_PEER_FIRST] 时本函数无意义。 */
    fun isSelfFirst(variant: Int): Boolean = (variant and FLAG_PAIR_ORDER) == 0

    /** 0.3.67：证明里是否对端在前（`epk_peer + id_peer + epk_self + id_self`）。 */
    fun isPeerFirst(variant: Int): Boolean = (variant and FLAG_PEER_FIRST) != 0

    /** 这个编号是不是穷举表里真会用到的组合（读盘校验用，别用 `0 until COUNT`，10/11 是没用上的空号）。 */
    fun isKnown(variant: Int): Boolean = ORDER.contains(variant)

    /**
     * 按变体决定 id 字段的字节表示。
     * [id] 是本机或对端的 64 字节 ASCII 十六进制 authId；已经是二进制（32 字节）的原样返回，
     * 免得调用方编码过一次后再被二次解码。
     */
    fun encodeId(id: ByteArray, variant: Int): ByteArray {
        // 0.3.72：报文里的 authId 已统一按线上形态（二进制 32 字节）下发，证明里的 id 必须与之同形。
        // 手机是拿「报文里那个 authId」去拼它自己的验证原文的，两边编码不一致，报文修对了也照样 17。
        // 因此 [AuthCompatFlags.authIdWireBinary] 打开时，所有变体都按二进制拼 id，
        // 变体只剩「拼接顺序 × 是否预哈希」两个维度在轮换（12 套里两两等价，不影响定位，只是多试一遍）。
        if (!isBinaryId(variant) && !AuthCompatFlags.authIdWireBinary) return id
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
        return when {
            isPeerFirst(variant) -> peerEphemeralPublic + peer + selfEphemeralPublic + self
            selfFirst -> selfEphemeralPublic + self + peerEphemeralPublic + peer
            else -> selfEphemeralPublic + peerEphemeralPublic + self + peer
        }
    }

    /** 诊断用的口径描述。 */
    fun describe(variant: Int): String =
        "#$variant(" +
            (if (isRaw(variant)) "raw" else "sha256") + "," +
            (if (isBinaryId(variant)) "id=bin" else "id=ascii") + "," +
            orderName(variant) + ")"

    /** 拼接形态的诊断名。 */
    private fun orderName(variant: Int): String = when {
        isPeerFirst(variant) -> "peer-first"
        isSelfFirst(variant) -> "self-first"
        else -> "self-epk-pair"
    }

    /**
     * 下一个变体序号（按 [ORDER] 推进；[variant] 不在表内就回到第一格）。
     *
     * 不能用 `(variant + 1) % COUNT`：0.3.67 起序号不再连续（peer-first 占 8..11），
     * 直接取模会跳到没定义的组合。
     */
    fun next(variant: Int): Int {
        val at = ORDER.indexOf(variant)
        return if (at < 0 || at == ORDER.size - 1) ORDER[0] else ORDER[at + 1]
    }
}
