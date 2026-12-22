package com.pojianhuaidao.hc.trust

import com.pojianhuaidao.hc.core.auth.InMemoryTrustStore
import com.pojianhuaidao.hc.core.auth.LocalIdentity
import com.pojianhuaidao.hc.core.auth.ServiceId
import com.pojianhuaidao.hc.core.auth.SessionMaterial
import com.pojianhuaidao.hc.core.auth.TrustStore
import com.pojianhuaidao.hc.core.auth.TrustStoreCodec
import com.pojianhuaidao.hc.core.auth.TrustStoreSnapshot
import com.pojianhuaidao.hc.core.auth.TrustedPeer
import com.pojianhuaidao.hc.core.common.MalformedMessageException
import com.pojianhuaidao.hc.core.common.toHex
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

/** 信任库文件内容损坏或版本不认识。不当成空库：里面有本机长期身份，悄悄换掉会让所有已配对的手机都要重新配对。 */
class TrustStoreCorruptException(message: String) : IOException(message)

/**
 * 一条配对记录的时间戳（见 [FileTrustStore.pairingWrittenAt] / [FileTrustStore.pairingVerifiedAt]）。
 *
 * @param writtenAt 记录写进库的墙钟毫秒。
 * @param verifiedAt **当前有效**的真机确认时刻（首帧视频建立时写）；null 表示「写下了但没被真机确认过」，
 *   也包含「确认过但已被显式作废」。
 * @param voidedVerifiedAt 0.3.24：被显式作废的那次确认时刻。待重配时不静默抹掉历史确认，搬到这里留档，
 *   只给诊断打印用，不参与任何门禁判定。
 * @param session 0.3.43：上一次**认证成功**会话的材料（只含指纹与参数，不含密钥本体）。原版 HiCar 认证成功后
 *   会把 AUTH_ID / SESSION_KEY 等一起持久化，下次免码回连拿上次成功的材料去续；本机以前成功完就丢，
 *   17 一来手里没有「上次成功长什么样」比对。这里跟着配对时间戳一起存，纯旁路，不参与任何门禁判定。
 */
internal data class PairingMeta(
    val writtenAt: Long,
    val verifiedAt: Long?,
    val voidedVerifiedAt: Long? = null,
    val session: SessionMaterial? = null,
)

/**
 * 应用私有目录里的信任库：一个目录里一个文件，内容是 core:auth 的版本化格式（[TrustStoreCodec]），
 * 含本机长期身份的私钥。首次配对成功时整份重写：先写同目录的临时文件并刷盘，再改名覆盖，写一半断电也不会坏。
 *
 * 只用 java.io：安卓 8.0 以前没有 java.nio.file。不引用安卓类，可以直接在电脑上测。
 * 目录放在应用私有目录里（不备份的那个），其他应用读不到，所以不再单独检查文件权限。
 *
 * 写盘失败时内存里的内容不变、异常抛给认证层，本次配对按失败处理。线程安全。
 */
