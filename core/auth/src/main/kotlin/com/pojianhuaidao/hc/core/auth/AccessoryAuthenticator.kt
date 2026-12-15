package com.pojianhuaidao.hc.core.auth

import com.pojianhuaidao.hc.core.common.MalformedMessageException
import com.pojianhuaidao.hc.core.common.identity.AuthServiceIdentity

/**
 * 车机一侧（HC_ACCESSORY）的配对认证：喂入手机发来的一条原始认证消息（HiChain JSON，
 * 即 HiCar 外层 `oper_type=3` 的 `data`），返回要回发的消息和事件。
 *
 * 同一个实例只服务一次认证：首次连接走 6 位连接码（PAKE + 长期身份交换），
 * 再次连接走 STS 免码认证。成功或失败后实例进入终态，之后喂入的消息一律忽略（返回空列表）。
 *
 * 这里只定义接口；默认实现是 [KotlinAccessoryAuthenticator]，必要时可以换成别的实现（例如 NDK 版）。
 * 实现不做任何 I/O，不开线程，也不持有连接。
 */
interface AccessoryAuthenticator {
    /** 本机是否已有这台手机的长期信任记录（决定能否免码回连）。创建时确定。 */
    val peerTrusted: Boolean

    /**
     * 本机记着这台手机、但上次免码回连被它拒过（`Peer(17)` / `NotTrusted`），已标成「待重配」。
     *
     * 这种设备再按免码回连来必被拒（两边密钥已经对不上）：认证上按未信任处理，界面直接给二维码 + 连接码，
     * 让用户在手机上删掉本车机后重扫。记录本身不删，这样「已连接设备」里还看得见这台手机。
     */
    val peerReconnectPending: Boolean get() = false

    /** 是否已经得出结果（成功或失败）。 */
    val isFinished: Boolean

    /**
     * 处理一条手机发来的认证消息。
     *
     * @return 依次执行的动作：[AccessoryAction.Send] 要按顺序发给手机；最后可能跟一个
     *   [AccessoryAction.Succeeded] 或 [AccessoryAction.Failed]。
     * @throws MalformedMessageException 消息不是 JSON 对象或 `message` 不是整数（认证随即结束，不回包）。
     */
    @Throws(MalformedMessageException::class)
    fun onMessage(message: String): List<AccessoryAction>

    /**
     * 把待确认的配对记录写库。
     *
     * 时机是「手机已经把车机公钥存下来」之后：会话进入数据通道（主路径，见
     * `HiCarAuthSession.onDataChannelEntered`），或者手机回了 `AUTH_ACK`（`0x0012`）。
     * 光把认证子通道关掉不算——那时手机很可能还没存下车机公钥，写了就会出现「车机自认已配对、手机没有」，
     * 下次免码回连被手机以 errorCode=17 拒掉。
     *
     * @return 是否真的写了库（没算出配对结果、或写盘失败时为 false）。
     */
    fun confirmPairing(): Boolean = false

    /** 是否还记着一台「密钥交换完了、还没等到配对确认」的配对（关闭认证子通道时用来说明为什么没写库）。 */
    val hasPendingPairing: Boolean get() = false

    /**
     * 整条连接真的跑通了：手机进了数据通道、开始组网（有线是业务通道加密就绪）。
     *
     * 认证跑通只说明两边算出了同一把会话密钥，后面 P2P、投屏还可能失败，所以「待重配」标记不能在这之前清——
     * 清了界面上那句「先在手机上删掉这台车机再重配」会闪一下就没，用户抓不住。
     *
     * 0.3.24：这里**不再写**真机确认时间（verifiedAt）。实测这条链路上「进数据通道」紧跟写库发生
     * （同一秒内），等于「写完即视为已确认」，手机下次免码回连仍以 Peer(17) 拒掉，形成
     * 「写完→可信→被拒→回滚」的循环。确认时间改由 [noteFirstVideoFrame] 写。
     */
    fun noteFullyConnected() {}

