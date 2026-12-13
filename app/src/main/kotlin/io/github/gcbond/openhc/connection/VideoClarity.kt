package io.github.gcbond.openhc.connection

import io.github.gcbond.openhc.core.session.DisplaySettings

/**
 * 设置里的清晰度：决定向手机声明的目标码率（bit/s）。纯逻辑。
 *
 * 0.3.44：三档一律声明码率，口径对齐车机固件的 `/system/etc/hicar.properties`
 * （`DefaultBitrate=5000000`、`MaxBitrate=10000000`、`MinBitrate=500000`）。
 * 原厂 HiCar 在这台车上就是按这套口径向手机声明，之前本机把上限放到 20 Mbps、高/最高声明 12/15 Mbps，
 * 于是同一台手机连原厂和连本机拿到的编码参数不同，回连差异归因时多出一个变量。
 *
 * - 标准（默认）：声明 5 Mbps（对应固件 DefaultBitrate）；
 * - 高：声明 10 Mbps（对应固件 MaxBitrate，固件上限就是 10 Mbps，不再往上开）；
 * - 最高：同样 10 Mbps——档位键保留，只为兼容已存进设置里的文本；固件上限封顶后它不再高于「高」。
 *
 * 实测手机按车机声明的目标码率编码（声明 12 Mbps，手机就用 12 Mbps），但只声明目标、目标低于手机默认值时手机不一定照做
 * （实测声明 5 Mbps 手机仍用约 9 Mbps），所以「标准」档的实际码率要看诊断里手机回什么，这一点本轮专门补了取证日志。
 * 码率越高，手机越耗电、越容易发热（发热后手机会自己降帧），无线连接也越容易拥塞。
 *
 * 声明走 [DisplaySettings.bitrate]：投屏能力里的 `bitrate`，以及设备信息里的码率属性。只声明目标，不声明上下限。
 * 协议里目标码率的取值范围是 [MIN_BITRATE]～[MAX_BITRATE]，各档都在范围内。
 */
enum class VideoClarity(
    /** 存进设置里的文本，与界面文字无关，不能改。 */
    val key: String,
    /** 声明给手机的目标码率（bit/s）。0.3.44 起三档都声明，不再有「不声明」。 */
    val bitrate: Int?,
) {
    STANDARD("standard", 5_000_000),
    HIGH("high", 10_000_000),
    HIGHEST("highest", 10_000_000),
    ;

    companion object {
        val DEFAULT = STANDARD

        /** 协议允许声明的目标码率下限、上限（bit/s）。上限按车机固件 `MaxBitrate=10000000` 收口。 */
        const val MIN_BITRATE = 500_000
        const val MAX_BITRATE = 10_000_000

        /** 解析设置里存的文本；没存过或认不出来按默认。 */
        fun parse(text: String?): VideoClarity = entries.firstOrNull { it.key == text } ?: DEFAULT

        /** 日志用：声明了多少码率。 */
        fun describe(bitrate: Int?): String =
            if (bitrate == null) "不声明（手机按自己的默认码率）" else "$bitrate bit/s"
    }
}

/**
 * 按清晰度定声明的码率，其余参数不变。0.3.44 起三档都声明码率，画布自带的 bitrate 一律被档位覆盖。
 */
fun DisplaySettings.withClarity(clarity: VideoClarity): DisplaySettings = DisplaySettings(
    width = width,
    height = height,
    fps = fps,
    dpi = dpi,
    density = density,
    gop = gop,
    bitrate = clarity.bitrate ?: bitrate,
)
