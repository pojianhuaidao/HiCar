package io.github.gcbond.openhc.core.auth

import io.github.gcbond.openhc.core.auth.crypto.Ed25519Keys
import io.github.gcbond.openhc.core.auth.crypto.Sha256
import io.github.gcbond.openhc.core.auth.hichain.HiChainBuild
import io.github.gcbond.openhc.core.auth.hichain.draw
import io.github.gcbond.openhc.core.common.toHex
import java.security.SecureRandom
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 0.3.26（审计报告方案 A）：本机 authId 与长期身份公钥绑定——「56 位设备派生前缀 + 8 位公钥指纹」。
 *
 * 0.3.25 及更早 authId 只由车型号 + 蓝牙 MAC 派生，跨重装不变；而 LTPK 随信任库存亡。
 * 于是「同一个 authId 对应两把不同公钥」，手机按 authId 取旧公钥验签必然失败（`0x8080` / `errorCode=17`）。
 * 这里把规则、落盘顺序（先落盘再用）、旧身份升级（换号不换钥）和报文里实际用的 authId 一起钉住。
 *
 * 另外钉住 STS 的 `keyLength` 按请求取值（审计报告 §6）。
 */
class LocalAuthIdTest {
    private val random = SecureRandom()
    private val serviceId = ServiceId.of(Synthetic.SERVICE)
    private val prefix = Synthetic.CAR_ID.take(LocalAuthId.DEVICE_PREFIX_LENGTH)

    private fun seed() = random.draw(Ed25519Keys.KEY_LENGTH)

    private class Outcome(val car: List<AccessoryAction>, val phone: TestPhone)

    /** 让手机先发起，两边互发直到车机给出结果（与 RoundTripTest 同一套路）。 */
    private fun converse(car: AccessoryAuthenticator, phone: TestPhone, first: String): Outcome {
        val carActions = ArrayList<AccessoryAction>()
        var toCar: String? = first
        while (toCar != null && !car.isFinished) {
            val step = car.onMessage(toCar)
            carActions += step
            toCar = null
            for (message in step.sent()) {
                phone.onMessage(message)?.let { toCar = it }
            }
        }
        return Outcome(carActions, phone)
    }

    /** 首次配对（绑定 authId 规则），并补齐「写库 → 进数据通道 → 首帧视频」三级确认。 */
    private fun pair(store: TrustStore, phoneStore: TestPhone.Store): Outcome {
        val car = KotlinAccessoryAuthenticator(carConfig(Synthetic.PIN, authIdPrefix = prefix), store, random)
        val phone = TestPhone(Synthetic.SERVICE, Synthetic.PHONE_ID, Synthetic.CAR_ID, Synthetic.PIN, random, phoneStore)
        val outcome = converse(car, phone, phone.startPake())
        car.confirmPairing()
        car.noteFullyConnected()
        car.noteFirstVideoFrame()
        return outcome
    }

    /**
     * 车机当前实际 authId：手机在 `0x8011` 里看到的那串，也是 STS 签名里双方各自带的「对端 id」。
     * 派生规则是公开的（前缀 + 公钥指纹），所以手机拿到车机公钥就能算出来。
     */
    private fun carAuthIdOf(store: TrustStore): String =
        LocalAuthId.derive(prefix, store.localIdentities(serviceId).single().publicKey)

    /** 免码回连（绑定 authId 规则）。 */
    private fun sts(store: TrustStore, phoneStore: TestPhone.Store, keyLength: Int = 16): Outcome {
        val carAuthId = carAuthIdOf(store)
        val car = KotlinAccessoryAuthenticator(carConfig(pin = null, authIdPrefix = prefix), store, random)
        val phone = TestPhone(Synthetic.SERVICE, Synthetic.PHONE_ID, carAuthId, null, random, phoneStore, keyLength)
        return converse(car, phone, phone.startSts())
    }

    private fun Outcome.carKey() =
        assertIs<AccessoryAction.Succeeded>(car.last(), "车机应当认证成功，实际最后一个动作：${car.last()}").sessionKey

    /** 模拟重启：信任库落盘再读回，并把「重启前已真机确认过」补回来。 */
    private fun restart(store: InMemoryTrustStore) =
        InMemoryTrustStore(TrustStoreCodec.decode(TrustStoreCodec.encode(store.snapshot()))).markAllPairsVerified()

