package io.github.gcbond.openhc.core.auth

import io.github.gcbond.openhc.core.auth.crypto.Ed25519Keys
import io.github.gcbond.openhc.core.auth.crypto.Sha256
import io.github.gcbond.openhc.core.common.identity.AuthServiceIdentity
import io.github.gcbond.openhc.core.common.toHex
import java.io.IOException

/**
 * 认证服务身份的摘要：SHA-256(packageName || serviceType)，32 字节。
 * 信任记录按它分区：换了身份资产里的认证服务身份，旧记录自然不再匹配。
 */
class ServiceId private constructor(private val bytes: ByteArray) {
    fun toByteArray(): ByteArray = bytes.copyOf()

    override fun equals(other: Any?): Boolean = other is ServiceId && other.bytes.contentEquals(bytes)

    override fun hashCode(): Int = bytes.contentHashCode()

    override fun toString(): String = "ServiceId(${bytes.copyOf(4).toHex()}…)"

    companion object {
        const val SIZE = 32

        fun of(service: AuthServiceIdentity): ServiceId = ServiceId(
            Sha256.digest(service.packageName.toByteArray(Charsets.UTF_8), service.serviceType.toByteArray(Charsets.UTF_8)),
        )

        fun fromBytes(bytes: ByteArray): ServiceId {
            require(bytes.size == SIZE) { "ServiceId 必须是 32 字节" }
            return ServiceId(bytes.copyOf())
        }
    }
}

/**
 * 本机长期身份：Ed25519 密钥对，用 32 字节私钥种子表示。按（服务身份, 本机认证身份）区分。
 * 私钥只在内存和平台层的安全存储里，[toString] 不输出。
 */
class LocalIdentity(val serviceId: ServiceId, authId: ByteArray, privateKey: ByteArray) {
    private val id = authId.copyOf()
    private val seed = privateKey.copyOf()

    init {
        require(id.size in 1..AccessoryAuthConfig.MAX_AUTH_ID_BYTES) { "authId 长度必须是 1～64 字节" }
        require(seed.size == Ed25519Keys.KEY_LENGTH) { "私钥必须是 32 字节" }
    }

    /** Ed25519 公钥（由私钥推出）。 */
    val publicKey: ByteArray = Ed25519Keys.publicKey(seed)
        get() = field.copyOf()

    val authId: ByteArray get() = id.copyOf()

    val privateKey: ByteArray get() = seed.copyOf()

    internal fun sign(message: ByteArray): ByteArray = Ed25519Keys.sign(seed, message)

    internal fun matches(serviceId: ServiceId, authId: ByteArray): Boolean =
        this.serviceId == serviceId && id.contentEquals(authId)

    override fun toString(): String = "LocalIdentity(${id.size} 字节身份，私钥不显示)"
}

/**
 * 已信任的对端：配对时交换得到的 Ed25519 长期公钥。按（服务身份, 对端认证身份）区分。
 *
 * [userType]、[pairType] 沿用认证库的取值：车机记下的手机都是控制端（1），经 PIN 绑定（0）。
 */
class TrustedPeer(
    val serviceId: ServiceId,
    authId: ByteArray,
    publicKey: ByteArray,
    val userType: Int = USER_TYPE_CONTROLLER,
    val pairType: Int = PAIR_TYPE_BIND,
) {
    private val id = authId.copyOf()
    private val key = publicKey.copyOf()

    init {
        require(id.size in 1..AccessoryAuthConfig.MAX_AUTH_ID_BYTES) { "authId 长度必须是 1～64 字节" }
        require(key.size == Ed25519Keys.KEY_LENGTH) { "公钥必须是 32 字节" }
        require(userType in 0..255 && pairType in 0..255) { "userType/pairType 越界" }
    }

    val authId: ByteArray get() = id.copyOf()

    val publicKey: ByteArray get() = key.copyOf()

    internal fun matches(serviceId: ServiceId, authId: ByteArray): Boolean =
        this.serviceId == serviceId && id.contentEquals(authId)

    override fun toString(): String = "TrustedPeer(${id.size} 字节身份, userType=$userType, pairType=$pairType)"

    companion object {
        const val USER_TYPE_ACCESSORY = 0
        const val USER_TYPE_CONTROLLER = 1
        const val PAIR_TYPE_BIND = 0
        const val PAIR_TYPE_AUTH = 1
    }
}

