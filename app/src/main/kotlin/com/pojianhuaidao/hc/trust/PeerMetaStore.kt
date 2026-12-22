package com.pojianhuaidao.hc.trust

import java.io.File
import java.io.IOException

/**
 * 一台「已连接设备」在设置页要显示的东西：可读名称（手机自己报的，没有就是 null）、蓝牙/网卡地址、最后连接时间。
 *
 * [TrustedPeer][com.pojianhuaidao.hc.core.auth.TrustedPeer] 里只有公钥和身份，没有名称和时间，
 * 所以另存一份旁路元数据。这份数据丢了不影响认证：只是列表里显示成一片空白。
 */
class PeerRecord(
    /** 对端认证身份的十六进制串，和 `TrustedPeer.authId` 一一对应。 */
    val authId: String,
    val name: String? = null,
    val address: String? = null,
    /** 最后连上的时间（毫秒）；没见过就是 0。 */
    val lastConnectedAt: Long = 0L,
    /** 手机拒过免码回连（`Peer(17)`）：这台设备要先重新配对，界面显示成「需要重新配对」。 */
    val reconnectPending: Boolean = false,
    /**
     * 0.3.59：这条配对记录写进信任库的墙钟毫秒（来自 `pairing-meta.txt`，不落在这里的 tsv 里）。
     * 只用于「已配对手机」页显示，丢了就是那一行留空，不影响信任判定。
     */
    val pairingWrittenAt: Long? = null,
    /** 0.3.59：当前有效的真机确认时刻；null 表示写下记录但还没被真机确认过（或已作废）。 */
    val pairingVerifiedAt: Long? = null,
) {
    override fun toString(): String = "PeerRecord(${authId.take(8)}…, 名称=${name ?: "无"}, 地址=${address ?: "无"}" +
        (if (reconnectPending) ", 待重配" else "") + ")"
}

/**
 * 「已连接设备」的旁路元数据：authId（十六进制）→ 名称、地址、最后连接时间。
 *
 * 单独存一个 `peer-meta.tsv`，和信任库文件放在同一目录。行格式是
 * `authId \t 名称 \t 地址 \t 最后连接时间`，字段里的制表符/换行按反斜杠转义，空名称写成空串。
 * 写入走 [FileTrustStore.writeAtomically]：先写临时文件、刷盘、再改名，中途断电不会把旧文件写坏。
 *
 * 线程安全（[Synchronized]）。文件损坏时当空表处理（只是显示不出名称，比打不开设置页好）。
 */
class PeerMetaStore private constructor(val file: File, initial: Map<String, PeerRecord>) {
    private val entries = LinkedHashMap(initial)

    /** 全部记录，按最后连接时间倒序（从没连过的排最后）。 */
    @Synchronized
    fun all(): List<PeerRecord> = entries.values.sortedByDescending { it.lastConnectedAt }

    @Synchronized
    fun find(authId: String): PeerRecord? = entries[authId]

    /**
     * 记下一次连接：已经有记录就更新有值的字段和时间，没有就新建。
     * [name]/[address] 传 null 表示「这次没拿到」，保留原来的值。
     */
    @Synchronized
    @Throws(IOException::class)
    fun remember(authId: String, name: String? = null, address: String? = null, at: Long = System.currentTimeMillis()) {
        if (authId.isEmpty()) return
        val old = entries[authId]
        val next = PeerRecord(
            authId = authId,
            name = name ?: old?.name,
            address = address ?: old?.address,
            lastConnectedAt = maxOf(at, old?.lastConnectedAt ?: 0L),
        )
        entries[authId] = next
        persist()
    }

    /** 删掉一台设备的元数据（用户点「删除」时和信任记录一起清）。返回是否真的删掉了。 */
    @Synchronized
    @Throws(IOException::class)
    fun forget(authId: String): Boolean {
        if (entries.remove(authId) == null) return false
        persist()
        return true
    }

    private fun persist() {
        val text = StringBuilder()
        for (record in entries.values) {
            text.append(escape(record.authId)).append('\t')
                .append(escape(record.name ?: "")).append('\t')
                .append(escape(record.address ?: "")).append('\t')
                .append(record.lastConnectedAt).append('\n')
        }
        FileTrustStore.writeAtomically(file, text.toString().toByteArray(Charsets.UTF_8))
    }

    override fun toString(): String = "PeerMetaStore(${file.name}, ${entries.size} 条)"

    companion object {
        const val FILE_NAME = "peer-meta.tsv"

        /** 打开 [dir] 里的元数据表；没有文件就当空表，解析不了的行直接跳过。 */
        @Throws(IOException::class)
        fun open(dir: File): PeerMetaStore {
            if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("建不了设备元数据目录 ${dir.path}")
            val file = File(dir, FILE_NAME)
            if (!file.isFile) return PeerMetaStore(file, emptyMap())
            val entries = LinkedHashMap<String, PeerRecord>()
            for (line in file.readText(Charsets.UTF_8).split('\n')) {
                val record = parse(line) ?: continue
                entries[record.authId] = record
            }
            return PeerMetaStore(file, entries)
        }

        private fun parse(line: String): PeerRecord? {
            val raw = line.trimEnd('\r')
            if (raw.isEmpty()) return null
            val parts = raw.split('\t')
            if (parts.size < 4) return null
            val authId = unescape(parts[0])
            if (authId.isEmpty()) return null
            val name = unescape(parts[1]).ifEmpty { null }
            val address = unescape(parts[2]).ifEmpty { null }
            val at = parts[3].trim().toLongOrNull() ?: 0L
            return PeerRecord(authId, name, address, at)
        }

        /** 字段里的反斜杠、制表符、换行都要转义，否则整行会被拆错。 */
        private fun escape(value: String): String {
            val out = StringBuilder(value.length)
            for (c in value) {
                when (c) {
                    '\\' -> out.append("\\\\")
                    '\t' -> out.append("\\t")
                    '\n' -> out.append("\\n")
                    '\r' -> out.append("\\r")
                    else -> out.append(c)
                }
            }
            return out.toString()
        }

        private fun unescape(value: String): String {
            val out = StringBuilder(value.length)
            var i = 0
            while (i < value.length) {
                val c = value[i]
                if (c == '\\' && i + 1 < value.length) {
                    when (value[i + 1]) {
                        '\\' -> out.append('\\')
                        't' -> out.append('\t')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        else -> out.append(value[i + 1])
                    }
                    i += 2
                } else {
                    out.append(c)
                    i++
                }
            }
            return out.toString()
        }
    }
}