    @Test
    fun authIdIsPrefixPlusPublicKeyFingerprint() {
        val publicKey = Ed25519Keys.publicKey(seed())
        val authId = LocalAuthId.derive(prefix, publicKey)
        assertEquals(64, authId.length)
        assertEquals(LocalAuthId.TOTAL_LENGTH, authId.length)
        assertEquals(LocalAuthId.DEVICE_PREFIX_LENGTH, 56)
        assertEquals(LocalAuthId.FINGERPRINT_LENGTH, 8)
        assertEquals(prefix, authId.take(LocalAuthId.DEVICE_PREFIX_LENGTH))
        // 指纹就是公钥 SHA-256 的前 4 字节，大写十六进制
        assertEquals(Sha256.digest(publicKey).copyOf(4).toHex(upperCase = true), authId.takeLast(8))

        assertTrue(LocalAuthId.matches(authId.toByteArray(Charsets.US_ASCII), prefix, publicKey))
        // 同一前缀、另一把公钥 ⇒ 后 8 位不同，authId 必然不同
        val other = LocalAuthId.derive(prefix, Ed25519Keys.publicKey(seed()))
        assertNotEquals(authId, other)
        // 老规则（无前缀）不做任何约束，行为与 0.3.25 一致
        assertTrue(LocalAuthId.matches(Synthetic.CAR_ID.toByteArray(Charsets.US_ASCII), null, publicKey))
        // 前缀合法性：必须 56 位十六进制
        assertTrue(LocalAuthId.isValidPrefix(prefix))
        assertFalse(LocalAuthId.isValidPrefix(prefix.take(55)))
        assertFalse(LocalAuthId.isValidPrefix(prefix.dropLast(1) + "G"))
    }

    @Test
    fun freshIdentityIsPersistedBeforeUse() {
        val store = InMemoryTrustStore()
        val first = store.ensureLocalIdentity(serviceId, Synthetic.CAR_ID, prefix) { seed() }
        assertTrue(first.created)
        assertFalse(first.rekeyed)
        val authId = String(first.identity.authId, Charsets.US_ASCII)
        assertEquals(LocalAuthId.derive(prefix, first.identity.publicKey), authId)
        assertEquals(LocalAuthId.fingerprint(first.identity.publicKey), first.keyFingerprint)

        // 先落盘后使用：快照里查得到，且就是返回的那一把
        val persisted = store.snapshot().identities.single()
        assertContentEquals(first.identity.authId, persisted.authId)
        assertContentEquals(first.identity.publicKey, persisted.publicKey)

        // 第二次（同一台车、同一 deviceId）：复用已落盘身份，不再取种子
        val again = store.ensureLocalIdentity(serviceId, Synthetic.CAR_ID, prefix) { error("已有身份不该再取种子") }
        assertFalse(again.created)
        assertFalse(again.rekeyed)
        assertContentEquals(first.identity.publicKey, again.identity.publicKey)
        assertEquals(1, store.snapshot().identities.size)
    }

    @Test
    fun legacyIdentityIsRekeyedWithoutChangingKey() {
        val store = InMemoryTrustStore()
        val legacySeed = seed()
        // 0.3.25 落下的身份：authId 是原始 deviceId
        store.saveLocalIdentity(LocalIdentity(serviceId, Synthetic.CAR_ID.toByteArray(Charsets.US_ASCII), legacySeed))

        val ensured = store.ensureLocalIdentity(serviceId, Synthetic.CAR_ID, prefix) { error("换号不该重新取种子") }
        assertTrue(ensured.rekeyed)
        assertFalse(ensured.created)
        // 换号不换钥：私钥不变，公钥也就没变
        assertContentEquals(legacySeed, ensured.identity.privateKey)
        assertContentEquals(Ed25519Keys.publicKey(legacySeed), ensured.identity.publicKey)
        assertEquals(
            LocalAuthId.derive(prefix, ensured.identity.publicKey),
            String(ensured.identity.authId, Charsets.US_ASCII),
        )
        // 旧 authId 的记录被替换掉，导出诊断里不会凭空多出一条「不符合新规则」的身份
        val identities = store.snapshot().identities
        assertEquals(1, identities.size)
        assertContentEquals(ensured.identity.authId, identities.single().authId)

        // 再跑一次：已经按新规则落盘，属于复用
        val again = store.ensureLocalIdentity(serviceId, Synthetic.CAR_ID, prefix) { error("已有身份不该再取种子") }
        assertFalse(again.created)
        assertFalse(again.rekeyed)
        assertEquals(1, store.snapshot().identities.size)
    }