/**
 * 0.3.26：本机认证身份（authId）的构造规则——**authId 必须由已落盘的长期身份公钥派生**。
 *
 * 为什么必须绑定（审计报告《免码回连失败车机侧根因审计-0.3.25》§5.2 方案 A）：
 * 0.3.25 及以前 authId 只由「车型编号 + 蓝牙地址」确定性派生（[io.github.gcbond.openhc.core.common.identity.DeviceId]），
 * 重装应用、清数据都不会变；而长期身份私钥（LTPK）在没有本地身份时是随机新生成的。于是同一台车机在手机上
 * 表现为「authId 没变、公钥换了」——手机按 authId 缓存着旧公钥，免码回连时验签本次 authData 必然失败，
 * 回 `0x8080 / errorCode=17`（[HcError.VERIFY_PROOF_FAILED]）。
 *
 * 现在的规则：authId = `[DEVICE_PREFIX_LENGTH]` 位设备派生前缀 + `[FINGERPRINT_LENGTH]` 位公钥指纹，共 64 位大写十六进制。
 * 换了公钥 authId 就跟着换，手机不会再拿错公钥验签。
 */
object LocalAuthId {
    /** 前缀长度：取 `DeviceId.hex(车型编号, 蓝牙地址)` 的前 56 位（与 0.3.25 的 authId 同源，便于对日志）。 */
    const val DEVICE_PREFIX_LENGTH = 56

    /** 指纹长度：SHA-256(长期身份公钥) 前 4 字节的大写十六进制，即 8 位。 */
    const val FINGERPRINT_LENGTH = 8

    /** authId 总长度：认证协议的 `selfAuthId` / `peerAuthId` 上限就是 64 字节 ASCII。 */
    const val TOTAL_LENGTH = DEVICE_PREFIX_LENGTH + FINGERPRINT_LENGTH

    /** 前缀是否合法：正好 56 位十六进制。 */
    fun isValidPrefix(prefix: String): Boolean =
        prefix.length == DEVICE_PREFIX_LENGTH && prefix.all { it in '0'..'9' || it in 'A'..'F' || it in 'a'..'f' }

    /** 长期身份公钥指纹：SHA-256 前 4 字节的**大写**十六进制（8 位），与 authId 后半段同形。诊断导出报的就是它。 */
    fun fingerprint(publicKey: ByteArray): String =
        Sha256.digest(publicKey).copyOf(FINGERPRINT_LENGTH / 2).toHex(upperCase = true)

    /** 按方案 A 派生 authId：前缀 + 公钥指纹。 */
    fun derive(prefix: String, publicKey: ByteArray): String {
        require(isValidPrefix(prefix)) { "authId 前缀必须是 $DEVICE_PREFIX_LENGTH 位十六进制，实际「$prefix」" }
        return prefix + fingerprint(publicKey)
    }

    /** 这个 authId 是否就是「前缀 + 该公钥」派生出来的（前缀为空表示不启用绑定，一律视为匹配）。 */
    fun matches(authId: ByteArray, prefix: String?, publicKey: ByteArray): Boolean {
        if (prefix == null) return true
        return String(authId, Charsets.US_ASCII) == derive(prefix, publicKey)
    }

    /**
     * 0.3.27：这个 authId 是否已经是「某前缀 + 自身公钥指纹」的自洽形态（不看前缀具体是什么）。
     *
     * 用于把 authId **锚定**在已落盘的身份上：deviceId 依赖蓝牙地址，车机上不同取址路径（SYSTEM_PROPERTY、
     * `/mnt/vendor/btmac.txt` 被 SELinux 拦后回退占位地址）会算出不同前缀。若每次连接都按当前前缀重写 authId，
     * 手机上缓存的旧 authId 就对不上本次报文的 authId，免码回连会被 Peer(17) 拒绝（0.3.26 真机日志里的连不上）。
     */
    fun isAnchored(authId: ByteArray, publicKey: ByteArray): Boolean {
        val text = String(authId, Charsets.US_ASCII)
        return text.length == TOTAL_LENGTH && text.endsWith(fingerprint(publicKey))
    }
}

