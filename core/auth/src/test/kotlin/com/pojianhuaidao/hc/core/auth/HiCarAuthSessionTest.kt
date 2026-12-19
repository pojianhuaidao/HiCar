package com.pojianhuaidao.hc.core.auth

import com.pojianhuaidao.hc.core.common.MalformedMessageException
import com.pojianhuaidao.hc.core.common.toHex
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 外层会话：认证 TCP 字节流的分帧、设备握手与 `oper_type=3` 封装。
 * 期望字节按 Python json.dumps(..., ensure_ascii=False, separators=(",", ":")) 的紧凑输出生成，见向量里的 envelope 一节。
 */
class HiCarAuthSessionTest {
    private val env = Vectors.envelope
    private val carInfo: Map<String, String> = env["carInfo"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content }

    private fun session(
        store: TrustStore,
        seed: String,
        pin: String? = Synthetic.PIN,
        info: (PhoneHandshake) -> Map<String, String> = { carInfo },
        repairStalePairing: Boolean = false,
    ) = HiCarAuthSession(
        HiCarAuthConfig(Synthetic.SERVICE, Synthetic.CAR_ID, env["version"]!!.jsonPrimitive.content, pin),
        KotlinAccessoryAuthenticator.factory(store, SequenceRandom(seed), dropStaleRecordOnReject = repairStalePairing),
        SecureRandom(),
        deviceInfo = info,
        repairStalePairing = repairStalePairing,
    )

    private fun handshake(hasPin: Boolean, usb: Boolean = true, deviceId: String = Synthetic.PHONE_ID, extra: String = ""): String {
        val body = "{\"deviceId\":\"$deviceId\",\"has_pin\":$hasPin,\"usb_connection\":$usb,\"next\":\"1\"$extra}"
        return phoneEnvelope(1, body)
    }

    private fun bytes(text: String) = text.toByteArray(Charsets.UTF_8)

    private fun List<HiCarAuthAction>.sentText() = filterIsInstance<HiCarAuthAction.Send>().map { it.bytes.toString(Charsets.UTF_8) }

    /** 手机回的 AUTH_ACK（0x0012 = 18）：只是配对确认的快路径，主路径是会话进数据通道。内容只需要消息码。 */
    private fun ackMessage() = "{\"message\":18}"

    private fun pairedStore(): InMemoryTrustStore {
        val store = InMemoryTrustStore()
        val s = session(store, Vectors.string(Vectors.scenario("pair"), "carSeed"))
        s.feed(bytes(handshake(true)))
        for (m in Vectors.phoneMessages("pair")) s.feed(bytes(phoneEnvelope(3, m)))
        assertTrue(s.isFinished)
        // 实机上手机不发 AUTH_ACK（0x0012）：配对记录挂在「会话跑进数据通道」这一步。
        s.onDataChannelEntered()
        assertEquals(1, store.snapshot().peers.size)
        // 0.3.24：写库不再等于真机确认，确认时间只由首帧视频写；这里补上首帧，模拟「真投上屏了」。
        s.onFirstVideoFrame()
        return store
    }

    @Test
    fun pinPairingThroughEnvelopesMatchesPrototypeShell() {
        val store = InMemoryTrustStore()
        var seen: PhoneHandshake? = null
        val s = session(store, Vectors.string(Vectors.scenario("pair"), "carSeed"), info = { seen = it; carInfo })
        val first = s.feed(bytes(handshake(true, extra = ",\"deviceParams\":{\"supportDesktops\":[1,2,3]}")))
        assertEquals(listOf(env["handshakeWithPin"]!!.jsonPrimitive.content), first.sentText())
        val answered = assertIs<HiCarAuthAction.HandshakeAnswered>(first.last())
        assertEquals(AuthMode.PIN_PAIRING, answered.mode)
        assertEquals(Synthetic.PIN, answered.pinCode)
        assertEquals(Synthetic.PHONE_ID, seen!!.deviceId)
        assertEquals(listOf(1, 2, 3), seen!!.data["deviceParams"]!!.jsonObject["supportDesktops"]!!.jsonArray.map { it.jsonPrimitive.content.toInt() })

        val expected = Vectors.strings(env["wrapped"]!!.jsonObject["pair"])
        val sent = ArrayList<String>()
        var last: HiCarAuthAction? = null
        for (m in Vectors.phoneMessages("pair")) {
            val actions = s.feed(bytes(phoneEnvelope(3, m)))
            sent += actions.sentText()
            last = actions.lastOrNull()
        }
        assertEquals(expected, sent)
        // 外层长度（版本串取 18 个字符时）
        assertEquals(listOf(1053, 188, 747), sent.map { bytes(it).size })
        val success = assertIs<HiCarAuthAction.Succeeded>(last)
        assertEquals(Vectors.string(Vectors.scenario("pair"), "sessionKey"), success.sessionKey.toHex())
        assertEquals(AuthMode.PIN_PAIRING, success.mode)
        assertEquals(Synthetic.PHONE_ID, success.peerAuthId)
        assertTrue(s.isFinished)
        assertEquals(emptyList(), s.feed(bytes(handshake(true))))
    }