    /**
     * 0.3.24：首帧视频真的解出来了（在 [noteFullyConnected] 之后、投屏画面已经建立）。
     *
     * 这是整条链路唯一「手机确实把车机当已配对设备、并且真把画面推上屏」的证据，只在这里
     * `markPairingVerified` 写 verifiedAt。PIN/扫码配对的那一次和之后的免码回连都适用。
     *
     * 置位处必须单独打一条日志「真机确认时间写入 verifiedAt=<epoch>」，与写库日志分点核对。
     *
     * @return 本次真正写进去的墙钟毫秒；本次会话已经写过、或落库失败时返回 null（调用方据此落日志）。
     */
    fun noteFirstVideoFrame(): Long? = null

    /**
     * 0.3.23：最近一次配对写库 / 回读 / 真机确认的人话细节，例如“写库后回读成功，公钥一致”
     * “首帧视频已建立，真机确认时间写入成功”。只用于日志与诊断自证，不参与认证判定。
     */
    val pairingDetail: String? get() = null
}

/** 创建认证器所需的参数。身份是 ASCII 原文（不做十六进制解码），每个 1～64 字节。 */
class AccessoryAuthConfig(
    /** 认证服务身份（来自身份资产），参与会话密钥推导和信任记录分区。 */
    val service: AuthServiceIdentity,
    /** 本机（车机）认证身份。 */
    val selfAuthId: String,
    /** 对端（手机）认证身份，取自手机握手消息。 */
    val peerAuthId: String,
    /** 本次首次配对用的连接码；为 null 表示不允许 PIN 配对（只接受免码回连）。 */
    pin: String?,
    /**
     * 0.3.26：authId 的设备派生前缀（56 位十六进制）。非 null 时本机 authId 不再等于 [selfAuthId]，
     * 而是「前缀 + 已落盘身份公钥指纹」（见 [LocalAuthId] 与 [TrustStore.ensureLocalIdentity]）。
     * null 表示沿用 0.3.25 的老规则（本机 authId 就是 [selfAuthId]），只给老调用点与测试用。
     */
    val authIdPrefix: String? = null,
    /**
     * 0.3.31：STS 证明签名口径。
     *
     * false = 历史口径：先 SHA-256(本端 epk || 本端 id || 对端 epk || 对端 id) 再 Ed25519 签名。
     * true  = 官方 hichain C 实现口径（`generate_sts_response_sign` 直接对拼接串做 Ed25519，
     *         ed25519 内部自带 SHA-512，不再额外预哈希）。
     *
     * 免码回连一直死在手机 0x8080 / errorCode=17（VERIFY_PROOF_FAILED），而首次配对（PAKE 路径，
     * 不含 STS 证明）每次都能成功、写库后立刻回连就 17——报错点恰好只在“服务端证明签名”这一步。
     * 生产按官方口径走 true；C 向量测试（accessory-vectors.json 由旧口径产出）显式传 false。
     */
    val stsRawProof: Boolean = false,
) {
    private val pinBytes: ByteArray? = pin?.toByteArray(Charsets.US_ASCII)

    init {
        requireAuthId(selfAuthId, "selfAuthId")
        requireAuthId(peerAuthId, "peerAuthId")
        if (authIdPrefix != null) {
            require(LocalAuthId.isValidPrefix(authIdPrefix)) {
                "authIdPrefix 必须是 ${LocalAuthId.DEVICE_PREFIX_LENGTH} 位十六进制，实际「$authIdPrefix」"
            }
        }
        require(service.packageName.toByteArray(Charsets.UTF_8).size <= MAX_SERVICE_FIELD_BYTES) { "packageName 过长" }
        require(service.serviceType.toByteArray(Charsets.UTF_8).size <= MAX_SERVICE_FIELD_BYTES) { "serviceType 过长" }
        if (pin != null) {
            require(pin.length in 1..MAX_PIN_BYTES && pin.all { it in ' '..'~' }) { "连接码必须是 1～16 个可打印 ASCII 字符" }
        }
    }

    /** 连接码的字节（ASCII）；调用方拿到的是副本。 */
    internal val pin: ByteArray? get() = pinBytes?.copyOf()

    val hasPin: Boolean get() = pinBytes != null

    override fun toString(): String = "AccessoryAuthConfig(hasPin=$hasPin)"

    companion object {
        const val MAX_AUTH_ID_BYTES = 64
        const val MAX_PIN_BYTES = 16
        const val MAX_SERVICE_FIELD_BYTES = 256

        internal fun requireAuthId(id: String, name: String) {
            require(id.length in 1..MAX_AUTH_ID_BYTES && id.all { it in ' '..'~' }) {
                "$name 必须是 1～64 个可打印 ASCII 字符"
            }
        }
    }
}