    @Test
    fun authIdStaysAnchoredWhenDevicePrefixDrifts() {
        val store = InMemoryTrustStore()
        val first = store.ensureLocalIdentity(serviceId, Synthetic.CAR_ID, prefix) { seed() }
        val anchoredId = String(first.identity.authId, Charsets.US_ASCII)

        // 车机换了一条蓝牙地址取址路径（SYSTEM_PROPERTY 与 btmac 文件读失败后的回退地址不同），设备前缀跟着变
        val drifted = "0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF01234567"
        assertTrue(LocalAuthId.isValidPrefix(drifted))
        assertNotEquals(prefix, drifted)

        val again = store.ensureLocalIdentity(serviceId, Synthetic.CAR_ID, drifted) { error("已有身份不该再取种子") }
        assertFalse(again.created)
        assertFalse(again.rekeyed)
        // 公钥没变，authId 就不能变：一变，手机侧缓存的旧 authId 就对不上，免码回连会被 Peer(17) 拒
        assertEquals(anchoredId, String(again.identity.authId, Charsets.US_ASCII))
        assertEquals(1, store.snapshot().identities.size)
        assertTrue(LocalAuthId.isAnchored(again.identity.authId, again.identity.publicKey))
    }

    @Test
    fun withoutPrefixKeepsLegacyBehaviour() {
        val store = InMemoryTrustStore()
        val ensured = store.ensureLocalIdentity(serviceId, Synthetic.CAR_ID, authIdPrefix = null) { seed() }
        assertTrue(ensured.created)
        assertFalse(ensured.rekeyed)
        assertEquals(Synthetic.CAR_ID, String(ensured.identity.authId, Charsets.US_ASCII))
        // 老规则不单独落盘：身份仍等配对成功时随 commitPairing 一起写，避免失败会话污染存储
        assertEquals(0, store.snapshot().identities.size)
    }

    @Test
    fun boundAuthIdIsWhatThePhoneSeesAndSurvivesRestart() {
        val store = InMemoryTrustStore()
        val phoneStore = TestPhone.Store()
        val paired = pair(store, phoneStore)
        assertContentEquals(paired.phone.sessionKey, paired.carKey())

        val identity = store.snapshot().identities.single()
        val boundAuthId = String(identity.authId, Charsets.US_ASCII)
        assertEquals(LocalAuthId.derive(prefix, identity.publicKey), boundAuthId)
        // 与 0.3.25 的 authId 不同：手机换过一次身份，不复用旧公钥
        assertNotEquals(boundAuthId, Synthetic.CAR_ID)

        // 重启后免码回连：报文字段里回给手机的 authId 就是库里这把身份派生的 authId
        val reconnect = sts(restart(store), phoneStore)
        assertContentEquals(reconnect.phone.sessionKey, reconnect.carKey())
        val authStart = reconnect.car.sent().single { it.contains("\"message\":32785") }
        assertTrue(
            authStart.contains("\"peerAuthId\":\"${identity.authId.toHex(upperCase = true)}\""),
            "0x8011 里的 peerAuthId 必须是落盘身份派生的 authId，实际：$authStart",
        )
    }

    @Test
    fun prefixChangeKeepsBothKeyAndAuthId() {
        // 0.3.27：deviceId 前缀会随蓝牙地址取址路径漂移（btmac 文件被 SELinux 拒、改走系统属性），
        // 但公钥没变就不该改号——一改号手机就按旧 authId 取旧公钥来验，必然 0x8080 / Peer(17)，只能重配。
        val store = InMemoryTrustStore()
        pair(store, TestPhone.Store())
        val before = store.snapshot().identities.single()
        assertEquals(LocalAuthId.derive(prefix, before.publicKey), String(before.authId, Charsets.US_ASCII))

        val otherPrefix = Synthetic.PHONE_ID.take(LocalAuthId.DEVICE_PREFIX_LENGTH)
        val ensured = store.ensureLocalIdentity(serviceId, Synthetic.PHONE_ID, otherPrefix) {
            error("前缀漂移不该重新取种子")
        }
        assertFalse(ensured.created)
        assertFalse(ensured.rekeyed, "公钥没变就不该按新前缀重写 authId")
        assertContentEquals(before.publicKey, ensured.identity.publicKey)
        assertEquals(
            String(before.authId, Charsets.US_ASCII),
            String(ensured.identity.authId, Charsets.US_ASCII),
        )
        // 库里还是这一条，没有多出一条按新前缀派生的身份
        assertEquals(1, store.snapshot().identities.size)
    }

