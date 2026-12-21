package com.pojianhuaidao.hc.core.auth

import com.pojianhuaidao.hc.core.auth.hichain.CompactJson
import com.pojianhuaidao.hc.core.auth.hichain.parseJsonObject
import com.pojianhuaidao.hc.core.auth.hichain.exactString
import com.pojianhuaidao.hc.core.auth.hichain.strictInt
import com.pojianhuaidao.hc.core.common.MalformedMessageException
import com.pojianhuaidao.hc.core.common.identity.AuthServiceIdentity
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.security.SecureRandom

/**
 * 一条认证连接上的 HiCar 认证会话（外层 `oper_type` 消息）。
 *
 * 承载：手机在控制通道上请求为业务 19（标签 `hicarAuth`）新开一条连接，车机监听并回端口，手机连进来；
 * 有线时是一条 TCP，无线时是蓝牙上的一条 RFCOMM 子通道，上面的格式完全相同。
 * 之后这条连接上的字节全部交给本类（[feed]），本类返回要写回同一条连接的字节（[HiCarAuthAction.Send]）。
 * 消息格式：
 * - 手机 → 车机 `oper_type=1` 设备握手：`data` 是 JSON 字符串，内含 `deviceId`、`has_pin`、`usb_connection` 等；
 * - 车机 → 手机 `oper_type=1` 应答：`version, discover_type, oper_type, data` + `usb_connection`；
 *   有线首次配对再加 `pin_code`（6 位数字字符串），无线不带（手机从二维码或用户输入拿到连接码）；
 *   `data` 是车机信息（值全是字符串）的 JSON 文本；
 * - 双向 `oper_type=3`：`data` 是一条认证库消息（HiChain JSON）的文本，交给 [AccessoryAuthenticator]。
 *
 * 握手里的 `usb_connection` 必须和 [HiCarAuthConfig.usbConnection] 一致，否则按
 * [AuthFailure.UnsupportedConnection] 失败。
 *
 * 重发的设备握手：手机刚从免码回连改走输码时，会在约 150 ms 内把设备握手连发两遍、中间没有认证数据（2026-11 用户日志）。
 * 认证数据开始交换之前再来的握手，按新的一次重新应答（新建认证器，连接码沿用第一次的），一条连接上最多 [MAX_HANDSHAKES] 次；
 * 认证数据开始交换之后再来、次数超了、或者换了 deviceId，仍按协议错误结束。
 *
 * 发出的 JSON 是紧凑格式、按上面的键顺序，非 ASCII 字符原样输出（UTF-8）。
 * 不做 I/O、不开线程；非线程安全。会话结束（成功、失败或抛出异常）后，再喂入的数据一律忽略。
 */
