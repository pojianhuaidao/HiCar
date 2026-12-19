package com.pojianhuaidao.hc.wifi

/**
 * 经车机本机的网络 ADB、以 shell 身份跑本应用安装包里的小程序（[ScanSwitchMain]、[HotspotSwitchMain]）的公共部分：
 * 结果、命令行和输出格式、调度接口。只有两个可选功能用到（暂停车机 WiFi 扫描、自动打开车机热点），都默认关。
 */
enum class AdbSwitchResult {
    /** 改好了。 */
    DONE,

    /** 检查：ADB 授权了、系统有这个接口，整条路走得通。 */
    READY,

    /** 要打开的东西本来就开着，没动它（车机热点）。 */
    ALREADY_ON,

    /** 车机本机的网络 ADB 没开（端口连不上）。 */
    ADB_OFF,

    /** 端口通了，但车机不认这把调试钥匙（握手被拒，而且没弹授权框）。 */
    HANDSHAKE_REJECTED,

    /** 车机没授权这个应用调试（没点允许）。 */
    NOT_APPROVED,

    /** 车机只接受加密的「无线调试」，不支持。 */
    TLS_ONLY,

    /** 车机系统里没有这个接口。 */
    UNSUPPORTED,

    /** 系统拒绝了 shell 身份调用。 */
    DENIED,

    /** 其他错误：超时、输出不对。 */
    FAILED,
}

/**
 * 一个小程序的命令行和输出：`CLASSPATH=<安装包> app_process /system/bin <入口类> <命令>`，输出里找 `头|结果|说明` 那一行；
 * 没有（小程序超时退出、起不来）或结果不认识时算 [AdbSwitchResult.FAILED]。
 */
class AdbHelper(val mainClass: String, private val header: String, private val commands: Set<String>) {
    fun line(apkPath: String, command: String): String {
        require(command in commands)
        return "CLASSPATH=${quote(apkPath)} app_process /system/bin $mainClass $command"
    }

    fun parse(output: String): AdbSwitchResult {
        val line = foundLine(output) ?: return AdbSwitchResult.FAILED
        return when (line.split('|').getOrNull(1)) {
            "DONE" -> AdbSwitchResult.DONE
            "READY" -> AdbSwitchResult.READY
            "ALREADY_ON" -> AdbSwitchResult.ALREADY_ON
            "UNSUPPORTED" -> AdbSwitchResult.UNSUPPORTED
            "DENIED" -> AdbSwitchResult.DENIED
            else -> AdbSwitchResult.FAILED
        }
    }

    /**
     * 输出里 `头|结果|说明` 那一整行，写日志用：说明里带的是哪个接口缺了、哪个重载调不通，
     * 车主报「热点又没开回来」时凭这一行就能定位，不用再猜。
     */
    fun foundLine(output: String): String? =
        output.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("$header|") }

    /** 单引号括起来，路径里的单引号按 shell 规矩转义。 */
    private fun quote(text: String) = "'" + text.replace("'", "'\\''") + "'"
}

/** 跑一个小程序（阻塞，几秒到十几秒）。[ask] 为真时车机不认这个应用的钥匙就弹「允许调试吗」等车主点。 */
fun interface AdbHelperRunner {
    fun run(command: String, ask: Boolean): AdbSwitchResult
}

/** 「我们改了车机、还没改回去」的记号，存在磁盘上：进程中途没了，下次启动按它改回去。 */
interface PendingJournal {
    var pending: Boolean
}

/** 调度：都在同一个后台线程上按顺序跑。 */
interface AdbWorker {
    fun execute(task: () -> Unit)

    /** [delayMillis] 后跑；返回取消用的函数。 */
    fun schedule(delayMillis: Long, task: () -> Unit): () -> Unit
}

/**
 * 0.3.50：ADB 这条路失败时，车主到底该动哪个开关。
 *
 * 以前所有失败都只报「没开或没授权」，车主只能猜。实测现场最多的是「车机重启后远程调试被固件关掉」，
 * 其次是「钥匙被拒」，真正「没点允许」反而少；三者做法完全不同，必须分开说。
 */
fun AdbSwitchResult.accessAdvice(brief: Boolean = false): String = when (this) {
    AdbSwitchResult.ADB_OFF -> if (brief) {
        "车机重启后「远程调试」会被关掉，回开发者选项重新打开"
    } else {
        "车机本机 5555 端口连不上：车机重启后「远程调试」会被固件关掉，回开发者选项把「远程调试」和「USB 调试」重新打开（无线调试不行，它要求车机先连 WiFi，还会把 5555 变成只收加密连接）"
    }
    AdbSwitchResult.HANDSHAKE_REJECTED -> if (brief) {
        "车机不认这把调试钥匙，去开发者选项清掉已授权密钥后重试"
    } else {
        "端口是通的，但车机不认这把调试钥匙：去开发者选项清掉已授权的调试密钥，再点一次「读取热点」重新授权"
    }
    AdbSwitchResult.NOT_APPROVED -> if (brief) {
        "车机没授权：再点一次「读取热点」，并在车机上点允许"
    } else {
        "端口是通的，只差授权：车机上会弹「允许调试吗」，勾「始终允许」后点允许，再点「读取热点」"
    }
    AdbSwitchResult.TLS_ONLY -> if (brief) {
        "车机只收加密的无线调试，改用车机热点手填名称口令"
    } else {
        "车机只接受加密的无线调试，普通 shell 通不了：改用「车机自带热点」并手填名称口令"
    }
    AdbSwitchResult.UNSUPPORTED -> "车机系统里没有这个接口"
    AdbSwitchResult.DENIED -> "车机系统不让 shell 身份调用"
    AdbSwitchResult.FAILED -> "端口通但握手或命令没走完（超时或输出不对），具体看上一行日志"
    else -> ""
}