    @Test
    fun stsHonorsRequestedKeyLength() {
        for (requested in listOf(16, 32, 64)) {
            val store = InMemoryTrustStore()
            val phoneStore = TestPhone.Store()
            pair(store, phoneStore)

            val reconnect = sts(restart(store), phoneStore, keyLength = requested)
            val key = reconnect.carKey()
            assertEquals(requested, key.size, "车机应按手机声明的 keyLength=$requested 输出会话密钥")
            assertContentEquals(reconnect.phone.sessionKey, key, "两边按同一个 keyLength 派生才对得上")
            assertEquals(requested, reconnect.phone.sessionKey!!.size)
        }
    }

    @Test
    fun stsFallsBackToDefaultKeyLengthWhenRequestIsOutOfRange() {
        val store = InMemoryTrustStore()
        val phoneStore = TestPhone.Store()
        pair(store, phoneStore)

        // 区间外（< 16）按缺失处理：车机仍按默认 16 字节输出
        val reconnect = sts(restart(store), phoneStore, keyLength = 8)
        assertEquals(16, reconnect.carKey().size)
        // 手机自作主张按 8 派生，两边对不上——这正是「必须与请求一致」的意义，测试角色按真实取值派生
        assertEquals(8, reconnect.phone.sessionKey!!.size)
        assertFalse(reconnect.phone.sessionKey!!.contentEquals(reconnect.carKey()))
    }

    @Test
    fun peerDenialCarriesIdentityDiagnostics() {
        // 1) 重启过的车机（身份早已落盘、没换过）被手机回 `0x8080 / errorCode=17`：
        //    诊断必须直接给出「本次用的 authId + 公钥指纹 + 不是新生身份」，把「手机找错公钥」和「报文算错」分开。
        val store = InMemoryTrustStore()
        val phoneStore = TestPhone.Store()
        pair(store, phoneStore)
        val restarted = restart(store)
        val identity = restarted.snapshot().identities.single()
        val settled = KotlinAccessoryAuthenticator(carConfig(pin = null, authIdPrefix = prefix), restarted, random)
        val settledFailure = assertIs<AuthFailure.Peer>(
            settled.onMessage(HiChainBuild.inform(HcError.VERIFY_PROOF_FAILED.code))
                .filterIsInstance<AccessoryAction.Failed>().single().failure,
        )
        assertEquals(HcError.VERIFY_PROOF_FAILED.code, settledFailure.errorCode)
        assertEquals(String(identity.authId, Charsets.US_ASCII), settledFailure.selfAuthId)
        assertEquals(LocalAuthId.fingerprint(identity.publicKey), settledFailure.selfKeyFingerprint)
        assertFalse(settledFailure.selfIdentityNew!!)
        val settledText = settledFailure.toString()
        assertTrue(settledText.contains("本机authId="))
        assertTrue(settledText.contains("身份公钥指纹="))
        assertTrue(settledText.contains("本次新生身份=否"))

        // 2) 库里只剩 0.3.25 风格旧身份（authId 就是原始 deviceId、不按前缀派生）：0.3.43 起本机不再因认证失败
        //    重建身份，这里只会「换号不换钥」升级一次 authId（rekeyed），诊断的「本次新生身份」必须仍是「否」——
        //    把 rekeyed 当新生会让人误以为要等手机重配，而实际沿用着同一把长期密钥。
        val paired = InMemoryTrustStore()
        pair(paired, TestPhone.Store())
        val legacy = InMemoryTrustStore(
            TrustStoreSnapshot(
                // 两把「authId 就是原始 deviceId」的旧身份，没有一条按新规则派生，也没有唯一旧身份可换号
                listOf(
                    LocalIdentity(serviceId, Synthetic.CAR_ID.toByteArray(Charsets.US_ASCII), seed()),
                    LocalIdentity(serviceId, Synthetic.PHONE_ID.toByteArray(Charsets.US_ASCII), seed()),
                ),
                paired.snapshot().peers,
            ),
        ).markAllPairsVerified()
        val upgraded = KotlinAccessoryAuthenticator(carConfig(pin = null, authIdPrefix = prefix), legacy, random)
        val upgradedFailure = assertIs<AuthFailure.Peer>(
            upgraded.onMessage(HiChainBuild.inform(HcError.VERIFY_PROOF_FAILED.code))
                .filterIsInstance<AccessoryAction.Failed>().single().failure,
        )
        assertTrue(upgradedFailure.selfAuthId!!.startsWith(prefix))
        assertFalse(upgradedFailure.selfIdentityNew!!)
        assertTrue(upgradedFailure.toString().contains("本次新生身份=否"))
    }
}