class HiCarAuthSession(
    private val config: HiCarAuthConfig,
    private val authenticators: AccessoryAuthenticatorFactory,
    /** 只用来在配置没给连接码时生成连接码。 */
    private val random: SecureRandom,
    /**
     * 0.3.31：STS 证明签名口径，见 [AccessoryAuthConfig.stsRawProof]。
     * 默认 false 保持历史口径（C 向量与模拟手机桩都按它产出）；生产入口显式传 true。
     */
    private val stsRawProof: Boolean = false,
    /**
     * 0.3.48：手机按旧记录免码回连、却回了 `errorCode=17`（它那边已经把本机删了）时，是否自愈重配。
     *
     * 为 true 时不再当场判死：认证层已把车机侧那条旧记录作废，这里把会话恢复到「刚握手完、认证库还没建」，
     * 等手机在同一条连接上重发 `has_pin=true` 的握手改走输码（见类注释里的重发握手），用户就能重新配对。
     * 只在无线认证层开启；有线保持原状。
     */
    private val repairStalePairing: Boolean = false,
    /** 由握手内容决定回给手机的车机信息（例如车型、品牌、桌面能力），值都是字符串。 */
    private val deviceInfo: (PhoneHandshake) -> Map<String, String>,
) {
    private val framer = AuthJsonFramer()
    private var authenticator: AccessoryAuthenticator? = null
    private var handshake: PhoneHandshake? = null
    private var mode: AuthMode? = null

    /** 本轮已经处理过认证库消息（`oper_type=3`）：之后再来设备握手就是协议错误。 */
    private var hiChainSeen = false

    /** 这条连接上收到的设备握手次数（含重发）。 */
    private var handshakes = 0

    /**
     * 上次握手是「手机要求免码回连、本机没有它的配对记录」：应答帧已经回过，等它改走输码。
     * 为真时认证库没建，手机接着发认证数据按未信任结束（见 [onHiChain]）。
     */
    private var untrustedReconnect = false

    /** 配置没给连接码时第一次生成的连接码：重发握手时沿用，免得屏幕上显示的码变了。 */
    private var generatedPin: String? = null

    /**
     * 0.3.48：本次连接上已经做过几次「旧记录作废 + 等手机改走输码」的自愈。
     *
     * 手机真把车机删了的情况下，作废一次就该重配成功；连着两次还回 17，说明不是记录问题，
     * 再重置只会把连接拖成死循环，所以到 [MAX_STALE_REPAIRS] 就按原来的失败收尾。
     */
    private var staleRepairs = 0

    /**
     * 0.3.48：现在正处在「旧记录刚作废、认证器已拆、等手机重发 `has_pin=true` 握手」的窗口里。
     *
     * 窗口内若有跟 0x8080 同批到达的残余认证数据，按丢弃处理，不能走「未信任结束」把连接判死。
     */
    private var repairAwaitingHandshake = false

    var isFinished: Boolean = false
        private set

    /**
     * 认证真的成功了（交换阶段出了成功结果）。
     *
     * 和 [isFinished] 分开存：连接没跑完就被关掉也会置 [isFinished]，但那种不算数，不能拿它写配对记录。
     * 也不能用 [connectionClosed] 当“失败”判据——实机上手机就是先把认证子通道关掉、再来商量数据通道，
     * 关通道是正常流程的一部分。
     */
    private var succeeded: Boolean = false

    /** 认证 TCP 是否已经关掉：关了就不会再有数据，晚到的 ACK 也不认。 */
    private var connectionClosed: Boolean = false

    /**
     * 喂入认证 TCP 上收到的字节（可以是任意切分）。
     *
     * @return 按顺序执行的动作。
     * @throws MalformedMessageException 对端数据不合法（分帧、JSON、字段类型或消息顺序不对）。会话随即结束。
     */
    @Throws(MalformedMessageException::class)
    fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): List<HiCarAuthAction> {
        if (connectionClosed) return emptyList()
        if (isFinished) {
            // 会话已经出结果，但手机还可能补一条晚到的 ACK（0x0012）：这是配对确认的快路径（主路径是
            // 会话跑进数据通道，见 [onDataChannelEntered]），别丢。
            if (authenticator?.hasPendingPairing != true) return emptyList()
            return try {
                framer.feed(bytes, offset, length).flatMap { onLateAck(it) }
            } catch (e: MalformedMessageException) {
                emptyList()
            }
        }
        try {
            val actions = ArrayList<HiCarAuthAction>()
            for (message in framer.feed(bytes, offset, length)) {
                if (isFinished) {
                    // 交换阶段就出成功结果了，手机随后还可能补一条 ACK（0x0012）：当配对确认的快路径处理，
                    // 主路径是会话跑进数据通道，别丢。
                    if (authenticator?.hasPendingPairing == true) actions += onLateAck(message)
                    break
                }
                actions += onJsonMessage(message)
            }
            return actions
        } catch (e: MalformedMessageException) {
            isFinished = true
            throw e
        }
    }

    /**
     * 认证 TCP 被关闭时调用。
     *
     * 会话还没跑完就关掉按失败处理。认证已经跑完的关闭**不算**配对确认，也不算失败：手机把认证子通道关掉时，
     * 可能还没把车机公钥存下来（实测这种情况下一次免码回连会被手机以 errorCode=17 拒掉）。
     * 配对记录写不写库不看这条子通道关不关，而看会话有没有跑进数据通道，见 [onDataChannelEntered]；
     * 这里只把「还挂着一台没确认的配对」说出来，方便排查。
     */
    fun onConnectionClosed(): List<HiCarAuthAction> {
        connectionClosed = true
        val auth = authenticator
        if (isFinished) {
            if (auth != null && !framer.hasPendingData && auth.hasPendingPairing) {
                return listOf(
                    HiCarAuthAction.Note(
                        "配对记录还没写：写库之后还没被真机确认过，本次会话已结束。" +
                            "请在手机上删除本车机后重新扫码或输码，走一次完整配对。",
                    ),
                )
            }
            return emptyList()
        }
        isFinished = true
        // 没跑完的会话不写库：手机那边很可能没存下车机公钥，写了下次免码回连就会被手机以 errorCode=17 拒掉。
        return listOf(HiCarAuthAction.Failed(AuthFailure.ConnectionClosed(framer.hasPendingData)))
    }

    /**
     * 会话已经跑进数据通道（手机认可车机给的数据通道、开始组网）：到这一步这次配对才算成立，写库。
     *
     * 为什么不再死等 AUTH_ACK（0x0012）：2026-12-09 的实机日志里，手机把认证子通道一关就当认证完成，
     * 全过程一条 0x0012 都没发过（PIN 配对那次统计收到 0x0012 是 0 次）。0.3.17 卡死在这个条件上，
     * 配对记录从不落库，下一次免码回连被自己那句「没有配对过的手机」拦死。改用数据通道这个更强的信号：
     * 手机愿意跟车机组网，说明它已经把车机公钥存下来了。
     *
     * 防护照旧：认证没成功（[succeeded] 为假，含没跑完就被关掉）、或者会话根本没进数据通道（没人调这个方法）
     * 时一律不写库，免得出现「车机自认已配对、手机没存」的下一次 Peer(17)。注意**不能**再拿
     * [connectionClosed] 当前置条件：手机关掉认证子通道之后才谈数据通道，那样等于又把路堵死。
     */
    fun onDataChannelEntered(): List<HiCarAuthAction> {
        val auth = authenticator ?: return emptyList()
        if (!succeeded) return emptyList()
        val actions = ArrayList<HiCarAuthAction>(1)
        if (auth.hasPendingPairing) {
            val confirmed = auth.confirmPairing()
            // 0.3.23：把回读公钥 / 写库结果的人话细节一并落到日志里，便于自证
            val detail = auth.pairingDetail
            actions += if (confirmed) {
                HiCarAuthAction.Note("配对记录已写入" + (detail?.let { "（$it）" } ?: ""))
            } else {
                HiCarAuthAction.Note("配对记录没写入" + (detail?.let { "（$it）" } ?: ""))
            }
        }
        // 这次是完整成功的（免码回连也一样）：「待重配」标记到这里才清，见 [AccessoryAuthenticator.noteFullyConnected]。
        auth.noteFullyConnected()
        return actions
    }

    /**
     * 0.3.24：首帧视频真的解出来了（会话层 `ReceiverSession` 收到第一帧时从这里转进来）。
     *
     * 真机确认时间（verifiedAt）只在这一步写：0.3.23 把它写在了 `onDataChannelEntered()` 的写库流程里，
     * 实机日志里 verifiedAt 比 `PhoneConnected`、`VideoStarted` 还早，等于「记录刚写库就自认已被真机确认」，
     * 下一次免码回连照样被手机按 Peer(17) 拒掉。
     *
     * @return 本次真正写进去的墙钟毫秒；本次会话已经写过、或落库失败时返回 null（调用方据此落日志）。
     */
    @Synchronized
    fun onFirstVideoFrame(): Long? = authenticator?.noteFirstVideoFrame()

    /** 认证业务消息（`oper_type=3`）里的一条认证库消息，成功后晚到的那条 ACK 走这里。 */
    private fun onLateAck(text: String): List<HiCarAuthAction> {
        val auth = authenticator ?: return emptyList()
        val data = try {
            val root = parseJsonObject(text, "认证外层消息")
            if (root["oper_type"].strictInt() == OPER_HANDSHAKE) return emptyList()
            root.exactString("data") ?: return emptyList()
        } catch (e: MalformedMessageException) {
            return emptyList()
        }
        val actions = ArrayList<HiCarAuthAction>(2)
        val fed = try {
            auth.onMessage(data)
        } catch (e: MalformedMessageException) {
            emptyList()
        }
        for (action in fed) {
            if (action is AccessoryAction.Failed) {
                actions += HiCarAuthAction.Note("手机晚到的 AUTH_ACK（0x0012）没能写进配对记录：${action.failure}")
                actions += HiCarAuthAction.Failed(action.failure)
            }
        }
        if (actions.isEmpty() && !auth.hasPendingPairing) {
            actions += HiCarAuthAction.Note("手机回 AUTH_ACK（0x0012）：本次配对确认，配对记录已写入")
        }
        return actions
    }

    /** 处理一条完整的外层 JSON 消息。 */
    internal fun onJsonMessage(text: String): List<HiCarAuthAction> {
        val root = parseJsonObject(text, "认证外层消息")
        val operType = root["oper_type"].strictInt() ?: throw MalformedMessageException("缺少整数 oper_type")
        val data = root.exactString("data") ?: throw MalformedMessageException("缺少字符串 data")
        val actions = ArrayList<HiCarAuthAction>(3)
        if (AuthCompatFlags.forensicLogging) {
            actions += HiCarAuthAction.Note("收报文取证：" + describeEnvelope(root, data))
        }
        // 0.3.64（A/B 包）：原厂 HiCar 2.1 的 handleHiChainOperationType 先看 connect_failed_reason，
        // 只要带这个键就取 int 上报 authenticationFailed(reason) 并拒掉通道——它是权威拒绝码。
        // 这里只做取证记录，不改变本机本次连接的走向：先看清手机回的到底是什么码，再决定要不要照做。
        val peerReason = (root["connect_failed_reason"] as? JsonPrimitive)
            ?.takeUnless { it.isString }?.content?.toIntOrNull()
        if (peerReason != null) {
            actions += HiCarAuthAction.Note(
                "手机回 connect_failed_reason=$peerReason（原厂口径：该键即权威拒绝码，authenticationFailed 后 reject）",
            )
            return actions
        }
        actions += when (operType) {
            OPER_HANDSHAKE -> onHandshake(root, data)
            // 原厂 HiCar 2.1 的 hichain 通道。
            AuthCompatFlags.OPER_HICHAIN_ORIGINAL -> onHiChain(data)
            // 兼容 0.3.63 及以前的自定义通道；同号还兼收原厂的 dmsdp retry 分支。
            AuthCompatFlags.OPER_HICHAIN_LEGACY ->
                if (root["dmsdp_retry_result"] != null) onDmsdpRetry(root) else onHiChain(data)
            else -> throw MalformedMessageException("不支持的 oper_type: $operType")
        }
        return actions
    }

    /** 原厂 HiCar 2.1：`oper_type=3` 且带 `dmsdp_retry_result` 的是 dmsdp 重试结果，不属于认证库。 */
    private fun onDmsdpRetry(root: JsonObject): List<HiCarAuthAction> {
        val raw = root["dmsdp_retry_result"]
        val verdict = (raw as? JsonPrimitive)?.content ?: raw?.toString() ?: "无"
        return listOf(
            HiCarAuthAction.Note("收到 dmsdp 重试结果（dmsdp_retry_result=$verdict）：本条不交给认证库"),
        )
    }

    /** B 包取证：外层信封形态与 data 原文（截断）。只含公开字段与密文，不含连接码与长期私钥。 */
    private fun describeEnvelope(root: JsonObject, data: String): String {
        val keys = root.keys.sorted().joinToString("/")
        val head = if (data.length <= FORENSIC_DATA_CHARS) {
            data
        } else {
            data.take(FORENSIC_DATA_CHARS) + "…（共 ${data.length} 字符）"
        }
        return "oper_type=${root["oper_type"]}，键=$keys，data=$head"
    }

    private fun onHandshake(root: JsonObject, data: String): List<HiCarAuthAction> {
        val body = parseJsonObject(data, "设备握手")
        val hasPin = body.booleanField("has_pin")
        val usbConnection = body.booleanField("usb_connection")
        val version = root.exactString("version")
        // 诊断只记这几个标志，不记 deviceId。
        val flags = "has_pin=$hasPin，usb_connection=$usbConnection，version=${version ?: "无"}"
        val previous = handshake
        if (previous != null && (hiChainSeen || handshakes >= MAX_HANDSHAKES)) {
            val why = if (hiChainSeen) "认证数据已经开始交换" else "这条连接上已经握手 $handshakes 次"
            throw MalformedMessageException("本轮认证出现重复的设备握手（上次 has_pin=${previous.hasPin}；这次 $flags；$why）")
        }
        val deviceId = body.exactString("deviceId")
            ?.takeIf { it.length in 1..AccessoryAuthConfig.MAX_AUTH_ID_BYTES && it.all { c -> c in ' '..'~' } }
            ?: throw MalformedMessageException("deviceId 必须是 1～64 个可打印 ASCII 字符")
        if (previous != null && deviceId != previous.deviceId) {
            throw MalformedMessageException("重发的设备握手换了 deviceId（上次 has_pin=${previous.hasPin}；这次 $flags）")
        }
        handshakes++
        val repeat = previous?.let {
            HiCarAuthAction.Note("手机在认证数据交换之前重发了设备握手（第 $handshakes 次；上次 has_pin=${it.hasPin}），按这次的握手重新应答")
        }
        authenticator = null
        mode = null
        untrustedReconnect = false
        // 0.3.48：手机重发握手就到了，重配窗口结束，之后的认证数据按新建的认证器正常处理。
        repairAwaitingHandshake = false
        val phone = PhoneHandshake(deviceId, hasPin, usbConnection, version, body)
        handshake = phone
        if (usbConnection != config.usbConnection) {
            // 有线会话收到无线握手，或反过来：两边对连接方式的理解不一致。
            isFinished = true
            return listOfNotNull(repeat, HiCarAuthAction.Note("手机握手：$flags"), HiCarAuthAction.Failed(AuthFailure.UnsupportedConnection))
        }
        val pin = if (hasPin) config.pin ?: (generatedPin ?: PinCodes.random(random).also { generatedPin = it }) else null
        val auth = authenticators.create(
            AccessoryAuthConfig(
                service = config.service,
                selfAuthId = config.selfAuthId,
                peerAuthId = deviceId,
                pin = pin,
                authIdPrefix = config.authIdPrefix,
                stsRawProof = stsRawProof,
            ),
        )
        // 0.3.68：本次认证实际使用的连接码指纹。界面亮出去的码（ShowPinCode）与这里若是同一串，
        // 指纹应完全相同；不同就说明「用户输入的码」和「认证算密钥用的 PIN」不是同一个。
        // 只记 SHA-256 前 6 字节，不落明文。
        val pinPrint = pin?.let {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(it.toByteArray(Charsets.UTF_8))
            digest.take(6).joinToString("") { b -> "%02x".format(b) } + "（${it.length}位）"
        } ?: "无（免码回连）"
        val note = HiCarAuthAction.Note(
            "手机握手：$flags；本机有这台手机的可用配对记录=${auth.peerTrusted}" +
                "；本次连接码指纹=$pinPrint" +
                (if (auth.peerReconnectPending) "；这台手机在待重配" else "") +
                (auth.pairingDetail?.let { "；$it" } ?: ""),
        )
        if (!hasPin && !auth.peerTrusted) {
            // 手机要求免码回连，但本机没有它的信任记录。
            // 无线首次配对时手机常常先按免码回连探一次，用户输完连接码后会在同一条连接上重发
            // 带 has_pin 的握手（见类注释），所以这里不当场判死，留出输码的时间；
            // 有线没有这个场景，仍按未信任直接失败。
            if (config.usbConnection) {
                isFinished = true
                return listOfNotNull(repeat, note, HiCarAuthAction.Failed(AuthFailure.NotTrusted))
            }
            // 无线时不能静默：手机收不到握手应答会在几秒内自己关掉控制通道（2026-11-29 日志：三次连接
            // 都是首包 has_pin=false、本机无配对记录、车机一个字节没回，约 5 秒后手机断开）。
            // 所以先把握手应答帧回出去，让手机推进；认证库仍不建（本机没有它的配对记录），
            // 手机若接着按免码回连发认证数据，按未信任结束，界面据此提示删旧记录重扫码。
            untrustedReconnect = true
            // 0.3.23：只有写库时间、没被真机确认过的记录（verifiedAt 为空）也落在这一支里，按未配对处理，
            // 日志要说清是「写了库但没被真机确认」还是「完全没有记录」，这两种情况下一步查的地方不一样。
            val why = when {
                auth.peerReconnectPending -> "这台手机在待重配（上次免码回连被它拒了，两边密钥已对不上）：" +
                    "先回握手应答帧，再等它在同一条连接上改走输码；手机上要先删掉本车机"
                auth.pairingDetail != null -> "本机这台手机只有写库记录、没被真机确认过（${auth.pairingDetail}）：" +
                    "先回握手应答帧，再等它在同一条连接上改走输码；手机上要先删掉本车机"
                else -> "本机没有这台手机的配对记录：先回握手应答帧，再等它在同一条连接上改走输码"
            }
            return listOfNotNull(
                repeat,
                note,
                HiCarAuthAction.Note(why),
                HiCarAuthAction.Send(handshakeResponse(phone, pin)),
                HiCarAuthAction.AwaitPinPairing(PIN_RETRY_MILLIS, untrustedReconnect = true),
            )
        }
        authenticator = auth
        val authMode = if (hasPin) AuthMode.PIN_PAIRING else AuthMode.TRUSTED_RECONNECT
        mode = authMode
        return listOfNotNull(
            repeat,
            note,
            HiCarAuthAction.Send(handshakeResponse(phone, pin)),
            HiCarAuthAction.HandshakeAnswered(deviceId, authMode, pin),
        )
    }

    /**
     * 设备握手应答：车机信息 + `usb_connection`；有线首次配对再加 `pin_code`（无线时手机已经从二维码
     * 或用户输入拿到连接码，车机不下发）。
     *
     * 本机没有这台手机的配对记录、又收到免码回连握手时也发这一帧（不带 `pin_code`），
     * 让手机不至于停在「车机没应答」上超时断开。
     */
    private fun handshakeResponse(handshake: PhoneHandshake, pin: String?): ByteArray {
        val info = CompactJson.writeStringMap(deviceInfo(handshake))
        val response = StringBuilder(envelopeHead(OPER_HANDSHAKE, info))
            .append(",\"usb_connection\":").append(config.usbConnection)
        if (pin != null && config.usbConnection) response.append(",\"pin_code\":").append(CompactJson.quote(pin))
        response.append('}')
        return response.toString().toByteArray(Charsets.UTF_8)
    }

    private fun onHiChain(data: String): List<HiCarAuthAction> {
        val auth = authenticator
        if (auth == null) {
            // 0.3.48：作废旧记录后的重配窗口里，手机可能还有几帧跟 0x8080 同批的残余认证数据没处理完。
            // 这时认证器已经拆掉、正在等它重发 has_pin=true 的握手，不能因为这几帧就把整条连接判死。
            if (repairAwaitingHandshake) {
                return listOf(HiCarAuthAction.Note("重配窗口内收到残余认证数据，丢弃（等手机重发输码握手）"))
            }
            // 应答帧已经在「无信任的免码回连握手」后发过了，手机按旧记录继续发认证数据。
            // 本机没有它的配对记录，认证库也没建（建了也过不了），这里按未信任明确结束，
            // 界面据此提示「在手机上删除这台车机，再重新扫码配对」。
            if (untrustedReconnect) {
                isFinished = true
                return listOf(
                    HiCarAuthAction.Note("手机按旧记录免码回连并发来认证数据，本机没有它的配对记录：按未信任结束"),
                    HiCarAuthAction.Failed(AuthFailure.NotTrusted),
                )
            }
            throw MalformedMessageException("设备握手之前收到认证数据")
        }
        hiChainSeen = true
        val received = messageCode(data)
        val replies = ArrayList<String>(1)
        val stsNotes = ArrayList<String>(1)
        val actions = ArrayList<HiCarAuthAction>()
        for (action in auth.onMessage(data)) {
            when (action) {
                is AccessoryAction.Send -> {
                    // 认证库消息先规整成紧凑 JSON 再放进 data。
                    val parsed = parseJsonObject(action.message, "认证库消息")
                    val sentCode = parsed["message"].strictInt()
                    replies += codeText(sentCode)
                    // 0.3.30：STS 应答（0x8011）把各字段长度与前 8 字节指纹写进诊断。
                    // 手机回 17（VERIFY_PROOF_FAILED）时，只有这些值能和手机侧记录对照。
                    if (sentCode == STS_START_RESPONSE) {
                        stsNotes += "STS 应答字段：" + runCatching { stsDigest(parsed) }.getOrElse { "摘要失败" }
                    }
                    // 0.3.68：PAKE 应答（0x8001）的字段构成。手机收到它之后一声不响就断开时，
                    // 只有这几个值能和手机侧对照（版本号、挑战/盐长度、epk 长度）。
                    if (sentCode == PAKE_RESPONSE) {
                        stsNotes += "PAKE 应答字段：" + runCatching { pakeDigest(parsed) }.getOrElse { "摘要失败" }
                    }
                    val inner = CompactJson.write(parsed)
                    val outOperType = AuthCompatFlags.hiChainOperType
                    actions += HiCarAuthAction.Send((envelopeHead(outOperType, inner) + "}").toByteArray(Charsets.UTF_8))
                    if (AuthCompatFlags.forensicLogging) {
                        val head = if (inner.length <= FORENSIC_DATA_CHARS) {
                            inner
                        } else {
                            inner.take(FORENSIC_DATA_CHARS) + "…（共 ${inner.length} 字符）"
                        }
                        actions += HiCarAuthAction.Note("发报文取证：oper_type=$outOperType，data=$head")
                    }
                }
                is AccessoryAction.Progress -> Unit
                is AccessoryAction.Succeeded -> {
                    isFinished = true
                    succeeded = true
                    actions += HiCarAuthAction.Succeeded(action.sessionKey, handshake!!.deviceId, mode!!, handshake!!.version)
                }
                is AccessoryAction.Failed -> {
                    val failure = action.failure
                    // 0.3.48：手机按旧记录免码回连、明确回了 Peer(17)（errorCode=17，它那边已经把本机删了）
                    // 时不再当场判死。原厂 HiCar 的差别就在这里：手机删掉车机后，车机侧那条旧记录不再拦路，
                    // 手机立刻能重新拿到验证码配对。这里照做——认证层已把本机这条旧记录作废，把会话恢复到
                    // 「刚握手完、认证库还没建」，等手机在同一条连接上重发 has_pin=true 的握手改走输码
                    // （见类注释里的重发握手），用户删掉车机后照样能重新连上，而不是停在 0x8080 死循环。
                    if (repairStalePairing && mode == AuthMode.TRUSTED_RECONNECT &&
                        failure.isPeerProofRejected && staleRepairs < MAX_STALE_REPAIRS
                    ) {
                        staleRepairs++
                        // 认证库整个丢掉：手机接下来那两遍握手要按新一次重新应答，认证器与握手计数都得归零，
                        // 否则会被「重复握手」护栏拦住。握手本身（deviceId / version）留着，回给手机的车机信息不变。
                        authenticator = null
                        mode = null
                        hiChainSeen = false
                        handshakes = 0
                        untrustedReconnect = true
                        repairAwaitingHandshake = true
                        val peer = failure as AuthFailure.Peer
                        actions += HiCarAuthAction.Note(
                            "免码回连被手机拒绝（errorCode=${peer.errorCode}）：车机侧旧记录已作废" +
                                "（作废结果=${peer.recordRemoved ?: false}），保留连接等手机改走输码重新配对" +
                                "（第 $staleRepairs 次，上限 $MAX_STALE_REPAIRS）",
                        )
                        // 与「手机按旧记录免码回连、本机没记录」同一个等待语义：给手机一个改走输码的窗口，
                        // 窗口内没等到就按未信任收尾（界面提示重新扫码/输码）。
                        actions += HiCarAuthAction.AwaitPinPairing(
                            PIN_RETRY_MILLIS,
                            untrustedReconnect = true,
                            stalePairingRepaired = true,
                        )
                    } else {
                        isFinished = true
                        if (failure is AuthFailure.Peer && mode == AuthMode.TRUSTED_RECONNECT) {
                            actions += HiCarAuthAction.Note(
                                "免码回连被手机拒绝（errorCode=${failure.errorCode}）：本机这台的记录保留并标记为待重配，" +
                                    "真机确认时间=" + (failure.verifiedAt ?: "无") +
                                    "，信任库记录数=" + (failure.recordCount ?: -1),
                            )
                        }
                        actions += HiCarAuthAction.Failed(failure)
                    }
                }
            }
        }
        val answer = if (replies.isEmpty()) "不回" else "回 ${replies.joinToString("、")}"
        if (received == codeText(STS_START_REQUEST)) {
            stsNotes.add(
                0,
                "STS 请求字段：" + runCatching { stsDigest(parseJsonObject(data, "认证库消息")) }.getOrElse { "摘要失败" },
            )
        }
        // 0.3.68：PAKE 请求（0x0001）的字段。operationCode 决定车机走 BIND（输码配对）还是
        // AUTHENTICATE（免码），version 决定版本协商是否通过——这两项以前没有落日志。
        if (received == codeText(PAKE_REQUEST)) {
            stsNotes.add(
                0,
                "PAKE 请求字段：" + runCatching { pakeDigest(parseJsonObject(data, "认证库消息")) }.getOrElse { "摘要失败" },
            )
        }
        for (note in stsNotes) actions += HiCarAuthAction.Note(note)
        actions.add(0, HiCarAuthAction.Note("认证库消息：收到 $received，$answer"))
        return actions
    }

    /** STS 认证开始消息的两个方向（诊断用）。 */
    private val STS_START_REQUEST = 0x0011
    private val STS_START_RESPONSE = 0x8011

    /** PAKE（输码配对/免码认证）的一问一答（诊断用）。 */
    private val PAKE_REQUEST = 0x0001
    private val PAKE_RESPONSE = 0x8001

    /**
     * STS 报文摘要（诊断用）：0.3.35 起落**全量**十六进制，不再只落前 8 字节指纹。
     *
     * 手机免码回连回 17（`VERIFY_PROOF_FAILED`）时，能区分的线索只有「它解密出的原文
     * 与我方签名原文是否同一串」以及「它按 authId 取到的是不是这把公钥」。前 8 字节指纹
     * 只能说明字段变了，无法离线复算；全量落盘后才能在电脑上用 X25519/HKDF/GCM/Ed25519
     * 逐步重算。这里出现的都是公开随机数、临时公钥与 AES-GCM 密文，不含长期私钥与 PIN。
     */
    private fun stsDigest(json: JsonObject): String {
        val payload = json["payload"] as? JsonObject ?: return "无 payload"
        val parts = ArrayList<String>(8)
        fun raw(name: String) {
            val value = payload[name] ?: return
            parts += "$name=${value.toString()}"
        }

        fun blob(name: String) {
            val value = payload[name] ?: return
            val hex = value.toString().trim('"')
            if (hex.isEmpty() || hex.length % 2 != 0 || !hex.all { it.isHexDigit() }) {
                parts += "$name=非hex(${hex.length}字符)"
                return
            }
            parts += "$name(${hex.length / 2}B)=$hex"
        }

        raw("operationCode")
        raw("keyLength")
        raw("peerUserType")
        raw("version")
        blob("peerAuthId")
        blob("epk")
        blob("challenge")
        blob("salt")
        blob("authData")
        return if (parts.isEmpty()) "无可识别字段" else parts.joinToString("，")
    }

    private fun Char.isHexDigit(): Boolean =
        this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    /**
     * PAKE 报文摘要（诊断用，0.3.68）：只落版本、运算码与三个字段的字节长度和前 8 字节。
     *
     * 手机收到 0x8001 之后不发 0x0002 就直接断开时，能区分的只有「版本协商」与
     * 「挑战/盐/临时公钥长度是否合规」。全量十六进制走取证日志开关，不在这里堆。
     */
    private fun pakeDigest(json: JsonObject): String {
        val payload = json["payload"] as? JsonObject ?: return "无 payload"
        val parts = ArrayList<String>(8)
        payload["operationCode"]?.let { parts += "operationCode=$it" }
        payload["version"]?.let { parts += "version=$it" }
        for (name in PAKE_BLOB_FIELDS) {
            val value = payload[name] ?: continue
            val hex = value.toString().trim('"')
            if (hex.isEmpty() || hex.length % 2 != 0 || !hex.all { it.isHexDigit() }) {
                parts += "$name=非hex(${hex.length}字符)"
                continue
            }
            parts += "$name(${hex.length / 2}B)=${hex.take(16)}…"
        }
        return if (parts.isEmpty()) "无可识别字段" else parts.joinToString("，")
    }

    private val PAKE_BLOB_FIELDS = listOf("challenge", "salt", "epk")

    /** 认证库消息的消息码（诊断用）；解析不了不在这里报错，交给认证器按原样处理。 */
    private fun messageCode(text: String): String = try {
        codeText(parseJsonObject(text, "认证库消息")["message"].strictInt())
    } catch (e: MalformedMessageException) {
        "无法解析的消息"
    }

    private fun codeText(code: Int?): String =
        if (code == null) "无消息码" else "0x" + code.toString(16).uppercase().padStart(4, '0')

    /** `{"version":…,"discover_type":1,"oper_type":…,"data":"…"`（不含结尾的 `}`）。 */
    private fun envelopeHead(operType: Int, data: String): String =
        "{\"version\":${CompactJson.quote(config.envelopeVersion)},\"discover_type\":$DISCOVER_TYPE," +
            "\"oper_type\":$operType,\"data\":${CompactJson.quote(data)}"

    private fun JsonObject.booleanField(name: String): Boolean {
        val primitive = this[name] as? JsonPrimitive
        if (primitive == null || primitive.isString) throw MalformedMessageException("$name 必须是布尔值")
        return primitive.booleanOrNull ?: throw MalformedMessageException("$name 必须是布尔值")
    }

    private companion object {
        const val OPER_HANDSHAKE = 1

        /**
         * 0.3.63 及以前本机使用的认证库 `oper_type`。
         *
         * 0.3.64（A/B 包）起发送侧改用 [AuthCompatFlags.hiChainOperType]：原厂 HiCar 2.1 的 `oper_type=3`
         * 是 dmsdp retry 通道，hichain 在 `oper_type=2` 上。接收侧仍兼容 3，老固件与自己的用例都不受影响。
         */
        const val OPER_HICHAIN = 3

        /** 车机应答里 discover_type 的取值。 */
        const val DISCOVER_TYPE = 1

        /** 一条认证连接上最多接受的设备握手次数（含重发）。 */
        const val MAX_HANDSHAKES = 3

        /** 无线首次配对时，等手机从免码回连改走输码的时长（用户要在这个时间里把连接码输进手机）。 */
        const val PIN_RETRY_MILLIS = 60_000L

        /**
         * 0.3.48：一条连接上最多做几次「旧记录作废、等手机改走输码」的自愈。
         *
         * 车机侧记录作废一次就该重配成功；连着回 17 说明不是记录问题（例如手机侧存的公钥对应另一把本机身份），
         * 再重置只会把这条连接拖成死循环，到上限就按原来的失败收尾，让用户走重新扫码。
         */
        const val MAX_STALE_REPAIRS = 2

        /** B 包取证日志里单条 data 原文的截断长度（字符）。 */
        const val FORENSIC_DATA_CHARS = 2000
    }
}