    @Test
    fun authChannelClosedThenDataChannelWritesPairing() {
        val store = InMemoryTrustStore()
        val s = session(store, Vectors.string(Vectors.scenario("pair"), "carSeed"))
        s.feed(bytes(handshake(true)))
        for (m in Vectors.phoneMessages("pair")) s.feed(bytes(phoneEnvelope(3, m)))
        assertTrue(s.isFinished)
        // 实机上的顺序：手机先把认证子通道关掉（就是它在说“认证完事了”）。
        // 0.3.54：握手成功那一刻已当场落库，关闭这一刻不再提示「配对记录还没写」。
        val closed = s.onConnectionClosed()
        assertEquals(emptyList(), closed)
        assertEquals(1, store.snapshot().peers.size)
        // 关完认证子通道，手机才来商量数据通道：记录早写好了，这里不重复写、也不再多出提示。
        val entered = s.onDataChannelEntered()
        assertEquals(emptyList(), entered)
        assertEquals(1, store.snapshot().peers.size)
        // 关通道以后再补 ACK 也不作数（连接已经关了），但也别把已有记录弄坏。
        assertEquals(emptyList(), s.feed(bytes(phoneEnvelope(3, ackMessage()))))
        assertEquals(1, store.snapshot().peers.size)
    }

    @Test
    fun closeBeforeAuthFinishedWritesNothing() {
        val store = InMemoryTrustStore()
        val s = session(store, Vectors.string(Vectors.scenario("pair"), "carSeed"))
        s.feed(bytes(handshake(true)))
        // 交换还没跑完手机就把通道关了：按失败处理，谁也别想拿它写配对记录。
        val closed = s.onConnectionClosed()
        assertTrue(closed.any { it is HiCarAuthAction.Failed })
        assertEquals(0, store.snapshot().peers.size)
        // 失败之后再来一句「进数据通道」也不作数。
        assertEquals(emptyList(), s.onDataChannelEntered())
        assertEquals(0, store.snapshot().peers.size)
        assertEquals(0, store.snapshot().identities.size)
    }

    @Test
    fun enteringDataChannelWritesPairing() {
        val store = InMemoryTrustStore()
        val s = session(store, Vectors.string(Vectors.scenario("pair"), "carSeed"))
        s.feed(bytes(handshake(true)))
        for (m in Vectors.phoneMessages("pair")) s.feed(bytes(phoneEnvelope(3, m)))
        assertTrue(s.isFinished)
        // 0.3.54：握手成功那一刻就落库，不再等数据通道。
        assertEquals(1, store.snapshot().peers.size)
        // 手机接受车机给的数据通道、开始组网：记录已经有了，这一步不重复写。
        val actions = s.onDataChannelEntered()
        assertEquals(emptyList(), actions)
        assertEquals(1, store.snapshot().peers.size)
        // 重发协商再来一遍不重复写、也不报错。
        assertEquals(emptyList(), s.onDataChannelEntered())
        assertEquals(1, store.snapshot().peers.size)
    }

    @Test
    fun lateAckAfterSuccessKeepsPairingAlreadyWritten() {
        val store = InMemoryTrustStore()
        val s = session(store, Vectors.string(Vectors.scenario("pair"), "carSeed"))
        s.feed(bytes(handshake(true)))
        for (m in Vectors.phoneMessages("pair")) s.feed(bytes(phoneEnvelope(3, m)))
        assertTrue(s.isFinished)
        // 0.3.54：握手成功那一刻就落库，不再等这条晚到的 ACK。
        assertEquals(1, store.snapshot().peers.size)
        // 交换阶段已经出了成功结果，手机随后补一条 AUTH_ACK：记录早写好了，这条 ACK 静默忽略。
        assertEquals(emptyList(), s.feed(bytes(phoneEnvelope(3, ackMessage()))))
        assertEquals(1, store.snapshot().peers.size)
        assertEquals(emptyList(), s.onConnectionClosed())
    }