/**
 * 0.3.26：统一身份入口（[TrustStore.ensureLocalIdentity]）的返回值。
 *
 * [created] 表示这次是**新生成的密钥**（库里原本没有可用身份），[rekeyed] 表示沿用了旧密钥种子、但按新规则换了 authId
 * （0.3.25 及以前落盘的旧身份升级时走这一支）。两者对诊断都关键：手机报 errorCode=17 时，
 * 「本次新生/换号」就意味着手机上的旧公钥一定对不上，不是协议报文的问题。
 */
class EnsuredLocalIdentity(val identity: LocalIdentity, val created: Boolean, val rekeyed: Boolean = false) {
    /** 身份公钥指纹（8 位大写十六进制），诊断里与 authId 的后 8 位应当一致。 */
    val keyFingerprint: String get() = LocalAuthId.fingerprint(identity.publicKey)

    override fun toString(): String =
        "EnsuredLocalIdentity(authId=${String(identity.authId, Charsets.US_ASCII)}，" +
            "指纹=$keyFingerprint，新建=$created，换号=$rekeyed)"
}

/**
 * 0.3.43：一次**认证成功**会话留下的材料，用于让「下次回连」有本地依据，而不是每次都从零重建。
 *
 * 为什么要有它：原版 HiCar 认证成功后会把 `AUTH_ID` / `SESSION_KEY` / `SESSION_KEY_IV` /
 * `BUNDLE_RSA_BYTES` 一起持久化，下次免码回连是「拿上次成功过的那套材料去续」，失败时还能对上一次比对；
 * 本机以前认证成功只把会话密钥交给上层用完就丢，17 一来手里没有任何「上次成功长什么样」的记录，
 * 只能靠现场抓日志猜。
 *
 * 这里只落**指纹和参数**，不落密钥本体：留密钥明文对排查没额外帮助（要比对的是长度和是否一致），
 * 却是把会话密钥长期摊在应用私有目录里。
 *
 * @param succeededAt STS/PAKE 结束、本机算出会话密钥的墙钟毫秒。
 * @param mode 本次走的是 `STS`、`PAKE` 还是 `STS+PAKE`（免码回连正常是 STS；PIN 配对会先用 PAKE）。
 * @param keyLength 会话密钥字节数（手机在开始请求里声明的长度，见 `StsServer.requestedKeyLength`）。
 * @param keyFingerprint 会话密钥的 SHA-256 前 8 字节十六进制；只用于「是不是同一把」的比对。
 * @param selfAuthId 本次报文里用的本机 authId（前缀 + 公钥指纹）。
 * @param selfKeyFingerprint 本次本机公钥指纹；与 [selfAuthId] 对不上就说明身份库有错位。
 * @param peerAuthId 本次对端（手机）authId。
 * @param firstVideoFrameAt 首帧视频建立的时刻；null 表示只认证成功、没投上屏（下次不该按已确认处理）。
 * 刻意**不用 data class**：本模块被 AnimalSniffer 按 Android API 签名检查，data class 里有 `Int` 字段会生成
 * `Integer.hashCode(int)`（Java 8 API）而把 `core:auth:animalsnifferMain` 打红；本类只用于诊断与落盘，
 * 不需要 equals/hashCode/解构，保持与本文件其它值对象（[EnsuredLocalIdentity]、[LocalAuthId]）同一写法。
 */
class SessionMaterial(
    val succeededAt: Long,
    val mode: String,
    val keyLength: Int,
    val keyFingerprint: String,
    val selfAuthId: String,
    val selfKeyFingerprint: String,
    val peerAuthId: String,
    val firstVideoFrameAt: Long? = null,
) {
    /** 一行诊断文本：17 现场打印它与本次参数并排比对。 */
    fun describe(): String =
        "上次成功会话：模式=$mode 密钥=${keyLength}B 密钥指纹=$keyFingerprint " +
            "本机 authId=$selfAuthId 本机公钥指纹=$selfKeyFingerprint 手机=$peerAuthId " +
            "成功时间=$succeededAt 首帧视频=" + (firstVideoFrameAt ?: "未建立")

    companion object {
        /** 只留指引用：SHA-256 前 8 字节的十六进制（16 个字符），不保留密钥本体。 */
        fun fingerprint(bytes: ByteArray): String = Sha256.digest(bytes).copyOf(8).toHex()
    }
}

