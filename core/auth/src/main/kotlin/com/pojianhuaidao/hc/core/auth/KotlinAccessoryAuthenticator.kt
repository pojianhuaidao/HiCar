/*
 * 部分逻辑移植自 OpenHarmony security_device_auth（deviceauth_lite，OpenHarmony-v4.0-Release），Apache-2.0，
 * 原版权归其作者（Copyright (c) 2020 Huawei Device Co., Ltd.）。本文件有改动：
 * 用 Kotlin 重写收包、消息分发、状态检查与子对象互斥规则，只保留车机角色；回调改为返回动作列表，密钥存取改为 [TrustStore]。
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.pojianhuaidao.hc.core.auth

import com.pojianhuaidao.hc.core.auth.crypto.Ed25519Keys
import com.pojianhuaidao.hc.core.auth.crypto.Modp
import com.pojianhuaidao.hc.core.auth.crypto.X25519Keys
import com.pojianhuaidao.hc.core.auth.hichain.AuthIdForms
import com.pojianhuaidao.hc.core.auth.hichain.CompactJson
import com.pojianhuaidao.hc.core.auth.hichain.ExchangeMessage
import com.pojianhuaidao.hc.core.auth.hichain.ExchangeServer
import com.pojianhuaidao.hc.core.auth.hichain.HcFailure
import com.pojianhuaidao.hc.core.auth.hichain.HiChainBuild
import com.pojianhuaidao.hc.core.auth.hichain.HiChainCode
import com.pojianhuaidao.hc.core.auth.hichain.HiChainLimits
import com.pojianhuaidao.hc.core.auth.hichain.HiChainParse
import com.pojianhuaidao.hc.core.auth.hichain.PakeEndRequest
import com.pojianhuaidao.hc.core.auth.hichain.PakeServer
import com.pojianhuaidao.hc.core.auth.hichain.PakeStartRequest
import com.pojianhuaidao.hc.core.auth.hichain.StsEndRequest
import com.pojianhuaidao.hc.core.auth.hichain.StsProofVariants
import com.pojianhuaidao.hc.core.auth.hichain.StsServer
import com.pojianhuaidao.hc.core.auth.hichain.StsStartRequest
import com.pojianhuaidao.hc.core.auth.hichain.draw
import com.pojianhuaidao.hc.core.auth.hichain.numberAsInt
import com.pojianhuaidao.hc.core.auth.hichain.field
import com.pojianhuaidao.hc.core.auth.hichain.parseJsonObject
import com.pojianhuaidao.hc.core.auth.hichain.strictInt
import com.pojianhuaidao.hc.core.common.MalformedMessageException
import kotlinx.serialization.json.JsonObject
import java.security.SecureRandom

/**
 * [AccessoryAuthenticator] 的纯 Kotlin 实现。
 *
 * 行为与原库的车机角色一致：注入同一随机数序列时，发出的每条消息逐字节相同。
 * 放行规则：手机发起 PIN 绑定（BIND）时本次必须配了连接码；发起免码认证（AUTHENTICATE）时必须已信任该手机；
 * 其余操作一律拒绝。
 *
 * 取随机数的顺序也与之一致（同一序列才能得到同样的消息）：创建时若本机还没有长期身份，先取 32 字节生成
 * Ed25519 种子；PAKE 开始：salt 16 → 挑战 16 → 私有指数 32；身份交换：nonce 12；
 * STS 开始：X25519 私钥 32 → salt 16 → nonce 12 → 挑战 16；STS 结束：nonce 12。
 *
 * 新生成的长期身份只在内存里，首次配对的身份交换成功时与手机公钥一起写入 [TrustStore]；写入失败按
 * [HcError.SAVE_LTPK_FAILED] 处理。失败的会话不改动存储。非线程安全：同一实例只能在一个线程里喂消息。
 */