    @Test
    fun stalePairingRejectionCoversNotTrustedAndPeer17() {
        // 本机没记录、手机按旧记录免码回连，和手机判定车机证明无效（errorCode=17），都是同一类：
        // 只能去手机上删掉这台车机重配，自动免密重连再试也是同一个结果。
        assertTrue(AuthFailure.NotTrusted.isStalePairingRejected)
        assertTrue(AuthFailure.Peer(HcError.VERIFY_PROOF_FAILED.code).isStalePairingRejected)
        assertFalse(AuthFailure.Peer(HcError.STATE_ERROR.code).isStalePairingRejected)
        assertFalse(AuthFailure.ConnectionClosed(incompleteMessage = false).isStalePairingRejected)
    }

    /**
     * 0.3.48 自愈：手机把车机删了、车机还留着旧记录，免码回连被手机回 0x8080/errorCode=17 拒掉时，
     * 不再当场判死（原来要用户重新扫码，等于白等一趟），而是把车机侧那条旧记录按「待重配」作废，
     * 在同一条连接上等手机重发 has_pin=true 的握手改走输码配对。
     *
     * 0.3.58：这条记录被真机确认过（pairedStore 补过首帧视频），不再真删——真删会让「已连接设备」和
     * 诊断头部当成从没连过，用户还得再走一遍「手机上删车机 → 重新扫码」；待重配同样关掉免码门禁。
     */
    @Test
    fun peerProofRejectedKeepsVerifiedRecordAndWaitsForPin() {
        val store = pairedStore()
        val s = session(store, Vectors.string(Vectors.scenario("sts"), "carSeed"), repairStalePairing = true)
        val first = s.feed(bytes(handshake(false)))
        assertEquals(AuthMode.TRUSTED_RECONNECT, assertIs<HiCarAuthAction.HandshakeAnswered>(first.last()).mode)
        assertEquals(1, store.snapshot().peers.size)

        val rejected = s.feed(bytes(phoneEnvelope(3, "{\"message\":32896,\"payload\":{\"errorCode\":17}}")))
        // 不再直接失败：会话留着，处在「等手机改走输码」的窗口里。
        assertEquals(emptyList(), rejected.filterIsInstance<HiCarAuthAction.Failed>())
        assertFalse(s.isFinished)
        val waiting = assertIs<HiCarAuthAction.AwaitPinPairing>(rejected.filterIsInstance<HiCarAuthAction.AwaitPinPairing>().single())
        assertTrue(waiting.stalePairingRepaired, "自愈窗口必须带标记，否则上层会按主动回连要求输码结束连接")
        // 被真机确认过的记录留着，只标待重配：免码门禁照样关上，但记录不再凭空消失。
        val serviceId = ServiceId.of(Synthetic.SERVICE)
        val peerId = Synthetic.PHONE_ID.toByteArray(Charsets.US_ASCII)
        assertEquals(1, store.snapshot().peers.size)
        assertTrue(store.isReconnectPending(serviceId, peerId), "拒绝后必须标待重配，免码门禁才算关上")
        // 0.3.24 的口径：有效确认时间清空，原值搬到作废槽留档，诊断还看得出这台手机真投过屏。
        assertNull(store.pairingVerifiedAt(serviceId, peerId))
        assertTrue(store.pairingVoidedVerifiedAt(serviceId, peerId) != null, "原真机确认时间要留档，不能跟着作废一起销毁")

        // 手机在同一连接上重发带 has_pin 的握手：按输码配对接着走，而不是被「重复握手」护栏拦住。
        val anew = s.feed(bytes(handshake(true)))
        val answered = assertIs<HiCarAuthAction.HandshakeAnswered>(anew.last())
        assertEquals(AuthMode.PIN_PAIRING, answered.mode)
        assertEquals(Synthetic.PIN, answered.pinCode)
        assertFalse(s.isFinished)
    }