/** [HiCarAuthSession] 的配置。 */
class HiCarAuthConfig(
    /** 认证服务身份，来自身份资产（[com.pojianhuaidao.hc.core.common.identity.IdentityAssets.authService]）。 */
    val service: AuthServiceIdentity,
    /** 车机认证身份（ASCII 原文，1～64 字节），由连接层按协议给出。 */
    val selfAuthId: String,
    /** 车机应答外层 `version` 字段的取值。协议常量，不在本模块写死，由调用方提供。 */
    val envelopeVersion: String,
    /**
     * 首次配对用的 6 位连接码；为 null 时会话在需要时自己随机生成（只限有线：车机在握手应答里把它发给手机）。
     * 无线时必须给出：就是二维码里、屏幕上显示的那一个。
     */
    val pin: String? = null,
    /**
     * 这条认证连接是不是有线（写进握手应答的 `usb_connection`）。默认有线；无线（蓝牙 RFCOMM 子通道）传 false：
     * 应答里 `usb_connection` 为 false、不带 `pin_code`，手机的握手也必须声明 `usb_connection=false`。
     */
    val usbConnection: Boolean = true,
    /**
     * 0.3.26：authId 的设备派生前缀（56 位十六进制，取 `DeviceId.hex(车型, 蓝牙地址)` 前 56 位）。
     *
     * 非 null 时车机**实际使用的**认证身份不再是 [selfAuthId]，而是「前缀 + 已落盘长期身份公钥指纹」（共 64 位），
     * 由 [TrustStore.ensureLocalIdentity] 在认证器初始化时确定并先落盘；[selfAuthId] 此时只作为
     * `DeviceId` 的兜底来源与日志参照。null 表示沿用 0.3.25 老规则（本机身份就是 [selfAuthId]）。
     */
    val authIdPrefix: String? = null,
) {
    init {
        AccessoryAuthConfig.requireAuthId(selfAuthId, "selfAuthId")
        require(envelopeVersion.isNotEmpty()) { "envelopeVersion 不能为空" }
        if (authIdPrefix != null) require(LocalAuthId.isValidPrefix(authIdPrefix)) {
            "authIdPrefix 必须是 ${LocalAuthId.DEVICE_PREFIX_LENGTH} 位十六进制，实际「$authIdPrefix」"
        }
        if (pin != null) require(PinCodes.isValid(pin)) { "连接码必须是 6 位 ASCII 数字" }
        require(usbConnection || pin != null) { "无线认证必须给出当前连接码（二维码和屏幕上显示的那一个）" }
    }

    override fun toString(): String = "HiCarAuthConfig(pin=${if (pin == null) "自动生成" else "已指定"})"
}