class KotlinAccessoryAuthenticator(
    config: AccessoryAuthConfig,
    private val trustStore: TrustStore,
    private val random: SecureRandom,
    /**
     * 0.3.48：手机回 0x8080/errorCode=17（判定本机证明无效）时，是否当场把车机侧这台手机的旧记录删掉。
     *
     * 只在无线链路开启（那里的会话层会立刻在同一连接上等手机改走输码，删了才有意义）；
     * 有线保持 false，仍按老行为只标待重配，避免把有线链路的行为一起改掉。
     */
    private val dropStaleRecordOnReject: Boolean = false,
) : AccessoryAuthenticator {

    private val serviceId = ServiceId.of(config.service)
    /**
     * 对端（手机）认证身份，**报文字节（十六进制文本，64 字节 ASCII）**——与 C 参考实现逐字节一致，不能改。
     */
    private val peerId = config.peerAuthId.toByteArray(Charsets.US_ASCII)
    /**
     * 0.3.72：对端 authId 的**本地库键（二进制 32 字节）**。
     *
     * 0.3.71 及以前全项目只有 [peerId] 一把键，但交换阶段 `HiChainParse.exchangeAuthInfo` 解析出来的
     * `authId` 是**解码后的二进制**，`commitPairing` 就是拿它写库的（见 `ExchangeServer.respond` 返回的 `peer.authId`）。
     * 于是同一台手机在库里有两把键：配对写 32 字节、免码门禁按 64 字节查——查不到，门禁永远不放行；
     * 失败后 `removePeer` 也按 64 字节删，删不到真正那条记录。
     *
     * 报文侧仍用 [peerId]（C 口径），只在读写本地库时换成这一把键。
     */
    private val peerIdStore = AuthIdForms.toWire(config.peerAuthId)
    /** 0.3.72：库键的旧形态兜底（0.3.71 及以前可能按 ASCII 写下的记录），与 [peerIdStore] 同形时为 null。 */
    private val peerIdStoreLegacy: ByteArray? =
        peerId.takeIf { !it.contentEquals(peerIdStore) }
    /**
     * 0.3.72：**报文侧**对端 authId。
     *
     * 真机口径（[AuthCompatFlags.authIdWireBinary]）取二进制 32 字节：手机 hichain 按 32 字节建 meta node 索引，
     * 0.3.71 及以前下发的 128 个十六进制字符手机永远查不到（`not found by authId`）。
     * 测试口径保持 64 字节 ASCII 文本，与 C 参考实现向量逐字节一致。
     */
    private val peerIdProtocol: ByteArray
        get() = if (AuthCompatFlags.authIdWireBinary) peerIdStore else peerId
    /** 0.3.43：手机 authId 原文（诊断行与成功会话材料里要跟上次比对）。 */
    private val peerAuthId: String = config.peerAuthId
    private val pin: ByteArray? = config.pin
    /** 0.3.31：STS 证明签名口径，见 [AccessoryAuthConfig.stsRawProof]。 */
    private val stsRawProof: Boolean = config.stsRawProof
    private val identity: LocalIdentity
    /**
     * 0.3.26：本机认证身份，**取自已落盘身份**，不再直接用 `config.selfAuthId`。
     *
     * 启用 authId 绑定时（[AccessoryAuthConfig.authIdPrefix] 非空）它等于「前缀 + 公钥指纹」，
     * 与 `config.selfAuthId`（原始 deviceId）**不同**；报文里所有 selfId（PAKE/STS 的 peerId、0x8011 的 peerAuthId、
     * 免码门禁查记录用的键）都必须用这一个值，否则手机按 0x8011 里的 authId 找不到对应公钥，又是一次 Peer(17)。
     */
    private val selfId: ByteArray get() = identity.authId
    /**
     * 0.3.72：**报文侧**本机 authId（0x8011 的 `peerAuthId`、PAKE/STS 里的 selfId）。
     *
     * 与 [peerIdProtocol] 同理：真机口径下发二进制 32 字节，手机按它建 meta node 索引；
     * `hex()` 之后是 64 个字符，正好等于手机侧记录的 32 字节 authId。
     * 本地 TrustStore 仍用 [selfId] 原文（十六进制文本）当键，两者不要混用。
     */
    private val selfIdProtocol: ByteArray
        get() = if (AuthCompatFlags.authIdWireBinary) AuthIdForms.toWire(identity.authId) else selfId
    /**
     * 0.3.72：按「线上形态优先、旧形态兜底」读对端记录。
     *
     * 旧形态分支只为兼容 0.3.71 及以前按 ASCII 键记下的记录；主键统一走 [peerIdStore]。
     */
    private fun <T : Any> firstPeerHit(block: (ByteArray) -> T?): T? {
        block(peerIdStore)?.let { return it }
        val legacy = peerIdStoreLegacy ?: return null
        return runCatching { block(legacy) }.getOrNull()
    }

    /** 0.3.72：待重配标记——两种键任一命中即算命中。 */
    private fun reconnectPendingAny(): Boolean {
        if (runCatching { trustStore.isReconnectPending(serviceId, peerIdStore) }.getOrDefault(false)) return true
        val legacy = peerIdStoreLegacy ?: return false
        return runCatching { trustStore.isReconnectPending(serviceId, legacy) }.getOrDefault(false)
    }

    /** 0.3.72：配对记录写入时间——两种键任一命中即可。 */
    private fun pairingWrittenAtAny(): Long? =
        firstPeerHit { key -> runCatching { trustStore.pairingWrittenAt(serviceId, key) }.getOrNull() }

    /** 0.3.72：真机确认时间（免码门禁的唯一依据）——两种键任一命中即可。 */
    private fun pairingVerifiedAtAny(): Long? =
        firstPeerHit { key -> runCatching { trustStore.pairingVerifiedAt(serviceId, key) }.getOrNull() }

    /**
     * 0.3.26：本机身份是否本次会话新生（诊断用，见 [AuthFailure.Peer.selfIdentityNew]）。
     * 0.3.43 起身份永不因认证失败重建，所以只有「本机从没建过身份」这一次会是 true。
     */
    private var identityNew: Boolean = false
    /** 手机回 0x8080 拒绝后要能把本机这条记录回滚成未信任，所以是可写的（0.3.22）。 */
    override var peerTrusted: Boolean
        private set

    /** 本机记着这台手机，但它上次免码回连被拒过（`Peer(17)` / `NotTrusted`），已标成「待重配」。 */
    override val peerReconnectPending: Boolean

    private var state = State.INIT
    private var lastState = State.INIT
    private var operationCode = HcOperation.NO_OPERATION
    private var pake: PakeServer? = null
    private var sts: StsServer? = null
    private var pakeClientBuilt = false
    private var sessionKey: ByteArray? = null

    /**
     * 本机对这台手机**可用**的信任记录：待重配的设备按「没有记录」处理。
     *
     * 待重配意味着上次免码回连已经被这台手机拒过（`Peer(17)`），两边存下的长期密钥对不上：留着记录建认证库，
     * 只会一路走到 STS 证明阶段、再被手机以 17 拒掉，用户每次点「开始连接」都秒失败，车上「先在手机上删掉
     * 本车机再扫码」的提示跟认证实际行为也对不上。所以这里不建库，上层把握手应答帧回出去、等它在同一条连接上
     * 改走输码（[HiCarAuthSession] 的 untrustedReconnect 分支）。
     *
     * 记录本身不删（[TrustStore.markReconnectPending] 只是标记），「已连接设备」里还看得见这台手机，
     * 用户也看得出「这台出过问题」，而不是莫名其妙少了一台。
     */
    /** 手机回 0x8080 拒绝后要能把本机这条记录回滚成未信任，所以是可写的（0.3.22）。 */
    private var trustedPeer: TrustedPeer?

    /** 交换阶段算出来的配对结果：等会话进数据通道（或手机回 AUTH_ACK）才确认落库，见 [confirmPairing]。 */
    private var pendingPairing: TrustedPeer? = null

    /** 0.3.23：最近一次配对写库、回读、真机确认的人话细节，经 Note 落到日志里自证 */
    private var pairingNote: String? = null

    /** 0.3.24：本次会话是否已经在首帧视频处写过真机确认时间，保证一次会话只写一次。 */
    private var firstFrameConfirmed: Boolean = false

    /** 0.3.23：见 [AccessoryAuthenticator.pairingDetail] */
    override val pairingDetail: String? get() = pairingNote

    override var isFinished: Boolean = false
        private set

    init {
        // 0.3.26：身份一律走统一入口——先按「前缀 + 公钥指纹」确认库里已落盘的身份，必要时**先落盘**再回来用。
        // 0.3.25 的写法（按 config.selfAuthId 直接查、查不到就随机生成一把留在内存里）会造出
        // 「authId 没变、公钥换了」的错位，手机按 authId 取旧公钥验签必然失败（Peer(17)）。
        // 0.3.43：撤销 0.3.41 / 0.3.42 的「17 之后换号」。本机身份只建一次，此后**永不重建**。
        //
        // 依据是原版（华为 HiCar 2.1，反编译比对）的做法：它的本机身份来自 RootKeyGenerator 落在
        // external_component2/3 的分片密钥文件，`getOrGenerateKeyFromFile` 读到就一直用，从不因为一次
        // 认证失败去换；PIN 配对与免码回连在原版走的是同一套证明构造（HiChainAuthControl →
        // ConnectAuthNative），所以「PIN 能过、回连过不了」在原版逻辑里根本不会出现。
        //
        // 换号恰恰是反的：手机永远按它自己缓存的那份 authId/公钥来验本机，本机一换号，它手上那把
        // 立刻作废，17 只会更稳地复现；而且每换一次都在库里多堆一条身份，0.3.42 的「换过一次就不换」
        // 于是变成一次性死锁——换完那条就成了永久身份，手机端仍对着更早那把。
        //
        // 17 仍然要处理，但只用于两件事，都不碰身份：
        // 1. 关掉免码门禁（[peerReconnectPending]，下面 verifiedPeer 那边已经不认这条记录），
        //    下次按未配对走完整配对，用户在手机上删掉旧记录再扫码即可重新配上；
        // 2. 让上层进失败冷却、等用户手动触发回连（见 WirelessController 的 0.3.43 冷却段）。
        // 0.3.72：标记查询按「线上形态优先、旧形态兜底」，避免 0.3.71 按 ASCII 键记下的旧标记读不到。
        peerReconnectPending = reconnectPendingAny()
        val ensured = trustStore.ensureLocalIdentity(
            serviceId = serviceId,
            selfAuthId = config.selfAuthId,
            authIdPrefix = config.authIdPrefix,
            seedSource = { random.draw(Ed25519Keys.KEY_LENGTH) },
            // 0.3.43：永不丢弃已落盘身份（原版口径）。
            discardExisting = false,
        )
        identity = ensured.identity
        identityNew = ensured.created
        // 0.3.23 起免码回连要看配对时间戳。
        // 0.3.72：门禁读的时间戳必须与 [commitPairing] 写库用的键同形（二进制），否则本机永远读不到自己写的记录。
        val peerVerifiedAt = pairingVerifiedAtAny()
        val peerWrittenAt = pairingWrittenAtAny()
        // 0.3.55：免码门禁回到「真机确认过才算已配对」（verifiedAt 非空），只写过库的不再放行。
        // 0.3.54 曾经放宽成「写过库就算」（or peerWrittenAt != null），0.3.54 真机日志证明这条放错了地方：
        // 12-18 第 2 次 PIN 配对写完库后热点一直没通、会话没跑完（手机侧长期公钥没落盘），
        // 第 5 次回连本机按「已配对」直接发 TRUSTED_RECONNECT，手机按 authId 验不过本机证明，回 0x8080/17，
        // 车机再弹配对码让用户输，输完还是失败——一个本机自以为是的「可信」把用户带进了死路。
        // 写库保留（诊断、备份都用得上），但只有跑完过完整会话、有真机确认时间的那条记录才允许免码。
        val verifiedPeer = firstPeerHit { key -> trustStore.findPeer(serviceId, key) }
            ?.takeIf { !peerReconnectPending && peerVerifiedAt != null }
        trustedPeer = verifiedPeer
        peerTrusted = verifiedPeer != null
        pairingNote = when {
            verifiedPeer != null -> null
            peerReconnectPending -> "本机有这台手机的配对记录，但已按待重配处理"
            peerWrittenAt != null ->
                "本机写过这台手机的配对记录，但没有真机确认时间（上次会话没跑完）：本次按未配对走输码，不冒充已配对"
            else -> null
        }
        // 0.3.72：现场核对「本地服务身份 ↔ 报文下发形态」。
        // 手机侧 hilog 出现 `generate_service_id Service type length is: 0` 时，要能一眼看出本机落盘的
        // 服务身份（packageName/serviceType）与本次下发的 authId 到底是几字节，别再靠猜。
        AuthDiagnostics.emit(
            "0.3.72 服务身份：packageName=${config.service.packageName} " +
                "serviceType=${config.service.serviceType}（${config.service.serviceType.length} 字符）" +
                "，报文 authId 形态=${if (AuthCompatFlags.authIdWireBinary) "binary32" else "ascii64"}" +
                "，本机 authId(${selfIdProtocol.size}B) 下发、对端 authId 原文 ${config.peerAuthId.length} 字符" +
                " → 下发 ${peerIdProtocol.size}B",
        )
    }

    @Throws(MalformedMessageException::class)
    override fun onMessage(message: String): List<AccessoryAction> {
        if (isFinished) {
            // 交换阶段（EXCHANGE_REQUEST）结束就已经出了成功结果，手机在这之后才发 ACK 补一句确认，
            // 随后才关闭认证子通道。配对记录只认这一条 ACK；只关通道不写库。
            return confirmPairingIfAck(message)
        }
        val root: JsonObject
        val code: Int
        try {
            root = parseJsonObject(message, "认证消息")
            code = root["message"].strictInt() ?: throw MalformedMessageException("认证消息缺少整数 message 字段")
        } catch (e: MalformedMessageException) {
            finish()
            throw e
        }
        if (code == HiChainCode.INFORM_MESSAGE) {
            // 对端的错误通知：认证结束，不回包（否则双方会互发通知）。
            // 识别错误通知时字段名区分大小写。
            // 0.3.37：17 到现在还没定死，缺的正是「手机到底收到了什么」。这里把这一帧错误通知的整条原文
            // （不截断、不打码）和解析出来的 JSON 一起写进诊断，离线复算 authId / errorCode / payload 时
            // 不用再猜字段拼法和大小写。
            AuthDiagnostics.emit("0x8080 错误通知原文（${message.length} 字符）：$message")
            AuthDiagnostics.emit("0x8080 解析结果：$root")
            // 手机拒的时候本机走到哪一步，决定了修法：sts 已建说明握手参数已换完，只有 STS-END 验签没过；
            // sts 还是空说明手机在更早的握手上就否了，得看 PAKE 段。sessionKey 有值说明本机已算出会话密钥。
            // 0.3.42：「库内待重配标记」与「本次待确认配对」是两件不同的事，以前统一打印成「待重配=pendingPairing != null」，
            // 日志里那行「待重配=false」其实是「本次没有待确认配对」，容易被读成「本机没标过待重配」，把定因带偏。
            // 这里分开写，并把身份条数、本次是否新生身份摆在同一处，一眼看出还能不能靠换号自救。
            AuthDiagnostics.emit(
                "0x8080 时本机进度：pake=${pake != null} sts=${sts != null} " +
                    "已发STS-START应答=${sts?.startResponseSent == true} " +
                    "sessionKey=${sessionKey?.size ?: -1}B peerTrusted=$peerTrusted " +
                    "库内待重配标记(本次之前)=${reconnectPendingAny()} " +
                    "本次待确认配对=${pendingPairing != null} 本次新生身份=$identityNew " +
                    "库内身份条数=${runCatching { trustStore.localIdentities(serviceId).size }.getOrDefault(-1)}",
            )
            // 0.3.39：17 的成因只有两种——手机按 authId 取到的公钥和本机这次签名用的不是同一把，
            // 或本机这份证明本身算错。前者要看「本机手里到底有几条身份、本次用的是哪一条」，
            // 后者靠 STS 全量参数离线复算。这里把身份清单摆到 17 的同一处现场，不用再去导出里翻。
            emitSelfIdentityList()
            // 0.3.43：把「上一次成功会话长什么样」摆到 17 的同一处现场。以前 17 只有本次视角，
            // 手上没有上次成功时的密钥长度、本机 authId、公钥指纹可比对，只能靠抓包猜到底是手机不认公钥、
            // 还是本机这份证明算错。有了这一行，两者的差别当场可见。
            emitLastSessionMaterial()
            val errorCode = (root["payload"] as? JsonObject)?.get("errorCode").numberAsInt() ?: HcError.INPUT_ERROR.code
            finish()
            // 0.3.22：这里先把本机记录的状态取出来，随失败原因一起带给上层。顺序不能反——标完之后再读，
            // 读到的「待重配」分不清是本次标的还是上次留下的。取不到就当没有（诊断信息，不影响失败判定）。
            val recordWrittenAt = pairingWrittenAtAny()
            var pending = reconnectPendingAny()
            // 0.3.23：拒绝点把真机确认时间与信任库记录数一并带出去，便于自证
            val deniedVerifiedAt = pairingVerifiedAtAny()
            val deniedRecords = runCatching { trustStore.peerRecordCount() }.getOrDefault(0)
            // 0.3.48：车机侧这条旧记录有没有当场作废成功，随失败原因带给上层（会话层据此决定要不要在同一连接上等手机改走输码）。
            var recordRemoved = false
            // 免码回连被手机拒了：手机那边的配对状态和本机的对不上（常见于一次配对认证成功、但会话没跑完，手机没存下密钥）。
            // 不删本机的记录（删了用户在车机上看不出发生过什么），改成标记「待重配」：
            // 这台手机下次按免码回连来时按未信任处理，界面直接给二维码 + 配对码，用户在手机上删掉旧记录再扫码即可。
            if (peerTrusted || pendingPairing != null) {
                // 0.3.22：手机明确回了拒绝（0x8080 / errorCode=17），本机这条记录不能再当已配对去免码回连。
                // 两种情况都要压住免码门禁：
                // ① 本次没输码、按旧记录免码回连被拒：旧记录手机那边已经不认了；
                // ② 本次刚用 PIN 码配对完就被拒：手机没把长期公钥落盘（手机侧 KVStore Not found），
                //    本机若照旧记着，下次又是一轮 TRUSTED_RECONNECT → 0x8080 的死循环。
                // 0.3.30：这里不再 clearPairingVerified。手机回 17 只说明它按 authId 没能验过本机这份证明，
                // 本机记下的真机确认时间不该跟着销毁：作废会把 verifiedAt 搬进 voidedVerifiedAt 后永久变 null，
                // 诊断里只剩「已作废」，看不出这台确认过多长时间，手机侧修好后也没有恢复路径。
                // 免码门禁由下面的 markReconnectPending 关（peerTrusted = 有记录 && 不在待重配），不作废不等于放行。
                // 标不标得上都不改本次的错误上报：写盘失败就下次照旧被拒，不影响本轮。
                // 0.3.48：手机明确回了 17（它按 authId 验不过本机这份证明）时，原厂的做法是当场让车机侧这条
                // 旧记录失效，于是手机删掉车机之后能立刻重新走验证码配对，不会被 0x8080 挡在门外。
                // 这里照做：先真删这条记录（连同待重配标记、配对时间戳一起清），删不掉才退回「只标待重配」。
                // 上面已经取过 recordWrittenAt / deniedVerifiedAt / deniedRecords，删除不影响拒绝点诊断。
                // 0.3.65：口径穷举期间不作废（见 [StsProofVariants.keepPairingRecordOnReject]）——
                // 作废了下一趟就变 NotTrusted，8 套签名口径永远走不到第 1 套。
                // 0.3.72：这里必须整体加括号。`&&` 优先级高于 `||`，原写法等价于
                // `(drop && !keep && 删主键) || 删旧形态键`——只要旧形态键非空，
                // 哪怕 dropStaleRecordOnReject=false 也会去删记录，把「只标待重配」的既有语义打破。
                recordRemoved = dropStaleRecordOnReject &&
                    !StsProofVariants.keepPairingRecordOnReject &&
                    (
                        runCatching { trustStore.removePeer(serviceId, peerIdStore) }.getOrDefault(false) ||
                            (peerIdStoreLegacy?.let {
                                runCatching { trustStore.removePeer(serviceId, it) }.getOrDefault(false)
                            } == true)
                        )
                if (recordRemoved) {
                    pending = false
                    AuthDiagnostics.emit(
                        "车机侧旧配对记录已作废（errorCode=$errorCode）：这台手机下次来按未配对处理，" +
                            "手机删掉车机后可重新扫码/输码配对；剩余记录数=" +
                            runCatching { trustStore.peerRecordCount() }.getOrDefault(-1),
                    )
                } else if (dropStaleRecordOnReject && StsProofVariants.keepPairingRecordOnReject) {
                    // 0.3.68：穷举期既不作废记录，也不标「待重配」。
                    // 0.3.65 只做到「不作废」，却仍然 markReconnectPending；而「待重配」本身就是免码门禁的开关
                    // （isReconnectPending → peerTrusted=false），下一趟手机自连上来会被按未信任处理：
                    // 握手完就收尾，连 STS-START 都不发。12-23 20:40 现场第 8 次试 #8(raw,id=ascii,peer-first)
                    // 被拒后记录了待重配，第 10 次手机连上来只走到「手机按旧记录免码回连被拒（NotTrusted）」，
                    // 穷举断在第 2 套。穷举的本意就是「同一条免码回连通道，换一套签名口径再签一次」，
                    // 这条门禁必须一直开着，直到本轮 12 套走完（finishSweep 之后才恢复旧口径）。
                    pending = false
                    AuthDiagnostics.emit(
                        "口径穷举中：本机配对记录原样保留、不标待重配（errorCode=$errorCode），" +
                            "下一趟手机自连仍是免码回连，按下一套签名口径再试；剩余记录数=" +
                            runCatching { trustStore.peerRecordCount() }.getOrDefault(-1),
                    )
                } else {
                    pending = runCatching {
                        trustStore.markReconnectPending(serviceId, peerIdStore)
                        true
                    }.getOrElse { false }
                    AuthDiagnostics.emit(
                        "车机侧旧配对记录作废失败（errorCode=$errorCode）：退回只标待重配（待重配=$pending）",
                    )
                }
                // 本次会话里攒下的待确认配对一并作废（PIN 刚写、还没被真机复验的那份）。内存清掉只是让本次不再报
                // 「配对已写入」；盘上那条由 markReconnectPending 压住，下次 init 时按未信任处理，不会发 TRUSTED_RECONNECT。
                pendingPairing = null
                trustedPeer = null
                peerTrusted = false
            }
            return listOf(
                AccessoryAction.Failed(
                    AuthFailure.Peer(
                        errorCode = errorCode,
                        peerId = peerAuthId,
                        recordWrittenAt = recordWrittenAt,
                        reconnectPending = pending,
                        verifiedAt = deniedVerifiedAt,
                        recordCount = deniedRecords,
                        // 0.3.26：拒绝点上交代「本机这次到底以哪个 authId、哪把公钥在说话」。
                        // errorCode=17 只有两种可能：手机按 authId 找到了别的公钥，或本次报文算错。
                        // 有这三项就能和手机端记下的 authId、导出头部的身份直接比对，不用再猜。
                        selfAuthId = String(identity.authId, Charsets.US_ASCII),
                        selfKeyFingerprint = LocalAuthId.fingerprint(identity.publicKey),
                        selfIdentityNew = identityNew,
                        // 0.3.48：车机侧那条旧记录是否已当场作废（会话层据此在不结束连接的情况下等手机改走输码）。
                        recordRemoved = recordRemoved,
                    ),
                ),
            )
        }
        return receive(root)
    }

    /**
     * 0.3.39：本机在这个 serviceId 下的全部身份（authId + 公钥指纹），并标出本次签名用的是哪一条。
     *
     * 手机回 17 是「按 authId 取它存的公钥来验本机这份签名」没过。本机若在手上有好几条身份、
     * 或本次用的那条跟配对当时落库的不是同一条，现象一模一样，所以现场必须能一眼看出用了几条、用的哪条。
     * 只读；读不到只记一行，不影响失败判定。
     */
    private fun emitSelfIdentityList() {
        val current = runCatching { String(selfId, Charsets.US_ASCII) }.getOrNull()
        val list = runCatching { trustStore.localIdentities(serviceId) }.getOrElse { error ->
            AuthDiagnostics.emit("本机身份清单：读不到（${error.javaClass.simpleName}）")
            return
        }
        AuthDiagnostics.emit(
            "本机身份清单（共 ${list.size} 条，本次 authId=$current）：" +
                if (list.isEmpty()) {
                    "空"
                } else {
                    list.joinToString("；") { identity ->
                        val authId = String(identity.authId, Charsets.US_ASCII)
                        "authId=$authId 指纹=${LocalAuthId.fingerprint(identity.publicKey)}" +
                            if (authId == current) "[本次使用]" else ""
                    }
                },
        )
    }

    /**
     * 0.3.43：把手上的「上一次成功会话」材料打出来，并与本次现场并排比对。
     *
     * 只读；读不到只记一行，绝不影响失败判定。旧版本没有这份记录，会明确说「无记录」，
     * 免得下一次看日志的人误以为材料丢了。
     */
    private fun emitLastSessionMaterial() {
        val last = firstPeerHit { key -> runCatching { trustStore.findSessionMaterial(serviceId, key) }.getOrNull() }
        if (last == null) {
            AuthDiagnostics.emit("上次成功会话：无记录（0.3.43 起认证成功才落材料，之前成功的趟没有）")
            return
        }
        AuthDiagnostics.emit(last.describe())
        val nowAuthId = runCatching { String(identity.authId, Charsets.US_ASCII) }.getOrNull()
        val nowFp = runCatching { LocalAuthId.fingerprint(identity.publicKey) }.getOrNull()
        AuthDiagnostics.emit(
            "本次与上次成功会话比对：本机authId一致=${last.selfAuthId == nowAuthId} " +
                "本机公钥一致=${last.selfKeyFingerprint == nowFp} " +
                "手机authId一致=${last.peerAuthId == peerAuthId}",
        )
    }

    /**
     * 0.3.43：把一次成功会话的材料写进信任库（指纹与参数，不落密钥本体）。
     *
     * 顺序敏感：必须在本轮 `finish()` 擦掉 pake / sts 之前调用，否则说不清本次走的是 STS 还是 PAKE。
     * 写不进去只记一行：这只是旁路材料，不能因为存储失败把已经成功的认证判成失败。
     */
    private fun recordSessionMaterial(key: ByteArray?) {
        val raw = key ?: return
        val usedPake = pake != null
        val usedSts = sts != null
        val mode = when {
            usedSts && usedPake -> "STS+PAKE"
            usedSts -> "STS"
            usedPake -> "PAKE"
            else -> "UNKNOWN"
        }
        val material = runCatching {
            SessionMaterial(
                succeededAt = System.currentTimeMillis(),
                mode = mode,
                keyLength = raw.size,
                keyFingerprint = SessionMaterial.fingerprint(raw),
                selfAuthId = String(identity.authId, Charsets.US_ASCII),
                selfKeyFingerprint = LocalAuthId.fingerprint(identity.publicKey),
                peerAuthId = this.peerAuthId,
            )
        }.getOrNull() ?: return
        runCatching { trustStore.recordSessionMaterial(serviceId, peerIdStore, material) }
            .onFailure { AuthDiagnostics.emit("成功会话材料没写进去：${it.javaClass.simpleName}") }
            .onSuccess { AuthDiagnostics.emit("成功会话材料已固化：$mode ${raw.size}B 指纹=${material.keyFingerprint}") }
    }

    private fun receive(root: JsonObject): List<AccessoryAction> {
        val actions = ArrayList<AccessoryAction>(2)
        var receivedCode = 0
        var reply: String? = null
        var error: HcError? = null
        var silent = false
        var failureDetail: String? = null
        try {
            // 认证库按不区分大小写的字段名重新读 message（与入口处的区分大小写检查各自独立）。
            val code = root.field("message").numberAsInt() ?: -1
            val parsed = deserialize(code, root)
            receivedCode = code
            val nav = navigate(code)
            checkMessageSupport(nav, parsed)
            buildObject(nav)
            reply = process(parsed)
        } catch (f: HcFailure) {
            error = f.error
            failureDetail = f.detail
        } catch (f: SilentFailure) {
            error = f.error
            silent = true
        }
        if (error != null) {
            if (!silent) actions += AccessoryAction.Send(HiChainBuild.inform(error.code))
            lastState = state
            state = State.OVER
            finish()
            actions += AccessoryAction.Failed(AuthFailure.Local(error, failureDetail))
            return actions
        }
        actions += AccessoryAction.Send(reply!!)
        setResult(receivedCode, actions)
        return actions
    }

    // ---------------------------------------------------------------- 解析与分发

    private sealed class Parsed {
        class PakeStart(val request: PakeStartRequest) : Parsed()
        class PakeEnd(val request: PakeEndRequest) : Parsed()
        class Exchange(val request: ExchangeMessage) : Parsed()
        class StsStart(val request: StsStartRequest) : Parsed()
        class StsEnd(val request: StsEndRequest) : Parsed()

        /** 应答类消息：只校验格式，后面按原库流程报错。 */
        class Response(val code: Int) : Parsed()
    }

    private fun deserialize(code: Int, root: JsonObject): Parsed {
        // 0.3.74：配对阶段（PAKE / 交换）的原文一直没留证。手机侧那句
        // `addMultiMembersExt [HICHAIN] fail ... ret:8195` 与 `not found by authId`
        // 要看它这一步到底带了什么（pkgName / serviceType / 设备信息），缺了只能靠猜。
        // 只落这三类请求，STS 有专行，避免日志翻倍。
        if (code == HiChainCode.PAKE_REQUEST || code == HiChainCode.PAKE_CLIENT_CONFIRM ||
            code == HiChainCode.EXCHANGE_REQUEST
        ) {
            val raw = runCatching { CompactJson.write(root) }.getOrDefault("")
            AuthDiagnostics.emit(
                "配对报文原文(0x${Integer.toHexString(code)}，${raw.length}字符)=${raw.take(2000)}",
            )
        }
        // 原库把 -1 当作「没取到 message」；payload 字段缺失也在识别消息类型之前就失败。
        if (code == -1) throw HcFailure(HcError.BUILD_OBJECT_FAILED)
        val payloadElement = root.field("payload") ?: throw HcFailure(HcError.BUILD_OBJECT_FAILED)
        val payload = payloadElement as? JsonObject
        fun <T> parse(block: (JsonObject) -> T): T {
            if (payload == null) throw HcFailure(HcError.BUILD_OBJECT_FAILED)
            return try {
                block(payload)
            } catch (e: MalformedMessageException) {
                throw HcFailure(HcError.BUILD_OBJECT_FAILED)
            }
        }
        return when (code) {
            HiChainCode.PAKE_REQUEST -> Parsed.PakeStart(parse(HiChainParse::pakeRequest))
            HiChainCode.PAKE_CLIENT_CONFIRM -> Parsed.PakeEnd(parse(HiChainParse::pakeClientConfirm))
            HiChainCode.EXCHANGE_REQUEST -> Parsed.Exchange(parse(HiChainParse::exchange))
            HiChainCode.AUTH_START_REQUEST -> Parsed.StsStart(parse(HiChainParse::authStartRequest))
            HiChainCode.AUTH_ACK_REQUEST -> Parsed.StsEnd(parse(HiChainParse::authAckRequest))
            HiChainCode.PAKE_RESPONSE, HiChainCode.PAKE_SERVER_CONFIRM_RESPONSE, HiChainCode.EXCHANGE_RESPONSE,
            HiChainCode.AUTH_START_RESPONSE, HiChainCode.AUTH_ACK_RESPONSE -> {
                parse { HiChainParse.validateResponse(code, it) }
                Parsed.Response(code)
            }
            // 授权增删、安全克隆不支持：按「解析失败」处理。
            HiChainCode.ADD_AUTHINFO_REQUEST, HiChainCode.REMOVE_AUTHINFO_REQUEST,
            HiChainCode.ADD_AUTHINFO_RESPONSE, HiChainCode.REMOVE_AUTHINFO_RESPONSE,
            HiChainCode.SEC_CLONE_START_REQUEST, HiChainCode.SEC_CLONE_ACK_REQUEST,
            -> throw HcFailure(HcError.BUILD_OBJECT_FAILED)
            else -> throw HcFailure(HcError.UNKNOW_MESSAGE)
        }
    }

    private enum class Modular { PAKE, STS, EXCHANGE, OTHER }

    private class Nav(val modular: Modular, val step: Int, val isRequest: Boolean)

    private fun navigate(code: Int): Nav {
        val modular = when (code and 0x7FFF) {
            HiChainCode.PAKE_REQUEST, HiChainCode.PAKE_CLIENT_CONFIRM -> Modular.PAKE
            HiChainCode.EXCHANGE_REQUEST -> Modular.EXCHANGE
            HiChainCode.AUTH_START_REQUEST, HiChainCode.AUTH_ACK_REQUEST -> Modular.STS
            else -> Modular.OTHER
        }
        return Nav(modular, code and 0xF, code and 0x8000 == 0)
    }

    private fun checkMessageSupport(nav: Nav, parsed: Parsed) {
        val stateOk = if (nav.modular == Modular.PAKE || nav.modular == Modular.STS) {
            state == State.INIT || state == State.KEY_AGREEMENT ||
                lastState == State.INIT || lastState == State.KEY_AGREEMENT
        } else {
            state == State.KEY_AGREEMENT || state == State.OPERATION ||
                lastState == State.KEY_AGREEMENT || lastState == State.OPERATION
        }
        if (!stateOk) throw HcFailure(HcError.STATE_ERROR)

        val op = when (parsed) {
            is Parsed.PakeStart -> parsed.request.operationCode.takeIf {
                it == HcOperation.BIND || it == HcOperation.AUTH_KEY_AGREEMENT
            } ?: INVALID_OPERATION
            is Parsed.StsStart -> parsed.request.operationCode.takeIf { it in STS_OPERATIONS } ?: INVALID_OPERATION
            else -> HcOperation.NO_OPERATION
        }
        when (op) {
            INVALID_OPERATION -> throw HcFailure(HcError.OPERATION_CODE_ERROR)
            HcOperation.NO_OPERATION -> if (!isLegal(operationCode, nav.modular)) throw HcFailure(HcError.MESSAGE_INCONSISTENCY)
            else -> {
                if (!confirm(op)) throw HcFailure(HcError.SERVICE_CONFIRM_ERROR)
                operationCode = op
            }
        }
    }

    /** 放行规则（见类说明）。 */
    private fun confirm(op: Int): Boolean = when (op) {
        HcOperation.BIND -> pin != null
        HcOperation.AUTHENTICATE -> peerTrusted
        else -> false
    }

    private fun isLegal(op: Int, modular: Modular): Boolean = when (modular) {
        Modular.PAKE -> op == HcOperation.BIND || op == HcOperation.AUTH_KEY_AGREEMENT
        Modular.EXCHANGE -> op == HcOperation.BIND
        Modular.STS -> op in STS_OPERATIONS
        Modular.OTHER -> false
    }

    /** 按需创建子协议对象；PAKE 与 STS 互斥。 */
    private fun buildObject(nav: Nav) {
        when (nav.modular) {
            Modular.PAKE -> if (nav.isRequest) {
                if (pake == null) {
                    if (sts != null) throw HcFailure(HcError.REPEATED_REFERENCE)
                    pake = PakeServer(pin ?: ByteArray(0), SESSION_KEY_LENGTH, selfIdProtocol, random)
                }
            } else if (!pakeClientBuilt) {
                if (sts != null) throw HcFailure(HcError.REPEATED_REFERENCE)
                pakeClientBuilt = true
            }
            Modular.STS -> if (nav.isRequest) {
                if (sts == null) {
                    if (pake != null || pakeClientBuilt) throw HcFailure(HcError.REPEATED_REFERENCE)
                    sts = StsServer(selfIdProtocol, peerIdProtocol, SESSION_KEY_LENGTH, identity, random, stsRawProof) {
                        // 待重配的也拿记录里的公钥去验：车机不抢先判「未信任」，让手机侧自己把这次免码拒掉。
                        trustedPeer?.publicKey
                    }
                }
            } else {
                // 车机一侧没有 STS 客户端；能走到这里时 STS 服务端必然已存在，原库在此报互斥。
                throw HcFailure(HcError.REPEATED_REFERENCE)
            }
            Modular.EXCHANGE, Modular.OTHER -> Unit
        }
    }

    private fun process(parsed: Parsed): String = when (parsed) {
        is Parsed.PakeStart -> pake!!.startResponse(parsed.request)
        is Parsed.PakeEnd -> pake!!.endResponse(parsed.request).also { sessionKey = pake!!.serviceKey.copyOf() }
        is Parsed.Exchange -> exchange(parsed.request)
        is Parsed.StsStart -> sts!!.startResponse(parsed.request)
        is Parsed.StsEnd -> {
            AuthDiagnostics.emit(
                "收到 STS-END（手机发来的验收报文）：authData(${parsed.request.authData.size}B)=" +
                    parsed.request.authData.diagHex(),
            )
            sts!!.endResponse(parsed.request).also {
            sessionKey = sts!!.serviceKey.copyOf()
            // 手机回了 ACK（AUTH_ACK）：这是「它真的拿到了本机公钥」的直接证据，比会话进数据通道更硬。
            // 写不进去就按本次没配对处理并回错误通知，别让手机以为配对成功。
            if (pendingPairing != null && !confirmPairing()) throw HcFailure(HcError.SAVE_LTPK_FAILED)
                // 0.3.23：STS 结束不再当“真机确认”。本链路手机从不回 AUTH_ACK（0x0012），
                // 耐久性确认改由“会话跑进数据通道”时的 noteFullyConnected 来写 verifiedAt。
                pairingNote = (pairingNote ?: "本次配对已写库") + "；STS 流程结束（真机确认待数据通道建立）"
            // 顺手记一下这台手机的最后连接时间（失败不影响认证）。
            runCatching { trustStore.noteConnected(serviceId, peerIdStore) }
        }
        }
        is Parsed.Response -> when (parsed.code) {
            // 应答类消息会落到新建的客户端子对象上，它还在初始态，原库报协议状态错误。
            HiChainCode.PAKE_RESPONSE, HiChainCode.PAKE_SERVER_CONFIRM_RESPONSE -> throw HcFailure(HcError.PROTOCOL_STATE_ERROR)
            // 原库在这里会空指针崩溃，不回包；这里同样不回包，按失败结束。
            HiChainCode.EXCHANGE_RESPONSE -> throw SilentFailure(HcError.PAKE_OBJECT_ERROR)
            else -> throw HcFailure(HcError.INNER_ERROR)
        }
    }

    private fun exchange(request: ExchangeMessage): String {
        val server = pake ?: throw HcFailure(HcError.PAKE_OBJECT_ERROR)
        val result = ExchangeServer.respond(server, request, identity, random)
        val peer = try {
            TrustedPeer(serviceId, result.peerAuthId, result.peerPublicKey)
        } catch (e: IllegalArgumentException) {
            throw HcFailure(HcError.SAVE_LTPK_FAILED)
        }
        // 这里先不写库：交换成功只说明两边算出了同一把密钥，手机要等会话跑起来才把车机公钥存下来。
        // 早写会出现「车机自认已配对、手机没存下车机公钥」，下次免码回连被手机以 errorCode=17 拒掉。
        // 所以先把配对结果记着，等会话真的进了数据通道再落库（[confirmPairing]，调用点是
        // HiCarAuthSession.onDataChannelEntered）；手机回 AUTH_ACK（0x0012）时也顺手落库。
        pendingPairing = peer
        // 0.3.58：配对这一刻把「下发给手机的那份身份」记进诊断。
        // 回连被 17 拒时以前只有「本次用的指纹」，没有「配对时下发的指纹」，两者比不出来，
        // 只能靠猜是手机侧没存、还是车机换了身份。这一行让下一条日志能直接判死。
        AuthDiagnostics.emit(
            "交换应答已下发（手机据此保存本机车机公钥）：本机 authId=${String(identity.authId, Charsets.US_ASCII)} " +
                "公钥指纹=${LocalAuthId.fingerprint(identity.publicKey)}；" +
                "手机 authId=${String(result.peerAuthId, Charsets.US_ASCII)} " +
                "公钥指纹=${LocalAuthId.fingerprint(result.peerPublicKey)}",
        )
        return result.response
    }

    override val hasPendingPairing: Boolean get() = pendingPairing != null

    /**
     * 0.3.54：PIN 配对当场落库。
     *
     * 为什么不再等数据通道：12-17 实车日志里，车主第二次连时手机弹了配对码、也验过了，但热点那条路
     * 始终没把手机连上车机端口 —— 数据通道永远建立不起来，配对记录就一直没写库，于是**每次连都要再输一遍码**。
     * 车主亲手输码成功时，手机侧必然已经把车机公钥存下（PIN 就是人工确认），这时候落库不会再重现 0.3.23 的
     * `errorCode=17`；万一真被拒，[confirmPairing] 会把记录压成「待重配」，下次按未配对处理，不会卡在脏记录上。
     *
     * 真机确认时间照旧只在首帧视频后写（[noteFirstVideoFrame]），这里只写「记录已写下」。
     */
    private fun confirmPinPairingEarly() {
        if (pendingPairing == null) return
        val confirmed = runCatching { confirmPairing() }.getOrDefault(false)
        pairingNote = (pairingNote ?: if (confirmed) "本次配对已写库" else "本次配对没写进库") +
            "；PIN 配对已完成（手机已验码并交换公钥），真机确认待首帧视频"
        AuthDiagnostics.emit(
            "PIN 配对落库：${if (confirmed) "已写入" else "写入失败"}；${pairingDetail ?: "无细节"}"
        )
    }

    /**
     * 把待确认的配对结果写库，返回是否真的写了。
     *
     * 调用点有两处，都发生在「手机已经把车机公钥存下来」之后：
     * 1. 会话跑进数据通道（`HiCarAuthSession.onDataChannelEntered`）——主路径。实机手机压根不发
     *    AUTH_ACK（0x0012），只靠 2 会把配对记录永远卡住（0.3.17 的重连不稳定就是这么来的）；
     * 2. 手机真回了 AUTH_ACK（0x0012）——顺手落库，跳过数据通道那一步。
     *
     * 认证子通道关掉本身不算确认：那可能发生在手机存下车机公钥之前（实测下一次免码回连会被手机以
     * errorCode=17 拒掉）。所以没被确认过的会话不写库，这台手机下次按免码回连来时本机没有记录，
     * 按未信任给二维码 + 配对码重新配对。
     */
    override fun confirmPairing(): Boolean {
        val peer = pendingPairing ?: return false
        pendingPairing = null
        return try {
            trustStore.commitPairing(identity, peer)
            // 0.3.22：记下这条记录是几点写进库的。手机那边往往晚一拍才确认（要等下次免码回连真正跑通），
            // 有了写入时刻，诊断里才能直接对出「车机 07:00:33 就把记录写下了，手机 07:28 报不认识」这种错位。
            runCatching { trustStore.markPairingWritten(serviceId, peer.authId, System.currentTimeMillis()) }
            // 0.3.22 耐久性验证第一关：写完立刻读回来比对。
            // 手机端的问题恰恰是「保存动作发了、库里查不到」（KVStore Not found），车机这边不能只凭 commitPairing 没抛异常
            // 就认为写成功了——写失败、或写出半条坏记录，下次免码回连都会被手机以 errorCode=17 拒掉。
            // 读不回来或公钥对不上，就当本次没配对：压成待重配，下次走输码/扫码。
            val readBack = runCatching { trustStore.findPeer(serviceId, peer.authId) }.getOrNull()
            // 0.3.23：回读公钥这一环要能自证，明确写出“读回成功/失败、公钥是否一致”
            val keyMatches = readBack != null && readBack.publicKey.contentEquals(peer.publicKey)
            pairingNote = when {
                readBack == null -> "写库后回读失败：信任库里找不到这条配对记录"
                !keyMatches -> "写库后回读成功，但库里的公钥与本次不一致"
                else -> "写库后回读成功，公钥一致"
            }
            if (!keyMatches) {
                runCatching { trustStore.markReconnectPending(serviceId, peer.authId) }
                return false
            }
            // 第二关（真正的耐久性验证）在这次的 [Parsed.StsEnd] 里：同一台手机用长期公钥对本机验签成功，
            // 才 markPairingVerified 记下「真机确认时刻」。PIN 刚写完时这条记录只是「写下了」，还没被真机复验过。
            // 重新配对成功：之前的「待重配」标记作废。
            trustStore.clearReconnectPending(serviceId, peer.authId)
            trustStore.noteConnected(serviceId, peer.authId)
            true
        } catch (e: Exception) {
            // 写不进去：本次按没配对处理，手机下次来还是走输码配对。
            false
        }
    }

    /**
     * 会话真的跑进数据通道了：这台手机这次是完整成功的，免码回连留下的「待重配」标记到这里才清。
     *
     * 不能在认证成功（`Parsed.StsEnd`）就清：那时只是算出会话密钥，后面 P2P、投屏还可能失败，
     * 标一清，界面上「先在手机上删掉这台车机再重配」的提示就闪一下没了，用户根本抓不住。
     *
     * 0.3.24：这里**不再写**真机确认时间。0.3.23 实机日志显示这一步与写库在同一秒内
     * （17:35:42.585 写库 → 17:35:42.628 DataChannelNegotiated），等于「写完即视为已确认」，
     * 下次免码回连照样被手机以 Peer(17) 拒掉。确认时间改由 [noteFirstVideoFrame] 写。
     */
    override fun noteFullyConnected() {
        // 0.3.23：耐久性确认改用真实成功信号；0.3.24 起往后挪到首帧视频（[noteFirstVideoFrame]）。
        pairingNote = (pairingNote ?: "本次配对已写库") + "；数据通道已建立（真机确认待首帧视频）"
        runCatching { trustStore.clearReconnectPending(serviceId, peerIdStore) }
        runCatching { trustStore.noteConnected(serviceId, peerIdStore) }
    }

    /**
     * 0.3.24：首帧视频真的解出来了——整条链路唯一「手机确实把车机当已配对设备并真投上屏」的证据。
     *
     * 只有这里写 verifiedAt；免码门禁只看它，因此「写库 → 可信」的循环被切断：
     * 写完库但没投上屏的记录永远拿不到确认时间，下次只能走 PIN/扫码。
     *
     * 置位成功/失败都要单独打一条日志（见 `pairingDetail` 与上层 diag），与写库日志分点核对。
     */
    override fun noteFirstVideoFrame(): Long? {
        if (firstFrameConfirmed) return null
        firstFrameConfirmed = true
        val now = System.currentTimeMillis()
        val marked = runCatching { trustStore.markPairingVerified(serviceId, peerIdStore, now) }
        // 成功/失败分开写清楚：写成功才带 verifiedAt=epoch（上层另有一条单独的 diag 日志，行首就是这句）。
        pairingNote = (pairingNote ?: "本次配对已写库") + "；首帧视频已建立，真机确认时间写入" +
            if (marked.isSuccess) "成功（verifiedAt=$now）" else "失败（信任库没落盘，下次仍按未确认处理）"
        runCatching { trustStore.noteConnected(serviceId, peerIdStore) }
        // 0.3.43：上次成功会话再补一笔「真的投上屏了」。分清「认证成功但没投屏」与「连屏也通了」，
        // 下一次 17 时就能判断手机是不是根本没过免码门禁，而不是本机材料的问题。
        runCatching { trustStore.noteSessionFirstFrame(serviceId, peerIdStore, now) }
        return if (marked.isSuccess) now else null
    }

    /**
     * 会话已经结束（交换阶段就出了成功结果）之后再来的 ACK：只当配对确认用，不回包。
     * 消息不合规、或本来就没有待确认的配对，都当没这条 ACK，不影响已经发出去的会话密钥。
     */
    private fun confirmPairingIfAck(message: String): List<AccessoryAction> {
        if (pendingPairing == null) return emptyList()
        val code = runCatching { parseJsonObject(message, "认证消息")["message"].strictInt() }.getOrNull()
        if (code != HiChainCode.AUTH_ACK_REQUEST) return emptyList()
        // 写不进去：配对记录不落地，报本地错误让上层提示重配。
        return if (confirmPairing()) {
            // 手机主动回了 AUTH_ACK：这条记录当场就算被真机确认过（不必再等下次免码回连）。
            // 0.3.23：AUTH_ACK 只算“写库确认”，不再当耐久性证明
            pairingNote = (pairingNote ?: "本次配对已写库") + "；手机回了 AUTH_ACK（0x0012）"
            emptyList()
        } else {
            listOf(AccessoryAction.Failed(AuthFailure.Local(HcError.SAVE_LTPK_FAILED)))
        }
    }

    private fun setResult(receivedCode: Int, actions: MutableList<AccessoryAction>) {
        val (mapped, target) = when (receivedCode) {
            HiChainCode.PAKE_REQUEST, HiChainCode.AUTH_START_REQUEST -> HcResult.KEY_AGREEMENT_PROCESSING to State.KEY_AGREEMENT
            HiChainCode.PAKE_CLIENT_CONFIRM, HiChainCode.AUTH_ACK_REQUEST -> HcResult.KEY_AGREEMENT_END to State.OPERATION
            HiChainCode.EXCHANGE_REQUEST -> HcResult.END_SUCCESS to State.OVER
            else -> return
        }
        val result = if (target == State.OPERATION &&
            (operationCode == HcOperation.AUTHENTICATE || operationCode == HcOperation.AUTH_KEY_AGREEMENT)
        ) {
            if (state != State.OVER) {
                lastState = state
                state = State.OVER
            }
            HcResult.END_SUCCESS
        } else {
            if (state != target) {
                lastState = state
                state = target
            }
            mapped
        }
        if (result == HcResult.END_SUCCESS) {
            // 0.3.54：PIN 配对（车主亲手输了连接码）走到这里，手机已经验完码、也交换了公钥，就当场落库，
            // 不再等数据通道 —— 热点没连上时它永远不来，配对记录就一直空着，每次连都要再输一遍码。
            if (pin != null) confirmPinPairingEarly()
            val key = sessionKey
            sessionKey = null
            // 0.3.43：STS/PAKE 一成功就把这次会话的材料固化下来（指纹与参数，不落密钥本体）。
            // 必须先记：finish() 会把 pake / sts 擦掉，之后就没法说清本次走的哪条路。
            recordSessionMaterial(key)
            finish()
            // 0.3.26：会话密钥长度不再死盯 16。免码回连的 STS 结束密钥长度由手机在开始请求里声明
            // （见 StsServer.requestedKeyLength），手机要 32 字节时本机也导 32 字节；只校验落在协议
            // 允许区间内，否则「自己按请求算出的密钥」会被这里判成 INNER_ERROR，手机那头照样认证失败。
            actions += if (key != null && key.size in HiChainLimits.KEY_LENGTH_MIN..HiChainLimits.KEY_LENGTH_MAX) {
                AccessoryAction.Succeeded(key)
            } else {
                AccessoryAction.Failed(AuthFailure.Local(HcError.INNER_ERROR))
            }
        } else {
            actions += AccessoryAction.Progress(result)
        }
    }

    private fun finish() {
        isFinished = true
        pake?.wipe()
        sts?.wipe()
    }

    /** 原库在这种情形下不回包（会崩溃）。 */
    private class SilentFailure(val error: HcError) : RuntimeException() {
        override fun fillInStackTrace(): Throwable = this
    }

    private enum class State { INIT, KEY_AGREEMENT, OPERATION, OVER }

    companion object {
        /** 会话密钥长度（字节）。 */
        const val SESSION_KEY_LENGTH = 16

        private const val INVALID_OPERATION = -1
        private val STS_OPERATIONS = setOf(
            HcOperation.AUTHENTICATE, HcOperation.ADD_AUTHINFO, HcOperation.REMOVE_AUTHINFO,
            HcOperation.UNBIND, HcOperation.SEC_CLONE_OP,
        )

        /** 用同一个信任库和随机源创建认证器的工厂。 */
        fun factory(
            trustStore: TrustStore,
            random: SecureRandom,
            dropStaleRecordOnReject: Boolean = false,
        ): AccessoryAuthenticatorFactory =
            AccessoryAuthenticatorFactory { config ->
                KotlinAccessoryAuthenticator(config, trustStore, random, dropStaleRecordOnReject)
            }

        /**
         * 预热：加载密码相关的类并生成曲线运算的预计算表（首次使用时才做，老车机上可能要几百毫秒）。
         * 同步执行，不开线程；建议平台层在应用启动后挑个后台线程调用一次，避免拖慢手机的首次握手应答。
         */
        fun warmUp() {
            Ed25519Keys.sign(ByteArray(Ed25519Keys.KEY_LENGTH), ByteArray(0))
            X25519Keys.publicKey(ByteArray(X25519Keys.KEY_LENGTH))
            Modp.modPow(byteArrayOf(2), byteArrayOf(2), Modp.LENGTH_3072)
            HiChainBuild.inform(0)
        }
    }
}