    /** 自愈窗口里跟 0x8080 同批到的残余认证数据要丢掉，不能把整条连接判成未信任。 */
    @Test
    fun residualHiChainInsideRepairWindowIsDropped() {
        val store = pairedStore()
        val s = session(store, Vectors.string(Vectors.scenario("sts"), "carSeed"), pin = null, repairStalePairing = true)
        s.feed(bytes(handshake(false)))
        s.feed(bytes(phoneEnvelope(3, "{\"message\":32896,\"payload\":{\"errorCode\":17}}")))
        val residual = s.feed(bytes(phoneEnvelope(3, Vectors.phoneMessages("sts").first())))
        assertEquals(emptyList(), residual.filterIsInstance<HiCarAuthAction.Failed>())
        assertTrue(residual.any { it is HiCarAuthAction.Note && it.text.contains("残余认证数据") }, residual.toString())
        assertFalse(s.isFinished)
    }

    /** 有线（默认关自愈）仍按原样收尾，改动只落在无线。 */
    @Test
    fun stalePairingRepairIsOffByDefault() {
        val store = pairedStore()
        val s = session(store, Vectors.string(Vectors.scenario("sts"), "carSeed"), pin = null)
        s.feed(bytes(handshake(false)))
        val rejected = s.feed(bytes(phoneEnvelope(3, "{\"message\":32896,\"payload\":{\"errorCode\":17}}")))
        assertIs<AuthFailure.Peer>(rejected.filterIsInstance<HiCarAuthAction.Failed>().single().failure)
        assertTrue(s.isFinished)
        // 只标待重配，记录还在：老行为不变。
        assertEquals(1, store.snapshot().peers.size)
    }

    @Test
    fun trustedReconnectThroughEnvelopes() {
        val store = pairedStore()
        val s = session(store, Vectors.string(Vectors.scenario("sts"), "carSeed"), pin = null)
        val first = s.feed(bytes(handshake(false)))
        assertEquals(listOf(env["handshakeWithoutPin"]!!.jsonPrimitive.content), first.sentText())
        val answered = assertIs<HiCarAuthAction.HandshakeAnswered>(first.last())
        assertEquals(AuthMode.TRUSTED_RECONNECT, answered.mode)
        assertNull(answered.pinCode)
        val sent = ArrayList<String>()
        var last: HiCarAuthAction? = null
        for (m in Vectors.phoneMessages("sts")) {
            val actions = s.feed(bytes(phoneEnvelope(3, m)))
            sent += actions.sentText()
            last = actions.lastOrNull()
        }
        assertEquals(Vectors.strings(env["wrapped"]!!.jsonObject["sts"]), sent)
        assertEquals(Vectors.string(Vectors.scenario("sts"), "sessionKey"), assertIs<HiCarAuthAction.Succeeded>(last).sessionKey.toHex())
    }

    @Test
    fun wrongPinThroughEnvelopes() {
        val s = session(InMemoryTrustStore(), Vectors.string(Vectors.scenario("wrongPin"), "carSeed"))
        s.feed(bytes(handshake(true)))
        val sent = ArrayList<String>()
        var last: HiCarAuthAction? = null
        for (m in Vectors.phoneMessages("wrongPin")) {
            val actions = s.feed(bytes(phoneEnvelope(3, m)))
            sent += actions.sentText()
            last = actions.lastOrNull()
        }
        assertEquals(Vectors.strings(env["wrapped"]!!.jsonObject["wrongPin"]), sent)
        // 错误通知里的空格在外层被规整掉
        assertTrue(sent.last().contains("{\\\"message\\\":32896,\\\"payload\\\":{\\\"errorCode\\\":17}}"))
        val failure = assertIs<HiCarAuthAction.Failed>(last).failure
        assertEquals(HcError.VERIFY_PROOF_FAILED, assertIs<AuthFailure.Local>(failure).error)
    }