/**
 * 长期身份与信任关系的存储接口。core 只定义接口和一个内存实现；落盘（以及加密保护私钥）由平台层实现。
 *
 * 认证只在首次配对成功时写一次（[commitPairing]），失败的会话不改动存储。
 */
interface TrustStore {
    fun findLocalIdentity(serviceId: ServiceId, authId: ByteArray): LocalIdentity?

    /**
     * 0.3.26：列出某个认证服务身份下的**全部**本机长期身份。默认实现返回空列表（不认识这种存储）。
     *
     * 只给 [ensureLocalIdentity] 用：判断「库里到底有没有可用身份」不能只按 authId 查——authId 规则一变，
     * 按新 authId 必然查不到，会误判成「没有身份」而再生成一把新密钥，这正是 0.3.25 的错位根源。
     */
    fun localIdentities(serviceId: ServiceId): List<LocalIdentity> = emptyList()

    /**
     * 0.3.26：单独写一条本机长期身份（覆盖同 serviceId 下同 authId、以及同私钥种子的旧记录）。默认实现抛 [IOException]。
     *
     * 与 [commitPairing] 分开：身份要在配对**之前**就落盘，这样同一进程内 authId 与私钥永远同源，
     * 不存在「先按旧密钥算 authId、再生成新密钥」的窗口。
     */
    @Throws(IOException::class)
    fun saveLocalIdentity(identity: LocalIdentity) {
        throw IOException("这个存储不支持单独保存本机身份")
    }

