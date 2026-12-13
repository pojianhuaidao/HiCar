package io.github.gcbond.openhc.core.auth

/**
 * 认证层诊断输出（0.3.35 全量诊断包）。
 *
 * `core:auth` 是纯 JVM 模块，不能引用 `android.util.Log`，所以由应用层启动时注入
 * [sink]，认证层把 STS 的**全量密码学参数**（签名原文、签名、双方临时公钥、salt、
 * sessionKey、authData 明文/密文、本机长期公钥、记录里的对端长期公钥）整串交给它。
 *
 * 为什么必须全量：手机免码回连回 17（`VERIFY_PROOF_FAILED`）时，日志里原先只有字段
 * 前 8 字节指纹，离线无法复算「签名原文拼法 / authData 封装 / 长期公钥是否为同一把」
 * 三者中的哪一个错了，只能靠反复盲改试错。全量落盘后，一次实车失败即可在电脑上用
 * X25519 + HKDF + AES-GCM + Ed25519 复算每一步，直接定位到具体环节。
 *
 * 注意：这些值只在**本机**日志里出现，是一次性会话随机数与会话密钥，不包含长期私钥、
 * PIN、也不包含可复用的凭据；导出日志前用户自己决定是否分享。
 */
object AuthDiagnostics {

    /** 应用层注入的日志出口；未注入时诊断静默丢弃（单元测试、非安卓环境）。 */
    @Volatile
    var sink: ((String) -> Unit)? = null

    /** 全量诊断是否打开：注入 [sink] 即打开。 */
    val enabled: Boolean get() = sink != null

    internal fun emit(message: String) {
        remember(message)
        val target = sink ?: return
        try {
            target(message)
        } catch (e: RuntimeException) {
            // 诊断输出绝不能影响认证本身。
        }
    }

    /**
     * 0.3.39：最近 [MAX_LINES] 行认证诊断的内存副本。
     *
     * 为什么留这份：写进文件的那一份受日志文件轮转（两份 × 2MB）和「导出时把整份日志内嵌」影响，
     * 免码回连 17 的那几行一旦被后续日志挤出文件，就只能再上一次实车。留一份内存副本，导出诊断时
     * 单独成段、一定带得出来，17 的现场证据不会再被冲掉。
     */
    private val recent = ArrayDeque<String>()

    private fun remember(message: String) {
        val line = if (message.length > MAX_LINE_CHARS) message.take(MAX_LINE_CHARS) + "…（截断，原长 ${message.length}）" else message
        synchronized(recent) {
            recent.addLast(line)
            while (recent.size > MAX_LINES) recent.removeFirst()
        }
    }

    /** 诊断导出用：按发生顺序返回内存里留着的认证诊断行（最多 [MAX_LINES] 行）。 */
    fun recentLines(): List<String> = synchronized(recent) { recent.toList() }

    private const val MAX_LINES = 300
    private const val MAX_LINE_CHARS = 8_000
}

/** 诊断用的全量十六进制（大写，无分隔）。 */
internal fun ByteArray.diagHex(): String {
    if (isEmpty()) return "空"
    val digits = "0123456789ABCDEF"
    val out = StringBuilder(size * 2)
    for (b in this) {
        val v = b.toInt() and 0xFF
        out.append(digits[v ushr 4]).append(digits[v and 0x0F])
    }
    return out.toString()
}