    @Test
    fun arbitraryTcpChunkingGivesSameResult() {
        // 整个对话的手机侧字节一次性拼好，按各种切法喂入，结果与逐条喂入相同。
        val whole = ByteArrayOutputStream()
        whole.write(bytes(" \r\n" + handshake(true, extra = ",\"name\":\"测试手机{}\\\"\"")))
        for (m in Vectors.phoneMessages("pair")) whole.write(bytes(phoneEnvelope(3, m)))
        val data = whole.toByteArray()
        for (chunk in listOf(1, 2, 3, 7, 64, 1000, data.size)) {
            val s = session(InMemoryTrustStore(), Vectors.string(Vectors.scenario("pair"), "carSeed"))
            val actions = ArrayList<HiCarAuthAction>()
            var offset = 0
            while (offset < data.size) {
                val n = minOf(chunk, data.size - offset)
                actions += s.feed(data, offset, n)
                offset += n
            }
            val sent = actions.sentText()
            assertEquals(env["handshakeWithPin"]!!.jsonPrimitive.content, sent.first(), "切分 $chunk")
            assertEquals(Vectors.strings(env["wrapped"]!!.jsonObject["pair"]), sent.drop(1), "切分 $chunk")
            assertEquals(
                Vectors.string(Vectors.scenario("pair"), "sessionKey"),
                assertIs<HiCarAuthAction.Succeeded>(actions.last()).sessionKey.toHex(),
                "切分 $chunk",
            )
        }
    }

    @Test
    fun reconnectWithoutTrustIsRefusedWithoutReply() {
        val s = session(InMemoryTrustStore(), "x", pin = null)
        val actions = s.feed(bytes(handshake(false)))
        assertEquals(emptyList(), actions.sentText())
        assertIs<AuthFailure.NotTrusted>(actions.filterIsInstance<HiCarAuthAction.Failed>().single().failure)
        assertTrue(s.isFinished)
    }

    @Test
    fun wirelessHandshakeIsNotSupportedYet() {
        val s = session(InMemoryTrustStore(), "x")
        val actions = s.feed(bytes(handshake(true, usb = false)))
        assertIs<AuthFailure.UnsupportedConnection>(actions.filterIsInstance<HiCarAuthAction.Failed>().single().failure)
    }

    @Test
    fun generatesPinWhenNotConfigured() {
        val s = session(InMemoryTrustStore(), "x", pin = null)
        val actions = s.feed(bytes(handshake(true)))
        val pin = assertIs<HiCarAuthAction.HandshakeAnswered>(actions.last()).pinCode!!
        assertTrue(PinCodes.isValid(pin))
        assertTrue(actions.sentText().single().endsWith(",\"usb_connection\":true,\"pin_code\":\"$pin\"}"))
    }

    @Test
    fun diagnosticNotesCarryFlagsAndCodesOnly() {
        val s = session(InMemoryTrustStore(), Vectors.string(Vectors.scenario("pair"), "carSeed"))
        val first = s.feed(bytes(handshake(true)))
        val handshakeNote = assertIs<HiCarAuthAction.Note>(first.first()).text
        assertTrue(handshakeNote.contains("has_pin=true") && handshakeNote.contains("usb_connection=true"), handshakeNote)
        assertTrue(handshakeNote.contains("配对记录=false"), handshakeNote)
        // 不带手机身份、连接码。
        assertFalse(handshakeNote.contains(Synthetic.PHONE_ID), handshakeNote)
        assertFalse(handshakeNote.contains(Synthetic.PIN), handshakeNote)
        val second = s.feed(bytes(phoneEnvelope(3, Vectors.phoneMessages("pair").first())))
        val hiChainNote = assertIs<HiCarAuthAction.Note>(second.first()).text
        assertTrue(Regex("认证库消息：收到 0x[0-9A-F]{4}，回 0x[0-9A-F]{4}").matches(hiChainNote), hiChainNote)
    }

    /** 手机改走输码时把设备握手连发两遍（中间没有认证数据）：按新的一次重新应答，之后照常配对成功。 */
    @Test
    fun handshakeRepeatedBeforeAuthDataIsAnsweredAgain() {
        val store = InMemoryTrustStore()
        val seed = Vectors.string(Vectors.scenario("pair"), "carSeed")
        // 每个认证器都从同一个种子取随机数（重发握手会新建认证器），向量才对得上。
        val s = HiCarAuthSession(
            HiCarAuthConfig(Synthetic.SERVICE, Synthetic.CAR_ID, env["version"]!!.jsonPrimitive.content, Synthetic.PIN),
            AccessoryAuthenticatorFactory { config -> KotlinAccessoryAuthenticator.factory(store, SequenceRandom(seed)).create(config) },
            SecureRandom(),
        ) { carInfo }
        val first = s.feed(bytes(handshake(true)))
        val again = s.feed(bytes(handshake(true)))
        assertFalse(s.isFinished)
        assertEquals(first.sentText(), again.sentText(), "应答内容一样")
        val note = assertIs<HiCarAuthAction.Note>(again.first()).text
        assertTrue(note.contains("重发了设备握手") && note.contains("第 2 次") && note.contains("上次 has_pin=true"), note)
        assertFalse(note.contains(Synthetic.PHONE_ID) || note.contains(Synthetic.PIN), note)
        assertEquals(AuthMode.PIN_PAIRING, assertIs<HiCarAuthAction.HandshakeAnswered>(again.last()).mode)
        var last: HiCarAuthAction? = null
        for (m in Vectors.phoneMessages("pair")) last = s.feed(bytes(phoneEnvelope(3, m))).lastOrNull()
        assertIs<HiCarAuthAction.Succeeded>(last)
        assertTrue(s.isFinished)
    }