    /**
     * 0.3.26：统一的本机身份入口（方案 A 的唯一入口）。
     *
     * [authIdPrefix] 为 null 时退回 0.3.25 的行为（按 [selfAuthId] 查，找不到就新建），仅给老调用点与测试用；
     * 车机侧两条通道都会传前缀，此时：
     * 1. 库里已有「前缀 + 该身份公钥指纹」完全匹配的身份 → 直接用（[EnsuredLocalIdentity.created] = false）；
     * 2. 库里只有一条旧身份、authId 不符合新规则（0.3.25 及以前落盘的）→ 沿用它的**密钥种子**、按新规则换 authId 后落盘
     *    （[EnsuredLocalIdentity.rekeyed] = true）——换号不换钥，手机侧看到的是一台新 authId 的车机，会要求重新配一次码；
     * 3. 什么都没有 → 用 [seedSource] 生成新种子并**先落盘**再返回（[EnsuredLocalIdentity.created] = true）。
     */
    @Throws(IOException::class)
    fun ensureLocalIdentity(
        serviceId: ServiceId,
        selfAuthId: String,
        authIdPrefix: String? = null,
        /**
         * 0.3.41 遗留的「强制换一条新身份」开关；**0.3.43 起调用方一律传 false**。
         *
         * 原意是：手机以 errorCode=17 拒过本机证明时，认为手机缓存的公钥更早，于是换一条全新身份让手机重配。
         * 真机日志证明这个方向是反的——手机永远按它缓存的 authId/公钥验本机，本机一换号，它手上那把立刻作废，
         * 17 只会更稳定复现；而且每换一次库里就多一条身份，手机端仍对着更早那把。原版 HiCar 2.1 的身份来自
         * `RootKeyGenerator` 分片密钥文件，读出来就一直用，认证失败既不换号也不重建。
         *
         * 参数保留只为不动公开签名，新代码不要再打开它；恢复路径是「手机端删掉车机记录后重新配对」。
         */
        discardExisting: Boolean = false,
        seedSource: () -> ByteArray,
    ): EnsuredLocalIdentity {
        if (discardExisting) {
            val seed = seedSource()
            val authId = authIdPrefix
                ?.let { LocalAuthId.derive(it, Ed25519Keys.publicKey(seed)) }
                ?: selfAuthId
            val identity = LocalIdentity(
                serviceId = serviceId,
                authId = authId.toByteArray(Charsets.US_ASCII),
                privateKey = seed,
            )
            saveLocalIdentity(identity)
            return EnsuredLocalIdentity(identity, created = true, rekeyed = true)
        }
        if (authIdPrefix == null) {
            val found = findLocalIdentity(serviceId, selfAuthId.toByteArray(Charsets.US_ASCII))
                ?: return EnsuredLocalIdentity(LocalIdentity(serviceId, selfAuthId.toByteArray(Charsets.US_ASCII), seedSource()), created = true)
            return EnsuredLocalIdentity(found, created = false, rekeyed = false)
        }
        require(LocalAuthId.isValidPrefix(authIdPrefix)) {
            "authId 前缀必须是 ${LocalAuthId.DEVICE_PREFIX_LENGTH} 位十六进制，实际「$authIdPrefix」"
        }
        val existing = localIdentities(serviceId)
        // ① 已有按新规则派生、且与自身公钥对得上的身份：直接复用。
        existing.firstOrNull { identity ->
            String(identity.authId, Charsets.US_ASCII) == LocalAuthId.derive(authIdPrefix, identity.publicKey)
        }?.let { return EnsuredLocalIdentity(it, created = false, rekeyed = false) }
        // ①' 0.3.27：已有身份、authId 已经是「某前缀 + 自身公钥指纹」的自洽形态 → **锚定**它，不再按当前设备前缀改写。
        //     deviceId 由车型编号 + 蓝牙地址派生，而蓝牙地址在车机上有多种取址路径且可能失败（本次日志里
        //     `/mnt/vendor/btmac.txt` 被 SELinux 拒绝读、连接侧走 SYSTEM_PROPERTY，诊断侧另一条路径算出不同前缀），
        //     于是同一台车机的设备前缀会在 7816E6C7… / D34C307C… 之间漂移。0.3.26 每次都按当前前缀重写 authId，
        //     手机侧缓存的仍是上次配对时的 authId，免码回连验签必然失败并回 Peer(17)，车机再把自己标成待重配，
        //     之后永远等扫码 —— 这就是「连不上」的直接原因。
        //     公钥没变就不该换 authId：只要后缀指纹对得上自己这把公钥，就一直沿用库里那条。
        existing.firstOrNull { identity -> LocalAuthId.isAnchored(identity.authId, identity.publicKey) }
            ?.let { return EnsuredLocalIdentity(it, created = false, rekeyed = false) }
        // ② 旧身份升级：沿用种子，只按新规则换 authId 并落盘。
        existing.firstOrNull()?.let { legacy ->
            val rekeyed = LocalIdentity(
                serviceId = serviceId,
                authId = LocalAuthId.derive(authIdPrefix, legacy.publicKey).toByteArray(Charsets.US_ASCII),
                privateKey = legacy.privateKey,
            )
            saveLocalIdentity(rekeyed)
            return EnsuredLocalIdentity(rekeyed, created = false, rekeyed = true)
        }
        // ③ 全新：种子只取一次，先落盘再返回，避免「算完 authId 才生成密钥」这类错位重现。
        val seed = seedSource()
        val identity = LocalIdentity(
            serviceId = serviceId,
            authId = LocalAuthId.derive(authIdPrefix, Ed25519Keys.publicKey(seed)).toByteArray(Charsets.US_ASCII),
            privateKey = seed,
        )
        saveLocalIdentity(identity)
        return EnsuredLocalIdentity(identity, created = true, rekeyed = false)
    }

    fun findPeer(serviceId: ServiceId, authId: ByteArray): TrustedPeer?

    /**
     * 首次配对成功：一次性写入本机长期身份（可能是本次新生成的，也可能已存在）和对端记录，
     * 同一身份的旧记录被覆盖。写不进去就抛 [IOException]，本次配对按失败处理。
     */
    @Throws(IOException::class)
    fun commitPairing(identity: LocalIdentity, peer: TrustedPeer)

    /**
     * 删掉某台对端的配对记录，返回是否真的删掉了。
     *
     * 用户在车机上「删除已连接设备」时用。只删对端记录，绝不动本机的长期身份
     * （[TrustStoreSnapshot.identities]）：那是车机自己的密钥，删了会影响其它已配对的手机。
     * 默认实现不删（内存实现与落盘实现各自覆盖）。
     */
    fun removePeer(serviceId: ServiceId, authId: ByteArray): Boolean = false