/** 手机的设备握手（`oper_type=1`）。[data] 是握手 `data` 的完整内容，供上层读取其他字段（例如桌面能力、屏幕尺寸）。 */
class PhoneHandshake(
    val deviceId: String,
    val hasPin: Boolean,
    val usbConnection: Boolean,
    /** 外层的 `version` 字段（没有则为 null）。 */
    val version: String?,
    val data: JsonObject,
) {
    override fun toString(): String = "PhoneHandshake(hasPin=$hasPin, usb=$usbConnection)"
}

enum class AuthMode {
    /** 首次连接：6 位连接码 + 长期身份交换。 */
    PIN_PAIRING,

    /** 再次连接：用已保存的信任关系免码认证。 */
    TRUSTED_RECONNECT,
}

/** [HiCarAuthSession] 返回的动作，按顺序执行。 */
sealed class HiCarAuthAction {
    /** 写回认证 TCP 的字节（一条完整的外层 JSON，UTF-8，不加分隔符）。握手应答里含连接码，不要写日志。 */
    class Send(val bytes: ByteArray) : HiCarAuthAction() {
        override fun toString(): String = "Send(${bytes.size} 字节)"
    }

    /** 已回应设备握手。[pinCode] 只在首次配对时有值，界面可以显示。 */
    class HandshakeAnswered(val peerAuthId: String, val mode: AuthMode, val pinCode: String?) : HiCarAuthAction() {
        override fun toString(): String = "HandshakeAnswered(mode=$mode)"
    }