    /** 免码回连的握手之后马上改成要输码：按输码重新应答。 */
    @Test
    fun repeatedHandshakeMaySwitchToPinPairing() {
        val s = session(pairedStore(), "x")
        assertEquals(AuthMode.TRUSTED_RECONNECT, assertIs<HiCarAuthAction.HandshakeAnswered>(s.feed(bytes(handshake(false))).last()).mode)
        assertEquals(AuthMode.PIN_PAIRING, assertIs<HiCarAuthAction.HandshakeAnswered>(s.feed(bytes(handshake(true))).last()).mode)
    }

    /** 配置没给连接码（有线）时，重发握手沿用第一次生成的码。 */
    @Test
    fun generatedPinStaysTheSameAcrossRepeats() {
        val s = session(InMemoryTrustStore(), "x", pin = null)
        val pins = (1..3).map { assertIs<HiCarAuthAction.HandshakeAnswered>(s.feed(bytes(handshake(true))).last()).pinCode }
        assertTrue(PinCodes.isValid(pins[0]!!))
        assertEquals(List(3) { pins[0] }, pins)
    }

    @Test
    fun repeatedHandshakeLimits() {
        // 认证数据开始交换之后再握手：协议错误，报错里写明两次的标志。
        val afterData = session(InMemoryTrustStore(), Vectors.string(Vectors.scenario("pair"), "carSeed"))
        afterData.feed(bytes(handshake(true)))
        afterData.feed(bytes(phoneEnvelope(3, Vectors.phoneMessages("pair").first())))
        val e = assertFailsWith<MalformedMessageException> { afterData.feed(bytes(handshake(false))) }
        val text = e.message.orEmpty()
        assertTrue(text.contains("上次 has_pin=true") && text.contains("这次 has_pin=false") && text.contains("认证数据已经开始交换"), text)
        assertTrue(afterData.isFinished)
        // 一条连接上最多握手 3 次。
        val many = session(InMemoryTrustStore(), "x")
        repeat(3) { many.feed(bytes(handshake(true))) }
        assertFailsWith<MalformedMessageException> { many.feed(bytes(handshake(true))) }
        // 换了 deviceId。
        val other = session(InMemoryTrustStore(), "x")
        other.feed(bytes(handshake(true)))
        assertFailsWith<MalformedMessageException> { other.feed(bytes(handshake(true, deviceId = "OTHER-PHONE"))) }
    }

    @Test
    fun protocolViolationsThrowAndEndSession() {
        val hiChain = phoneEnvelope(3, Vectors.phoneMessages("pair").first())
        val cases = listOf(
            listOf(hiChain), // 握手之前收到认证数据
            listOf(handshake(true), handshake(true), handshake(true), handshake(true)), // 握手次数超了
            listOf(phoneEnvelope(2, "{}")), // 不支持的 oper_type
            listOf("{\"oper_type\":1,\"data\":{}}"), // data 不是字符串
            listOf("{\"oper_type\":\"1\",\"data\":\"{}\"}"), // oper_type 不是整数
            listOf("{\"oper_type\":1,\"Data\":\"{}\"}"), // 外层字段名区分大小写
            listOf(phoneEnvelope(1, "[1]")), // data 不是对象
            listOf(phoneEnvelope(1, "{\"deviceId\":\"A\",\"has_pin\":\"true\",\"usb_connection\":true}")),
            listOf(phoneEnvelope(1, "{\"deviceId\":\"A\",\"has_pin\":true}")),
            listOf(handshake(true, deviceId = "A".repeat(65))),
            listOf(handshake(true, deviceId = "")),
            listOf(handshake(true), phoneEnvelope(3, "not json")),
            listOf(handshake(true), phoneEnvelope(3, "{\"message\":\"1\"}")),
            listOf("[\"x\"]"), // 不是以 { 开头
        )
        for ((index, messages) in cases.withIndex()) {
            val s = session(InMemoryTrustStore(), "x")
            assertFailsWith<MalformedMessageException>("用例 $index") {
                for (m in messages) s.feed(bytes(m))
            }
            assertTrue(s.isFinished, "用例 $index")
            assertEquals(emptyList(), s.feed(bytes(handshake(true))), "用例 $index")
        }
    }