    /**
     * 把某台对端标记为「待重配」：本机的记录照旧留着，但它下次按免码回连（has_pin=false）来时按未信任处理，
     * 界面直接显示「二维码 + 配对码」，让用户在手机上删掉旧记录再重新扫码。
     *
     * 对端明确拒绝免码回连（errorCode=17，手机上没存下车机公钥）时用这个，不再删记录：
     * 删记录会让用户在车机上看不出发生了什么，也丢掉了「这台手机配过」的痕迹。
     *
     * 0.3.24：标记待重配时**不静默清掉**历史真机确认时间，而是显式作废——原确认时间搬到
     * [pairingVoidedVerifiedAt] 保留下来供诊断核对，[pairingVerifiedAt] 随之变 null（门禁从此不认）。
     * 这样导出头部不会出现「真机确认无」而拒绝点却回显出确认时间。
     * 默认实现不做事。
     */
    fun markReconnectPending(serviceId: ServiceId, authId: ByteArray) {}

    /** 这台对端是否被标记成「待重配」；待重配期间不拿它的旧公钥做免码回连。 */
    fun isReconnectPending(serviceId: ServiceId, authId: ByteArray): Boolean = false

    /** 清掉「待重配」标记（重新配对写库成功、或用户删掉这台设备时）。默认实现不做事。 */
    fun clearReconnectPending(serviceId: ServiceId, authId: ByteArray) {}

    /**
     * 某台对端认证成功（免码回连跑通）时调用，平台层据此更新「最后连接时间」这类旁路元数据。
     * 默认实现不做事。
     */
    fun noteConnected(serviceId: ServiceId, authId: ByteArray) {}

    // ------------------------------------------------------------ 配对记录的时间戳（0.3.22）

    /**
     * 这条配对记录是哪一刻写进库的（墙钟毫秒）。没有记录时返回 null。
     *
     * 两个用途：①诊断导出把「车机记录写入时间」和手机端日志的报错时间直接对齐；
     * ②区分「刚写下的新记录」和「跑了很久的老记录」。默认实现返回 null。
     */
    fun pairingWrittenAt(serviceId: ServiceId, authId: ByteArray): Long? = null

    /**
     * 这条配对记录最后一次被对端真机确认过的时刻（墙钟毫秒）；**当前有效**的确认时间。默认实现返回 null。
     *
     * 「真机确认」0.3.24 起只认一种证据：首帧视频真的解出来了（见 [AccessoryAuthenticator.noteFirstVideoFrame]）。
     * 0.3.23 曾把确认点放在「会话跑进数据通道」，实测那一步与写库同秒发生，等于「写完即可信」；
     * 0x0012 AUTH_ACK 在本链路实测从不出现，只能算「写库确认」。只有写库时间、没有确认时间的记录
     * 一律按「未配对」处理，不再发免码回连——[pairingVerifiedAt] 是免码门禁的**唯一**条件。
     */
    fun pairingVerifiedAt(serviceId: ServiceId, authId: ByteArray): Long? = null

    /**
     * 0.3.24：被显式作废的那次真机确认时刻（墙钟毫秒），只用于诊断打印，不参与任何门禁判定。
     *
     * 待重配（[markReconnectPending]）时把原确认时间搬到这里保留，避免「头部显示真机确认无、
     * 拒绝点却回显出确认时间」的自相矛盾。默认实现返回 null。
     */
    fun pairingVoidedVerifiedAt(serviceId: ServiceId, authId: ByteArray): Long? = null

    /** 记下配对记录的写入时刻（[confirmPairing] 写库成功后立刻调用）。默认实现不做事。 */
    fun markPairingWritten(serviceId: ServiceId, authId: ByteArray, wallClockMillis: Long) {}

    /**
     * 记下对端真机确认的时刻。**唯一调用点**是首帧视频建立时
     * （[AccessoryAuthenticator.noteFirstVideoFrame]），不得在写库流程里就地调用。
     * 默认实现不做事。
     */
    fun markPairingVerified(serviceId: ServiceId, authId: ByteArray, wallClockMillis: Long) {}

    /**
     * 清掉「真机确认」时刻：对端明确拒绝免码回连（errorCode=17）时，这条记录不再算已验证。
     *
     * 0.3.24：这条只做「取消有效」；要让历史确认时间留下来可查，用 [markReconnectPending]
     * （它会把原确认时间搬到 [pairingVoidedVerifiedAt]）。默认实现不做事。
     */
    fun clearPairingVerified(serviceId: ServiceId, authId: ByteArray) {}