/** 按配置创建认证器。实现类自己决定信任库和随机数从哪来。 */
fun interface AccessoryAuthenticatorFactory {
    fun create(config: AccessoryAuthConfig): AccessoryAuthenticator
}

/** 认证器返回的动作，按顺序执行。 */
sealed class AccessoryAction {
    /** 发给手机的一条原始认证消息（HiChain JSON）。 */
    class Send(val message: String) : AccessoryAction() {
        override fun toString(): String = "Send(${message.length} 字符)"
    }

    /** 中间进度：[HcResult.KEY_AGREEMENT_PROCESSING] 或 [HcResult.KEY_AGREEMENT_END]，不代表认证完成。 */
    class Progress(val result: Int) : AccessoryAction() {
        override fun toString(): String = "Progress($result)"
    }

    /**
     * 认证成功。[sessionKey] 是协商出的会话密钥（长度按手机 0x0011 请求里的 `keyLength`，缺省 16 字节，取值 16～64），
     * 调用方用完应清零，不要写日志。
     */
    class Succeeded(val sessionKey: ByteArray) : AccessoryAction() {
        override fun toString(): String = "Succeeded(sessionKey=${sessionKey.size} 字节)"
    }

    /** 认证失败，实例进入终态。 */
    class Failed(val failure: AuthFailure) : AccessoryAction() {
        override fun toString(): String = "Failed($failure)"
    }
}

/** 认证失败的原因。 */
sealed class AuthFailure {
    /**
     * 本机按认证库规则判定失败。同一批动作里通常已给手机发了 0x8080 错误通知（错误码即 [error]）；
     * 个别情形不回包（车机收到不该收到的交换应答时；认证库在这里会崩溃）。
     */
    class Local(val error: HcError, val detail: String? = null) : AuthFailure() {
        override fun toString(): String = if (detail.isNullOrBlank()) {
            "Local(${error.name}=${error.code})"
        } else {
            "Local(${error.name}=${error.code})：$detail"
        }
    }