    @Test
    fun framingLimitsAndEncoding() {
        val tooLong = "{\"data\":\"" + "a".repeat(AuthJsonFramer.MAX_MESSAGE_BYTES) + "\"}"
        assertFailsWith<MalformedMessageException> { session(InMemoryTrustStore(), "x").feed(bytes(tooLong)) }
        // 非法 UTF-8
        assertFailsWith<MalformedMessageException> {
            session(InMemoryTrustStore(), "x").feed(byteArrayOf('{'.code.toByte(), '"'.code.toByte(), 0xC3.toByte(), '"'.code.toByte(), '}'.code.toByte()))
        }
        // 跨包的多字节字符
        val framer = AuthJsonFramer()
        val text = bytes("{\"k\":\"中\"}")
        assertEquals(emptyList(), framer.feed(text, 0, 7))
        assertEquals(listOf("{\"k\":\"中\"}"), framer.feed(text, 7, text.size - 7))
        // 字符串里的括号、转义的引号不影响分帧
        val tricky = bytes("{\"a\":\"}{\\\"]\"}{\"b\":[{}]}")
        assertEquals(listOf("{\"a\":\"}{\\\"]\"}", "{\"b\":[{}]}"), AuthJsonFramer().feed(tricky, 0, tricky.size))
    }

    @Test
    fun connectionClosedReportsPendingData() {
        val s = session(InMemoryTrustStore(), "x")
        s.feed(bytes("{\"oper_type\":1"))
        val closed = assertIs<AuthFailure.ConnectionClosed>(assertIs<HiCarAuthAction.Failed>(s.onConnectionClosed().single()).failure)
        assertTrue(closed.incompleteMessage)
        assertEquals(emptyList(), s.onConnectionClosed())

        val s2 = session(InMemoryTrustStore(), "x")
        s2.feed(bytes(handshake(true)))
        val closed2 = assertIs<AuthFailure.ConnectionClosed>(assertIs<HiCarAuthAction.Failed>(s2.onConnectionClosed().single()).failure)
        assertEquals(false, closed2.incompleteMessage)
    }

    @Test
    fun secretsAreNotPrinted() {
        val s = session(InMemoryTrustStore(), "x")
        val actions = s.feed(bytes(handshake(true)))
        for (a in actions) assertTrue(!a.toString().contains(Synthetic.PIN), a.toString())
        val succeeded = HiCarAuthAction.Succeeded(ByteArray(16) { 0x5A }, Synthetic.PHONE_ID, AuthMode.PIN_PAIRING)
        assertTrue(!succeeded.toString().contains("5a", ignoreCase = true) && !succeeded.toString().contains(Synthetic.PHONE_ID))
        assertTrue(!HiCarAuthConfig(Synthetic.SERVICE, Synthetic.CAR_ID, "v", Synthetic.PIN).toString().contains(Synthetic.PIN))
        assertTrue(!carConfig(Synthetic.PIN).toString().contains(Synthetic.PIN))
    }

    @Test
    fun configValidation() {
        assertFailsWith<IllegalArgumentException> { HiCarAuthConfig(Synthetic.SERVICE, Synthetic.CAR_ID, "v", "12345") }
        assertFailsWith<IllegalArgumentException> { HiCarAuthConfig(Synthetic.SERVICE, Synthetic.CAR_ID, "v", "12345a") }
        assertFailsWith<IllegalArgumentException> { HiCarAuthConfig(Synthetic.SERVICE, Synthetic.CAR_ID, "", null) }
        assertFailsWith<IllegalArgumentException> { HiCarAuthConfig(Synthetic.SERVICE, "中文", "v", null) }
        assertContentEquals("012345".toByteArray(), "012345".toByteArray())
        assertEquals(6, PinCodes.random(SequenceRandom("pin")).length)
        assertEquals(JsonPrimitive("x").toString(), "\"x\"")
    }
}