    /**
     * 0.3.23：信任库里当前配对记录条数。
     *
     * 0x8080 拒绝点与诊断导出用它说明“本机到底存了几条记录”。默认 0。
     */
    fun peerRecordCount(): Int = 0

    /**
     * 0.3.43：认证成功后把这次成功会话的材料存下来（只存 [SessionMaterial] 里的指纹与参数，不存密钥本体）。
     *
     * 默认空实现：留神，别把「存不下来」当失败。这只是诊断与恢复用的旁路记录，缺了不该让配对失败。
     */
    fun recordSessionMaterial(serviceId: ServiceId, authId: ByteArray, material: SessionMaterial) {}

    /** 0.3.43：读上一次成功会话的材料；没有记录返回 null。 */
    fun findSessionMaterial(serviceId: ServiceId, authId: ByteArray): SessionMaterial? = null

    /**
     * 0.3.43：首帧视频建立——上次成功会话真的投上屏了，补一次时间。没有成功记录时什么都不做。
     */
    fun noteSessionFirstFrame(serviceId: ServiceId, authId: ByteArray, wallClockMillis: Long) {}
}

/** 存储内容的快照，用于持久化（见 [TrustStoreCodec]）。 */
class TrustStoreSnapshot(identities: List<LocalIdentity>, peers: List<TrustedPeer>) {
    val identities: List<LocalIdentity> = identities.toList()
    val peers: List<TrustedPeer> = peers.toList()

    init {
        for (i in this.identities.indices) {
            for (j in 0 until i) {
                require(!this.identities[j].matches(this.identities[i].serviceId, this.identities[i].authId)) {
                    "本机身份重复"
                }
            }
        }
        for (i in this.peers.indices) {
            for (j in 0 until i) {
                require(!this.peers[j].matches(this.peers[i].serviceId, this.peers[i].authId)) { "对端记录重复" }
            }
        }
    }

    override fun toString(): String = "TrustStoreSnapshot(${identities.size} 个本机身份, ${peers.size} 个对端)"

    companion object {
        val EMPTY = TrustStoreSnapshot(emptyList(), emptyList())
    }
}

/** 内存里的 [TrustStore]：测试用，也可以由平台层包一层做落盘。线程安全。 */
class InMemoryTrustStore(initial: TrustStoreSnapshot = TrustStoreSnapshot.EMPTY) : TrustStore {
    private val identities = initial.identities.toMutableList()
    private val peers = initial.peers.toMutableList()

    /** 被标记成「待重配」的对端（authId 十六进制）。记录本身还在 [peers] 里。 */
    private val reconnectPending = linkedSetOf<String>()

    @Synchronized
    override fun findLocalIdentity(serviceId: ServiceId, authId: ByteArray): LocalIdentity? =
        identities.firstOrNull { it.matches(serviceId, authId) }

    /** 0.3.26：某认证服务身份下的全部本机身份，供 [ensureLocalIdentity] 判定「有没有可复用/可换号的旧身份」。 */
    @Synchronized
    override fun localIdentities(serviceId: ServiceId): List<LocalIdentity> =
        identities.filter { it.serviceId == serviceId }

    /**
     * 0.3.26：单独写一条本机身份，不动对端记录。
     *
     * 覆盖口径是「同一把长期密钥」而不是「同一个 authId」：authId 是从公钥派生的，规则一变（0.3.26 换号不换钥的
     * 升级路径）同一把密钥就会换一个新 authId，按 authId 覆盖会把旧记录留在库里，导出诊断里凭空多出一条
     * 「不符合新规则」的身份。这里顺手把同 serviceId、同私钥种子的旧记录一并替换掉。
     */
    @Synchronized
    override fun saveLocalIdentity(identity: LocalIdentity) {
        val seed = identity.privateKey
        identities.removeAll { existing ->
            existing.matches(identity.serviceId, identity.authId) ||
                (existing.serviceId == identity.serviceId && existing.privateKey.contentEquals(seed))
        }
        identities.add(identity)
    }

    @Synchronized
    override fun findPeer(serviceId: ServiceId, authId: ByteArray): TrustedPeer? =
        peers.firstOrNull { it.matches(serviceId, authId) }