    /** 认证成功。[sessionKey] 是 16 字节会话密钥（用于之后各层的帧加密），不要写日志，用完清零。 */
    /** [phoneVersion] 是手机设备握手里的 `version`（手机上 HiCar 的版本，没有则为 null）。 */
    class Succeeded(
        val sessionKey: ByteArray,
        val peerAuthId: String,
        val mode: AuthMode,
        val phoneVersion: String? = null,
    ) : HiCarAuthAction() {
        override fun toString(): String = "Succeeded(mode=$mode, sessionKey=${sessionKey.size} 字节)"
    }

    /**
     * 无线首次配对时手机先按免码回连发了一次握手，本机没有它的配对记录：先不判失败，
     * 等它在这条连接上改走输码（见类注释里的重发握手）。[millis] 是给上层的等待上限，
     * 等不到就由上层按 [AuthFailure.NotTrusted] 收尾。
     *
     * [untrustedReconnect] 为 true 表示应答帧已经回过（手机按旧记录免码回连、本机没有它的记录），
     * 上层可据此把「手机随后关了通道」也归到未信任，界面提示删旧记录重扫码。
     *
     * [stalePairingRepaired] 为 true 表示这次等待是「手机按旧记录免码回连被自己以 errorCode=17 拒掉、车机侧旧记录
     * 已当场作废」之后的重配窗口（0.3.48）：手机接下来重发的 `has_pin=true` 握手是**同一次自愈流程**的一部分，
     * 上层要按普通输码配对接着走，不能当「主动回连却要输码」结束掉。
     */
    class AwaitPinPairing(
        val millis: Long,
        val untrustedReconnect: Boolean = false,
        val stalePairingRepaired: Boolean = false,
    ) : HiCarAuthAction() {
        override fun toString(): String =
            "AwaitPinPairing(${millis}ms, untrustedReconnect=$untrustedReconnect, " +
                "stalePairingRepaired=$stalePairingRepaired)"
    }

    class Failed(val failure: AuthFailure) : HiCarAuthAction() {
        override fun toString(): String = "Failed($failure)"
    }

    /** 只用于诊断的说明（握手标志、认证库消息码；不含 deviceId、连接码、密钥），可以直接写日志。 */
    class Note(val text: String) : HiCarAuthAction() {
        override fun toString(): String = "Note($text)"
    }
}

/** 6 位连接码。 */
object PinCodes {
    const val LENGTH = 6

    fun isValid(pin: String): Boolean = pin.length == LENGTH && pin.all { it in '0'..'9' }

    /** 均匀随机的 6 位数字（保留前导零）。 */
    fun random(random: SecureRandom): String = random.nextInt(1_000_000).toString().padStart(LENGTH, '0')
}