    /**
     * 手机发来 0x8080 错误通知，[errorCode] 原样保留。按协议不回包。
     *
     * [peerId] / [recordWrittenAt] / [reconnectPending] 是拒绝那一刻本机记录的状态（0.3.22 起带出来）：
     * 没有它们只能说「被拒了」，说不清「拒的是哪条记录、这条记录什么时候写下的、是不是本来就在待重配」，
     * 也就没法跟手机端 `KVStore Not found` 的时间点对齐。三者都可缺省，缺省时 [toString] 与旧版一致。
     */
    class Peer(
        val errorCode: Int,
        val peerId: String? = null,
        val recordWrittenAt: Long? = null,
        val reconnectPending: Boolean? = null,
        /** 0.3.23：这条配对记录的真机确认时间；null 表示只写过库、没被真机确认过 */
        val verifiedAt: Long? = null,
        /** 0.3.23：拒绝发生时信任库里的配对记录条数 */
        val recordCount: Int? = null,
        /**
         * 0.3.26：拒绝发生时**本机**当前使用的认证身份（64 位十六进制）与它的公钥指纹。
         *
         * 手机回 errorCode=17（[HcError.VERIFY_PROOF_FAILED]）只有两种可能：它按 authId 找错了车机公钥，
         * 或者本次 authData 签名/加密算错。只有把「本次 authId + 公钥指纹」打在拒绝点上，
         * 才能和手机端记下的 authId、导出头部看到的身份对上，一句话分清是哪一种。
         * 为空表示调用方没提供（老版本日志格式）。
         */
        val selfAuthId: String? = null,
        /** 0.3.26：本机长期身份公钥指纹（SHA-256 前 4 字节，8 位大写十六进制）；正常情况下等于 [selfAuthId] 后 8 位。 */
        val selfKeyFingerprint: String? = null,
        /**
         * 0.3.26：本次会话首次建立的长期身份是不是**新生成**的。
         *
         * 0.3.43 起语义收窄：本机身份只建一次、永不因认证失败重建，所以「刚换号」这一种情况已经不存在，
         * 这里恒等于「本次会话首次建出身份」（只可能发生在本机从没配过任何手机的那一次）。
         *
         * 是 → 手机上的旧公钥必然对不上，这是一次「必被拒」的会话，只能重新配对；
         * 否 → 身份早就落盘且此后没动过，被拒要往报文/手机侧记录查。
         */
        val selfIdentityNew: Boolean? = null,
        /**
         * 0.3.48：拒绝时本机是否已经把车机侧这条旧配对记录作废（真删掉）。
         *
         * 原厂 HiCar 的表现：手机删掉车机后，车机侧那条旧记录不再拦路，手机能立刻重新拿到验证码配对。
         * true 表示本条记录已删除（含待重配标记与配对时间戳）；false / null 表示没删成（写盘失败等），
         * 此时仍按旧做法只打「待重配」标记。
         */
        val recordRemoved: Boolean? = null,
    ) : AuthFailure() {
        override fun toString(): String {
            val extra = ArrayList<String>(8)
            peerId?.let { extra += "peer=$it" }
            recordWrittenAt?.let { extra += "记录写入时间=$it" }
            reconnectPending?.let { extra += "待重配=$it" }
            extra += if (verifiedAt == null) "真机确认时间=无" else "真机确认时间=$verifiedAt"
            recordCount?.let { extra += "信任库记录数=$it" }
            // 0.3.26：errorCode=17 的判定性诊断（本机 authId / 公钥指纹 / 身份是否本次新生）。
            selfAuthId?.let { extra += "本机authId=$it" }
            selfKeyFingerprint?.let { extra += "身份公钥指纹=$it" }
            selfIdentityNew?.let { extra += "本次新生身份=${if (it) "是" else "否"}" }
            recordRemoved?.let { extra += "旧记录已作废=${if (it) "是" else "否"}" }
            return if (extra.isEmpty()) "Peer($errorCode)" else "Peer($errorCode, ${extra.joinToString(", ")})"
        }
    }

    /** 手机要求免码回连，但本机没有它的长期信任记录。 */
    object NotTrusted : AuthFailure() {
        override fun toString(): String = "NotTrusted"
    }

    /** 握手声明的连接方式（`usb_connection`）和本会话的配置不一致：有线会话收到无线握手，或反过来。 */
    object UnsupportedConnection : AuthFailure() {
        override fun toString(): String = "UnsupportedConnection"
    }

    /** 认证还没结束，认证 TCP 就断了。[incompleteMessage] 表示断开时还留有半条消息。 */
    class ConnectionClosed(val incompleteMessage: Boolean) : AuthFailure() {
        override fun toString(): String = "ConnectionClosed(incompleteMessage=$incompleteMessage)"
    }
}

/**
 * 手机按旧记录免码回连、但两边存的对不上：[AuthFailure.NotTrusted]，或手机判定车机证明无效
 * （errorCode=[HcError.VERIFY_PROOF_FAILED]）。
 *
 * 这两种都只能靠「在手机上删掉这台车机、重新配对」解决：自动免密重连试多少次都是同一个结果，
 * 所以上层不要再自动重试，直接改成等扫码/输码。
 */
val AuthFailure.isStalePairingRejected: Boolean
    get() = this == AuthFailure.NotTrusted ||
        (this is AuthFailure.Peer && errorCode == HcError.VERIFY_PROOF_FAILED.code)

/**
 * 0.3.43：手机明确回了 `Peer(17)`（它按 authId 验不过本机这份证明）。
 *
 * 与 [isStalePairingRejected] 的区别：后者还包含 [AuthFailure.NotTrusted]（本机根本没这台手机的记录）。
 * 两种失败对上层是两件事：
 * - `NotTrusted`：本机没记录，重开扫码/输码就是正解，照旧退避重试；
 * - `Peer(17)`：本机有记录、手机那边不认，再自动撞只会被连拒，必须进冷却、等用户手动触发。
 */
val AuthFailure.isPeerProofRejected: Boolean
    get() = this is AuthFailure.Peer && errorCode == HcError.VERIFY_PROOF_FAILED.code