    @Synchronized
    override fun commitPairing(identity: LocalIdentity, peer: TrustedPeer) {
        identities.removeAll { it.matches(identity.serviceId, identity.authId) }
        identities.add(identity)
        peers.removeAll { it.matches(peer.serviceId, peer.authId) }
        peers.add(peer)
    }

    /** 删除一台手机的信任记录（例如用户在车机上「忘记此设备」）。 */
    @Synchronized
    override fun removePeer(serviceId: ServiceId, authId: ByteArray): Boolean {
        val removed = peers.removeAll { it.matches(serviceId, authId) }
        val hex = authId.toHex()
        reconnectPending.remove(hex)
        pairingWritten.remove(hex)
        pairingVerified.remove(hex)
        pairingVoidedVerified.remove(hex)
        return removed
    }

    @Synchronized
    override fun markReconnectPending(serviceId: ServiceId, authId: ByteArray) {
        val hex = authId.toHex()
        reconnectPending.add(hex)
        // 0.3.24：显式作废——原确认时间搬到作废槽保留，当前有效确认时间清空（门禁从此不认这条记录）。
        pairingVerified.remove(hex)?.let { pairingVoidedVerified[hex] = it }
    }

    @Synchronized
    override fun isReconnectPending(serviceId: ServiceId, authId: ByteArray): Boolean =
        reconnectPending.contains(authId.toHex())

    @Synchronized
    override fun clearReconnectPending(serviceId: ServiceId, authId: ByteArray) {
        reconnectPending.remove(authId.toHex())
    }

    // ------------------------------------------------------------ 配对记录的时间戳（0.3.22 起）

    /** 配对记录的写入时刻（authId 十六进制 → 墙钟毫秒），删记录时一并清掉。 */
    private val pairingWritten = HashMap<String, Long>()

    /** 配对记录被真机确认的时刻；缺席表示只写过库、还没被真机确认过。 */
    private val pairingVerified = LinkedHashMap<String, Long>()

    /** 0.3.24：被显式作废的那次确认时刻（待重配时从 [pairingVerified] 搬过来），只给诊断看。 */
    private val pairingVoidedVerified = LinkedHashMap<String, Long>()

    @Synchronized
    override fun pairingWrittenAt(serviceId: ServiceId, authId: ByteArray): Long? = pairingWritten[authId.toHex()]

    @Synchronized
    override fun pairingVerifiedAt(serviceId: ServiceId, authId: ByteArray): Long? = pairingVerified[authId.toHex()]

    @Synchronized
    override fun pairingVoidedVerifiedAt(serviceId: ServiceId, authId: ByteArray): Long? =
        pairingVoidedVerified[authId.toHex()]

    @Synchronized
    override fun markPairingWritten(serviceId: ServiceId, authId: ByteArray, wallClockMillis: Long) {
        val hex = authId.toHex()
        pairingWritten[hex] = wallClockMillis
        // 0.3.24：写库不算确认，与文件库同口径——旧的确认时刻搬到作废槽留档，当前有效值清空，
        // 后面必须等首帧视频（noteFirstVideoFrame）才重新置位。
        pairingVerified.remove(hex)?.let { pairingVoidedVerified[hex] = it }
    }

    @Synchronized
    override fun markPairingVerified(serviceId: ServiceId, authId: ByteArray, wallClockMillis: Long) {
        val hex = authId.toHex()
        if (!pairingWritten.containsKey(hex)) pairingWritten[hex] = wallClockMillis
        pairingVerified[hex] = wallClockMillis
        // 有了新的有效确认，旧的作废记录不再有诊断价值。
        pairingVoidedVerified.remove(hex)
    }

    @Synchronized
    override fun clearPairingVerified(serviceId: ServiceId, authId: ByteArray) {
        val hex = authId.toHex()
        // 0.3.24：与文件库同口径——取消有效确认时把原时刻搬到作废槽留档，诊断能看出「曾经确认过」。
        pairingVerified.remove(hex)?.let { pairingVoidedVerified[hex] = it }
    }


    /** 0.3.23：信任库里的配对记录条数，供 0x8080 拒绝点与诊断自证 */
    @Synchronized
    override fun peerRecordCount(): Int = peers.size
    @Synchronized
    fun snapshot(): TrustStoreSnapshot = TrustStoreSnapshot(identities, peers)
}