class FileTrustStore private constructor(
    val file: File,
    initial: TrustStoreSnapshot,
    /** 「已连接设备」要显示的名称/地址/最后连接时间，单独一份文件（见 [PeerMetaStore]）。 */
    val meta: PeerMetaStore,
) : TrustStore {
    private var memory = InMemoryTrustStore(initial)

    /**
     * 被标记成「待重配」的对端（authId 十六进制）：手机拒了免码回连（errorCode=17）之后，本机记录照旧留着，
     * 但它下次按免码回连来时按未信任处理，界面直接给二维码 + 配对码。
     *
     * 落盘到与信任库同目录的 [PENDING_NAME]（一行一个十六进制 authId）：只放内存时重启就忘，
     * 下次启动又会按「已信任」对这台手机免码回连，手机端照样报 `Peer(17)` 说不认识这台车。
     */
    private val pendingFile = File(file.absoluteFile.parentFile, PENDING_NAME)

    private val reconnectPending = linkedSetOf<String>().apply { addAll(loadPending()) }

    /**
     * 配对记录的时间戳（authId 十六进制 -> 写入时刻 / 真机确认时刻），落盘到同目录的 [PAIRING_META_NAME]。
     *
     * 为什么单独一份文件：`trust-store.bin` 是 core:auth 的版本化格式，加列要动编解码和版本号、老库还得迁移；
     * 而这两列只用于排查和「这条记录被真机确认过没有」，丢了不影响信任判定，所以照 [reconnectPending]
     * 的做法走旁路文本文件。一行一条：`<authId> <写入时刻> <确认时刻|->`。
     */
    private val pairingMetaFile = File(file.absoluteFile.parentFile, PAIRING_META_NAME)

    private val pairingMeta = HashMap<String, PairingMeta>().apply { putAll(loadPairingMeta()) }

    /** 已配对的手机数（日志用）。 */
    val peerCount: Int
        @Synchronized get() = memory.snapshot().peers.size

    /**
     * 「可信且不在待重配」的设备台数。界面判定（首页只摆二维码、设置页「已连接设备」）一律用这个口径，
     * 和认证层 `findPeer(...).takeIf { !isReconnectPending(...) }` 保持同一套标准。
     *
     * 0.3.25：这里**不**加 verifiedAt 条件。0.3.24 及更早写下的记录 verifiedAt 一律为空，
     * 升级后若按「确认时刻存在」判定，老用户会瞬间变成 0 台可信（首页退化成只摆二维码）。
     * 真想看「真正过得了免码门禁几台」用 [verifiedPeerCount]。
     */
    val trustedPeerCount: Int
        @Synchronized get() = memory.snapshot().peers.count { it.authId.toHex() !in reconnectPending }

    /**
     * 真正过得了免码门禁的台数：确认时刻存在、且不在待重配。
     *
     * 0.3.25 新增，只用于日志和排查（0.3.24 的日志里出现过「可信免码 1 台」与
     * 「verifiedAt 为空，本次按未配对处理」并排的矛盾），不参与界面判定。
     */
    val verifiedPeerCount: Int
        @Synchronized get() = memory.snapshot().peers.count { peer ->
            val hex = peer.authId.toHex()
            hex !in reconnectPending && pairingMeta[hex]?.verifiedAt != null
        }

    @Synchronized
    override fun findLocalIdentity(serviceId: ServiceId, authId: ByteArray): LocalIdentity? =
        memory.findLocalIdentity(serviceId, authId)

    /** 0.3.26：某认证服务身份下的全部本机身份，供统一入口 [TrustStore.ensureLocalIdentity] 判定复用/换号。 */
    @Synchronized
    override fun localIdentities(serviceId: ServiceId): List<LocalIdentity> = memory.localIdentities(serviceId)

    /**
     * 0.3.26：把本机长期身份**先落盘**。与 [commitPairing] 同样先在副本上改、写盘成功再换内存，
     * 写不进去时内存与文件都保持原样（此时异常抛给认证层，身份没落盘就不该按新 authId 继续握手）。
     */
    @Synchronized
    override fun saveLocalIdentity(identity: LocalIdentity) {
        val next = InMemoryTrustStore(memory.snapshot())
        next.saveLocalIdentity(identity)
        writeAtomically(file, TrustStoreCodec.encode(next.snapshot()))
        memory = next
    }

    @Synchronized
    override fun findPeer(serviceId: ServiceId, authId: ByteArray): TrustedPeer? = memory.findPeer(serviceId, authId)

    @Synchronized
    override fun commitPairing(identity: LocalIdentity, peer: TrustedPeer) {
        // 先算出新内容、写盘成功后再换内存：写不进去时内存保持原样。
        val next = InMemoryTrustStore(memory.snapshot())
        next.commitPairing(identity, peer)
        writeAtomically(file, TrustStoreCodec.encode(next.snapshot()))
        memory = next
        // 0.3.42：这里**不清**「待重配」标记（回退 0.3.41 的做法）。
        // 0.3.41 在图里写完就清，实测把「配对成功后又立刻被 17 拒」的死循环坐实了：
        // 20:43:07 写库 → 20:43:09 真机确认 → 20:43:18 断开 → 20:43:24 免码回连仍 Peer(17)。
        // 写库只证明「本机记下了这台手机」，不证明「手机记下了本机公钥」；标记一清，下一次上车又按免码回连，
        // 手机手里没有本机公钥，又是 17。恢复点必须是手机真的接受了本机（数据通道建立 / 首帧视频），
        // 见 KotlinAccessoryAuthenticator.noteFullyConnected / noteFirstVideoFrame。
    }

    @Synchronized
    override fun removePeer(serviceId: ServiceId, authId: ByteArray): Boolean {
        // 先在副本上删，写盘成功后换内存：写不进去时内存与文件都保持原样。
        val next = InMemoryTrustStore(memory.snapshot())
        if (!next.removePeer(serviceId, authId)) return false
        writeAtomically(file, TrustStoreCodec.encode(next.snapshot()))
        memory = next
        // 记录都没了：待重配标记和配对时间戳也不用再留着（否则文件里越积越多）。
        val hex = authId.toHex()
        if (reconnectPending.remove(hex)) persistPending()
        if (pairingMeta.remove(hex) != null) persistPairingMeta()
        return true
    }

    // ---- 「待重配」标记 ----

    @Synchronized
    override fun markReconnectPending(serviceId: ServiceId, authId: ByteArray) {
        val hex = authId.toHex()
        if (reconnectPending.add(hex)) persistPending()
        // 0.3.24：显式作废而不是静默清掉——原确认时刻搬到 voidedVerifiedAt 留档，当前有效确认时刻清空，
        // 免码门禁从此不认这条记录；导出头部也能同时说出「原确认时间」和「已作废」。
        val old = pairingMeta[hex]
        if (old != null && old.verifiedAt != null) {
            pairingMeta[hex] = old.copy(verifiedAt = null, voidedVerifiedAt = old.verifiedAt)
            persistPairingMeta()
        }
    }

    @Synchronized
    override fun isReconnectPending(serviceId: ServiceId, authId: ByteArray): Boolean =
        reconnectPending.contains(authId.toHex())

    @Synchronized
    override fun clearReconnectPending(serviceId: ServiceId, authId: ByteArray) {
        if (reconnectPending.remove(authId.toHex())) persistPending()
    }

    /**
     * 认证跑通（免码回连或刚配好）：刷新「最后连接时间」。写不进去不影响连接，只是列表里的时间不动。
     *
     * 这里**不动**「待重配」标记：认证过只说明两边算出了同一把会话密钥，后面的 P2P / 投屏还可能失败
     * （实测 0.3.17 就是这样，免码回连鉴权过了、会话没跑起来，标记被这里提前清掉，界面上的「待重配」
     * 提示一闪就没）。标记只由 [clearReconnectPending] 显式清，调用点是会话真正进入数据通道那一步。
     */
    @Synchronized
    override fun noteConnected(serviceId: ServiceId, authId: ByteArray) {
        remember(authId.toHex())
    }

    // ---- 配对记录的时间戳（排查 0x8080 / errorCode=17 用） ----

    @Synchronized
    override fun pairingWrittenAt(serviceId: ServiceId, authId: ByteArray): Long? =
        pairingMeta[authId.toHex()]?.writtenAt

    @Synchronized
    override fun pairingVerifiedAt(serviceId: ServiceId, authId: ByteArray): Long? =
        pairingMeta[authId.toHex()]?.verifiedAt

    /** 0.3.24：被作废的那次确认时刻，只给诊断用（不参与门禁）。 */
    @Synchronized
    override fun pairingVoidedVerifiedAt(serviceId: ServiceId, authId: ByteArray): Long? =
        pairingMeta[authId.toHex()]?.voidedVerifiedAt

    /** 0.3.23：0x8080 拒绝点与诊断导出要能说出“本机到底存了几条配对记录” */
    @Synchronized
    override fun peerRecordCount(): Int = memory.snapshot().peers.size

    @Synchronized
    override fun markPairingWritten(serviceId: ServiceId, authId: ByteArray, wallClockMillis: Long) {
        val hex = authId.toHex()
        val old = pairingMeta[hex]
        // 0.3.24：写库不算确认。本次写库后 verifiedAt 必须为空，等首帧视频建立才置位；
        // 旧的确认时刻不抹掉，搬到 voidedVerifiedAt 留档（「这台手机曾经确认过」仍可查，但不再生效）。
        val voided = old?.verifiedAt ?: old?.voidedVerifiedAt
        // 0.3.58：这里的 new 会把 [PairingMeta.session] 一起抹掉。12-22 日志就是这么丢的——
        // 12:17:40 固化「PAKE 16B」，12:17:48 首帧写 verifiedAt 时整条重建，材料没了，
        // 于是第二次连接 17 时只报「上次成功会话：无记录」，没法拿配对时的公钥指纹跟本次对比。
        // 写库/确认只该动时间戳，材料原样带着走。
        pairingMeta[hex] = (old ?: PairingMeta(wallClockMillis, null, voided))
            .copy(writtenAt = wallClockMillis, verifiedAt = null, voidedVerifiedAt = voided)
        persistPairingMeta()
    }

    @Synchronized
    override fun markPairingVerified(serviceId: ServiceId, authId: ByteArray, wallClockMillis: Long) {
        val hex = authId.toHex()
        val old = pairingMeta[hex]
        val written = old?.writtenAt ?: wallClockMillis
        // 有了新的有效确认，旧的作废记录不再有诊断价值；会话材料（0.3.43）照旧保留，见上条注释。
        pairingMeta[hex] = (old ?: PairingMeta(written, wallClockMillis, null))
            .copy(writtenAt = written, verifiedAt = wallClockMillis, voidedVerifiedAt = null)
        persistPairingMeta()
    }

    @Synchronized
    override fun clearPairingVerified(serviceId: ServiceId, authId: ByteArray) {
        val hex = authId.toHex()
        val old = pairingMeta[hex] ?: return
        if (old.verifiedAt == null) return
        pairingMeta[hex] = old.copy(verifiedAt = null, voidedVerifiedAt = old.verifiedAt)
        persistPairingMeta()
    }

    // ---- 成功会话材料的落盘（0.3.43） ----

    /**
     * 认证成功：把这次成功会话的材料记到该手机名下。
     *
     * 与 [markPairingVerified] 的关系：两条腿完全分开。会话材料成功不代表「真机确认过」（认证过了却没投上屏也常见），
     * 所以这里不动 writtenAt / verifiedAt / voidedVerifiedAt，只覆盖 session 一栏。
     */
    @Synchronized
    override fun recordSessionMaterial(serviceId: ServiceId, authId: ByteArray, material: SessionMaterial) {
        val hex = authId.toHex()
        // 库里还没有这台手机的时间戳时，用会话成功时刻占位：只影响诊断里「写库时刻」那一行，不参与门禁。
        val old = pairingMeta[hex] ?: PairingMeta(material.succeededAt, null)
        pairingMeta[hex] = old.copy(session = material)
        persistPairingMeta()
    }

    @Synchronized
    override fun findSessionMaterial(serviceId: ServiceId, authId: ByteArray): SessionMaterial? =
        pairingMeta[authId.toHex()]?.session

    /**
     * 首帧视频建立：补上次成功会话的投屏时刻。按「认证成功后必然先于首帧」的时序，
     * 这时的 session 应当是刚写进去的那条；万一是别的手机，也照实只改它自己那条。
     */
    @Synchronized
    override fun noteSessionFirstFrame(serviceId: ServiceId, authId: ByteArray, wallClockMillis: Long) {
        val hex = authId.toHex()
        val old = pairingMeta[hex] ?: return
        val session = old.session ?: return
        if (session.firstVideoFrameAt != null) return
        // SessionMaterial 不是 data class（避免 AnimalSniffer 报 Integer.hashCode），故显式重建。
        pairingMeta[hex] = old.copy(
            session = SessionMaterial(
                succeededAt = session.succeededAt,
                mode = session.mode,
                keyLength = session.keyLength,
                keyFingerprint = session.keyFingerprint,
                selfAuthId = session.selfAuthId,
                selfKeyFingerprint = session.selfKeyFingerprint,
                peerAuthId = session.peerAuthId,
                firstVideoFrameAt = wallClockMillis,
            ),
        )
        persistPairingMeta()
    }

    // ---- 配对时间戳的落盘 ----

    /** 读 [pairingMetaFile]；格式不认识的行直接跳过（诊断信息，坏了也不该让信任库起不来）。 */
    private fun loadPairingMeta(): Map<String, PairingMeta> {
        val file = pairingMetaFile
        if (!file.isFile) return emptyMap()
        val out = HashMap<String, PairingMeta>()
        try {
            file.readLines(Charsets.UTF_8).forEach { line ->
                val parts = line.trim().split(' ')
                if (parts.size < 2) return@forEach
                val hex = parts[0].lowercase()
                if (hex.isEmpty() || hex.length % 2 != 0) return@forEach
                if (!hex.all { c -> c.isDigit() || c in 'a'..'f' }) return@forEach
                val written = parts[1].toLongOrNull() ?: return@forEach
                val verified = parts.getOrNull(2)?.takeIf { it != "-" }?.toLongOrNull()
                // 0.3.24 起第 4 列是「被作废的确认时刻」；老的 2/3 列文件照旧读得进来（缺列即无作废记录）。
                val voided = parts.getOrNull(3)?.takeIf { it != "-" }?.toLongOrNull()
                // 0.3.43 起第 5-12 列是上一次成功会话的材料；老文件缺这些列，session 就是 null（照旧可用）。
                out[hex] = PairingMeta(written, verified, voided, parseSession(parts))
            }
        } catch (e: IOException) {
            out.clear()
        }
        return out
    }

    /**
     * 从一行配对时间戳里解析 0.3.43 追加的成功会话材料（第 5 列起）。
     *
     * 布局：`<成功时刻> <模式> <密钥长度> <密钥指纹> <本机 authId> <本机公钥指纹> <手机 authId> <首帧时刻|->`。
     * 少一列、数字解析不出来都当「没有这条材料」：这是旁路诊断信息，坏了不该让信任库读不起来。
     */
    private fun parseSession(parts: List<String>): SessionMaterial? {
        val at = parts.getOrNull(4)?.takeIf { it != "-" }?.toLongOrNull() ?: return null
        val mode = parts.getOrNull(5)?.takeIf { it != "-" } ?: return null
        val keyLength = parts.getOrNull(6)?.takeIf { it != "-" }?.toIntOrNull() ?: return null
        val keyFp = parts.getOrNull(7)?.takeIf { it != "-" } ?: return null
        val selfAuthId = parts.getOrNull(8)?.takeIf { it != "-" } ?: return null
        val selfKeyFp = parts.getOrNull(9)?.takeIf { it != "-" } ?: return null
        val peerAuthId = parts.getOrNull(10)?.takeIf { it != "-" } ?: return null
        val firstFrame = parts.getOrNull(11)?.takeIf { it != "-" }?.toLongOrNull()
        return SessionMaterial(at, mode, keyLength, keyFp, selfAuthId, selfKeyFp, peerAuthId, firstFrame)
    }

    /** 原子写 [pairingMetaFile]。写不进去不抛：少两列诊断信息，信任判定照旧。 */
    private fun persistPairingMeta() {
        try {
            val text = if (pairingMeta.isEmpty()) {
                ""
            } else {
                pairingMeta.entries.joinToString(separator = "\n", postfix = "\n") { entry ->
                    val meta = entry.value
                    val head = "${entry.key} ${meta.writtenAt} ${meta.verifiedAt ?: "-"} ${meta.voidedVerifiedAt ?: "-"}"
                    // 0.3.43：成功会话材料追加在后面；没有就整段留空，老版本读到的仍是原来那 4 列。
                    val s = meta.session ?: return@joinToString head
                    "$head ${s.succeededAt} ${s.mode} ${s.keyLength} ${s.keyFingerprint} " +
                        "${s.selfAuthId} ${s.selfKeyFingerprint} ${s.peerAuthId} ${s.firstVideoFrameAt ?: "-"}"
                }
            }
            writeAtomically(pairingMetaFile, text.toByteArray(Charsets.UTF_8))
        } catch (e: IOException) {
            // 忽略：内存里的时间戳仍然生效。
        }
    }

    // ---- 「待重配」标记的落盘 ----

    /**
     * 读 [pendingFile]：一行一个十六进制 authId，空行跳过。文件不存在、读不了、内容不像十六进制串时都当空集：
     * 标记丢了最坏只是多试一次免码回连（手机拒了会再标一次），不该让设置页或开始连接整块起不来。
     */
    private fun loadPending(): List<String> {
        val file = pendingFile
        if (!file.isFile) return emptyList()
        return try {
            file.readLines(Charsets.UTF_8)
                .map { it.trim() }
                .filter { it.isNotEmpty() && it.length % 2 == 0 && it.all { c -> c.isDigit() || c in 'a'..'f' || c in 'A'..'F' } }
                .map { it.lowercase() }
        } catch (e: IOException) {
            emptyList()
        }
    }

    /** 原子写 [pendingFile]（复用 [writeAtomically]）。写不进去不抛：标记只在内存里生效，下次被拒会再标。 */
    private fun persistPending() {
        try {
            val text = reconnectPending.joinToString(separator = "\n", postfix = "\n")
            writeAtomically(pendingFile, text.toByteArray(Charsets.UTF_8))
        } catch (e: IOException) {
            // 忽略：内存里的标记仍然生效。
        }
    }

    // ---- 「已连接设备」 ----

    /**
     * 还信任的设备，按最后连接时间倒序。以信任记录为准：元数据丢了的也列出来（名称/时间留空），
     * 免得用户以为手机不在列表里。
     */
    @Synchronized
    fun devices(): List<PeerRecord> {
        val records = meta.all().associateBy { it.authId }
        return memory.snapshot().peers.map { peer ->
            val hex = peer.authId.toHex()
            val record = records[hex]
            val meta = pairingMeta[hex]
            // 待重配的也列出来（用户要能看到并删掉），只是带上标记，界面显示成「需要重新配对」。
            PeerRecord(
                authId = hex,
                name = record?.name,
                address = record?.address,
                lastConnectedAt = record?.lastConnectedAt ?: 0L,
                reconnectPending = hex in reconnectPending,
                // 0.3.59：配对写入时刻 / 真机确认时刻直接并进这条记录，设置页「已配对手机」不用再单独查一遍。
                pairingWrittenAt = meta?.writtenAt,
                pairingVerifiedAt = meta?.verifiedAt,
            )
        }.sortedByDescending { it.lastConnectedAt }
    }

    /**
     * 0.3.22：诊断用的一条配对记录（不含公钥）。「导出诊断日志」拿它列出「这台手机什么时候写的库、
     * 有没有被真机确认过、是不是待重配」，和手机端 `KVStore Not found`、`0x8080` 拒绝点直接对时间。
     */
    data class PairingFact(
        val peerId: String,
        val writtenAt: Long?,
        val verifiedAt: Long?,
        val reconnectPending: Boolean,
        /** 0.3.24：被作废的历史真机确认时间（待重配/重新写库时搬过去的那个），只用于诊断。 */
        val voidedVerifiedAt: Long? = null,
    )

    /** 所有还信任的配对记录的诊断快照，按对端 id 排序（顺序稳定，两次导出能直接 diff）。 */
    @Synchronized
    fun pairingFacts(): List<PairingFact> = memory.snapshot().peers.map { peer ->
        val hex = peer.authId.toHex()
        PairingFact(
            peerId = hex,
            writtenAt = pairingMeta[hex]?.writtenAt,
            verifiedAt = pairingMeta[hex]?.verifiedAt,
            reconnectPending = hex in reconnectPending,
            voidedVerifiedAt = pairingMeta[hex]?.voidedVerifiedAt,
        )
    }.sortedBy { it.peerId }

    /** 某台设备连上了：记下名称/地址（拿不到就沿用旧的），设置页据此显示可读名称与最后连接时间。 */
    @Synchronized
    fun recordConnected(peerAuthId: String, address: String?, name: String? = null) {
        // 入参是认证层带上的原始对端 id 文本（[TrustedPeer.authId] 的 ASCII 副本），要 hexOf 成库里的键；
        // 而 [forgetDevice] 拿到的是已经 hex 过的键，两者不要混。
        remember(hexOf(peerAuthId), address, name)
    }

    /**
     * 用户点「删除」：只删这台对端的信任记录和旁路元数据，返回是否真删掉了。
     *
     * 绝不动本机长期身份（identities）：那是车机自己的密钥，删了其它已配对的手机也会一起连不上。
     */
    @Synchronized
    @Throws(IOException::class)
    fun forgetDevice(peerAuthId: String): Boolean {
        // 这里的入参是 [devices] / [PeerRecord.authId] 给的十六进制串，不能再 hexOf 一次，
        // 否则删掉的是一串并不存在的对端，设置页点「删除」永远失败、待重配设备删不掉。
        val hex = peerAuthId.trim().lowercase()
        val peer = memory.snapshot().peers.firstOrNull { it.authId.toHex() == hex } ?: return false
        if (!removePeer(peer.serviceId, peer.authId)) return false
        if (reconnectPending.remove(hex)) persistPending()
        meta.forget(hex)
        return true
    }

    private fun hexOf(authId: String): String = authId.toByteArray(Charsets.US_ASCII).toHex()

    /** 元数据只是显示用：写盘失败不往上报，列表里那一条先空着。 */
    private fun remember(hex: String, address: String? = null, name: String? = null) {
        try {
            meta.remember(hex, name = name, address = address)
        } catch (e: IOException) {
            // 忽略：名称/时间没写进去不影响认证和连接。
        }
    }

    override fun toString() = "FileTrustStore(${file.name}, ${peerCount} 台手机)"

    companion object {
        const val FILE_NAME = "trust-store.bin"

        /** 「待重配」标记文件：和信任库同目录，一行一个十六进制 authId（见 [reconnectPending]）。 */
        const val PENDING_NAME = "reconnect-pending.txt"

        /**
         * 配对记录时间戳文件：和信任库同目录，一行一条 `<authId> <写入时刻> <确认时刻|->`（见 [pairingMeta]）。
         *
         * 只用于诊断和「这条记录被真机确认过没有」的判断；删掉这个文件只会让诊断少两列，不影响信任判定。
         */
        const val PAIRING_META_NAME = "pairing-meta.txt"

        private const val TEMP_NAME = ".$FILE_NAME.tmp"
        private const val SET_ASIDE_PREFIX = "$FILE_NAME.bad-"

        /**
         * 打开 [dir] 里的信任库；目录不存在就新建，文件不存在就当空库。上次写到一半留下的临时文件直接删掉
         * （改名之前断电，原文件没动过）。
         *
         * @throws TrustStoreCorruptException 文件内容损坏或版本不认识，见 [setAside]。
         * @throws IOException 读不了（目录建不了、不是普通文件、读出错）。
         */
        @Throws(IOException::class)
        fun open(dir: File): FileTrustStore {
            if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("建不了信任库目录 ${dir.path}")
            deleteEventually(File(dir, TEMP_NAME))
            val file = File(dir, FILE_NAME)
            if (!file.exists()) return FileTrustStore(file, TrustStoreSnapshot.EMPTY, PeerMetaStore.open(dir))
            if (!file.isFile) throw IOException("${file.path} 不是普通文件")
            val snapshot = try {
                TrustStoreCodec.decode(file.readBytes())
            } catch (e: MalformedMessageException) {
                throw TrustStoreCorruptException("信任库文件无法解析：${e.message}")
            }
            return FileTrustStore(file, snapshot, PeerMetaStore.open(dir))
        }

        /**
         * 用户确认清除时：把损坏的信任库文件改名留存（`trust-store.bin.bad-时间`，排查用），之后 [open] 得到空库。
         * 没有文件时返回 null。
         */
        @Throws(IOException::class)
        fun setAside(dir: File, wallClockMillis: Long): File? {
            val file = File(dir, FILE_NAME)
            if (!file.exists()) return null
            var target = File(dir, SET_ASIDE_PREFIX + wallClockMillis)
            var n = 1
            while (target.exists()) target = File(dir, SET_ASIDE_PREFIX + wallClockMillis + "-" + n++)
            if (!file.renameTo(target)) throw IOException("把 ${file.name} 改名为 ${target.name} 失败")
            return target
        }

        /**
         * 原子写：先写同目录下的临时文件并刷到磁盘，再改名覆盖目标（同一文件系统内的 rename 是原子的）。
         * 中途失败时目标文件保持原样，临时文件删掉。java.io 打不开目录，改名后没法再刷目录项，这一步省掉。
         */
        @Throws(IOException::class)
        internal fun writeAtomically(target: File, bytes: ByteArray) {
            val dir = target.absoluteFile.parentFile ?: throw IOException("没有上级目录: ${target.path}")
            val temp = File(dir, ".${target.name}.tmp")
            try {
                FileOutputStream(temp).use { out ->
                    out.write(bytes)
                    out.flush()
                    out.fd.sync()
                }
                if (!temp.renameTo(target)) replaceByCopy(temp, target)
            } catch (e: IOException) {
                deleteEventually(temp)
                throw e
            }
        }

        /**
         * 改名失败时的退路：只有目标已存在、且所在文件系统不支持把改名覆盖到已存在的文件时才会走到这里
         * （安卓的 ext4/f2fs 支持，直接改名的原子路径正常；电脑上跑单元测试的 NTFS 不支持）。
         * 这条路不是原子的，只用于「系统不接受 rename 覆盖」的环境，写完删掉临时文件。
         */
        @Throws(IOException::class)
        private fun replaceByCopy(temp: File, target: File) {
            if (!target.exists()) throw IOException("把临时文件改名为 ${target.name} 失败")
            FileInputStream(temp).use { input ->
                FileOutputStream(target).use { out ->
                    input.copyTo(out)
                    out.flush()
                    out.fd.sync()
                }
            }
            deleteEventually(temp)
        }

        /**
         * 删掉一个临时文件；删不掉时短重试几次（最多约 50 毫秒）。删不掉也不抛：临时文件不影响正确性，
         * 下次 [open] 还会再清一次。
         */
        private fun deleteEventually(file: File) {
            for (attempt in 0 until 5) {
                if (file.delete() || !file.exists()) return
                try {
                    Thread.sleep(10L)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }
    }
}
