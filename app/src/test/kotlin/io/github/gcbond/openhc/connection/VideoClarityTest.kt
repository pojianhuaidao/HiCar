package io.github.gcbond.openhc.connection

import io.github.gcbond.openhc.core.session.DisplaySettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 清晰度 → 声明给手机的目标码率。0.3.44 起口径对齐车机固件 hicar.properties（默认 5、上限 10 Mbps）。 */
class VideoClarityTest {

    @Test
    fun standardIsTheDefaultAndDeclaresFiveMbps() {
        assertEquals(VideoClarity.STANDARD, VideoClarity.DEFAULT)
        assertEquals(5_000_000, VideoClarity.STANDARD.bitrate, "标准按固件 DefaultBitrate 声明 5 Mbps")
    }

    @Test
    fun highAndHighestAreCappedAtTheFirmwareMaxBitrate() {
        assertEquals(10_000_000, VideoClarity.HIGH.bitrate)
        assertEquals(10_000_000, VideoClarity.HIGHEST.bitrate, "固件 MaxBitrate 就是上限，最高档不再往上开")
        assertEquals(listOf(VideoClarity.STANDARD, VideoClarity.HIGH, VideoClarity.HIGHEST), VideoClarity.entries, "设置页按这个顺序列出")
    }

    @Test
    fun declaredBitratesStayInTheProtocolRange() {
        for (clarity in VideoClarity.entries) {
            val bitrate = clarity.bitrate ?: continue
            assertTrue(bitrate in VideoClarity.MIN_BITRATE..VideoClarity.MAX_BITRATE, "$clarity: $bitrate")
        }
    }

    @Test
    fun storedKeysRoundTripAndUnknownTextFallsBackToStandard() {
        for (clarity in VideoClarity.entries) assertEquals(clarity, VideoClarity.parse(clarity.key))
        for (bad in listOf(null, "", "HIGH", "high ", "max", "12000000")) {
            assertEquals(VideoClarity.STANDARD, VideoClarity.parse(bad), "$bad")
        }
    }

    @Test
    fun clarityOnlyChangesTheBitrate() {
        val plain = DisplaySettings(width = 1920, height = 1080, fps = 55, dpi = 240, density = 1.5, gop = 110)
        for (clarity in VideoClarity.entries) {
            val declared = plain.withClarity(clarity)
            assertEquals(clarity.bitrate, declared.bitrate, "$clarity")
            assertEquals(listOf(1920, 1080, 55, 240, 110), listOf(declared.width, declared.height, declared.fps, declared.dpi, declared.gop))
            assertEquals(plain.density, declared.density)
        }
    }

    @Test
    fun clarityOverridesAnyBitrateAlreadyOnTheCanvas() {
        val withBitrate = DisplaySettings(width = 1280, height = 720, fps = 30, dpi = 160, density = 1.0, gop = 60, bitrate = 8_000_000)
        assertEquals(5_000_000, withBitrate.withClarity(VideoClarity.STANDARD).bitrate, "标准也声明，覆盖画布原有码率")
        assertEquals(10_000_000, withBitrate.withClarity(VideoClarity.HIGHEST).bitrate)
    }

    @Test
    fun logTextSaysWhichBitrateIsDeclared() {
        assertTrue("不声明" in VideoClarity.describe(null), "describe 仍要能描述没有码率的情况")
        assertEquals("10000000 bit/s", VideoClarity.describe(VideoClarity.HIGH.bitrate))
    }
}
