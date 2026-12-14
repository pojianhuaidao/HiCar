package com.pojianhuaidao.hc.platform.wifi

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 车机自带热点的纯逻辑：认热点网卡、频率推测、BSSID。测试数据都是合成值。 */
class CarHotspotRulesTest {

    // ---------------------------------------------------------------- 认热点网卡

    @Test
    fun singleRadioCarSwapsItsWifiAddressForTheHotspotAddressOnTheSameInterface() {
        val before = mapOf("wlan0" to setOf("192.168.43.7"), "rmnet_data0" to setOf("10.0.0.2"))
        val after = mapOf("wlan0" to setOf("192.168.43.1"), "rmnet_data0" to setOf("10.0.0.2"))
        assertEquals("wlan0" to "192.168.43.1", CarHotspotRules.pickInterface(before, after))
    }

    @Test
    fun aSeparateHotspotInterfaceWinsOverAnotherNewAddress() {
        val before = mapOf("wlan0" to setOf("192.168.1.20"))
        // 车机 WiFi 正好重新拿了地址、热点也开了：热点网卡名更像，选它。
        val after = mapOf("wlan0" to setOf("192.168.1.21"), "swlan0" to setOf("192.168.123.45"))
        assertEquals("swlan0" to "192.168.123.45", CarHotspotRules.pickInterface(before, after))
        val withAp = mapOf("wlan0" to setOf("192.168.1.20"), "ap0" to setOf("192.168.200.1"), "wlan1" to setOf("192.168.201.1"))
        assertEquals("ap0" to "192.168.200.1", CarHotspotRules.pickInterface(before, withAp))
    }

    @Test
    fun interfacesThatAreNeverTheHotspotAreIgnored() {
        val after = mapOf(
            "tun0" to setOf("10.8.0.2"), "rmnet0" to setOf("10.1.1.1"), "p2p-wlan0-0" to setOf("192.168.49.1"),
            "rndis0" to setOf("192.168.42.129"), "eth0" to setOf("172.16.0.5"), "lo" to setOf("127.0.0.1"),
        )
        assertNull(CarHotspotRules.pickInterface(emptyMap(), after))
        assertNull(CarHotspotRules.rankOf("ccmni1"))
        assertEquals(0, CarHotspotRules.rankOf("AP0"))
        assertEquals(1, CarHotspotRules.rankOf("wlan0"))
        assertEquals(2, CarHotspotRules.rankOf("br0"))
    }

    @Test
    fun withoutANewAddressOnlyAnUnambiguousInterfaceIsTaken() {
        // 热点在快照之前就开着（例如本机别的应用开的）：在最像热点的网卡里找。
        val ap = mapOf("wlan0" to setOf("192.168.1.20"), "ap0" to setOf("192.168.44.1"))
        assertEquals("ap0" to "192.168.44.1", CarHotspotRules.pickInterface(ap, ap))
        // 只有一块 wlan 网卡、一个地址：用它。
        val single = mapOf("wlan0" to setOf("192.168.43.1"))
        assertEquals("wlan0" to "192.168.43.1", CarHotspotRules.pickInterface(single, single))
        // 两个都可能：分不出来，不猜。
        val two = mapOf("wlan0" to setOf("192.168.1.20"), "wlan1" to setOf("192.168.43.1"))
        assertNull(CarHotspotRules.pickInterface(two, two))
        assertNull(CarHotspotRules.pickInterface(emptyMap(), emptyMap()))
    }

    @Test
    fun onlyUsableIpv4Counts() {
        assertTrue(CarHotspotRules.usableIpv4("192.168.43.1"))
        for (bad in listOf("0.0.0.0", "127.0.0.1", "169.254.3.4", "224.0.0.1", "255.255.255.255", "192.168.1", "1.2.3.256", "a.b.c.d", "1..2.3")) {
            assertFalse(CarHotspotRules.usableIpv4(bad), bad)
        }
        val after = mapOf("wlan0" to setOf("169.254.10.10", "192.168.43.1"))
        assertEquals("wlan0" to "192.168.43.1", CarHotspotRules.pickInterface(emptyMap(), after))
    }

    /** 能一边连 WiFi 一边开热点的车机（车主在安卓 13 车机上遇到）：车机自己 WiFi 的地址恰好在开热点时出现，不能当成热点地址。 */
    @Test
    fun stationAddressIsNeverTakenForTheHotspot() {
        val station = "192.168.1.23"
        val early = mapOf("wlan0" to setOf(station))
        assertNull(CarHotspotRules.pickInterface(emptyMap(), early, stationIp = station), "热点网卡的地址还没出现，接着等")
        val later = early + ("ap0" to setOf("192.168.15.1"))
        assertEquals("ap0" to "192.168.15.1", CarHotspotRules.pickInterface(emptyMap(), later, stationIp = station))
        assertEquals("ap0" to "192.168.15.1", CarHotspotRules.pickInterface(early, later, stationIp = station))
        // 读不到车机 WiFi 的地址、前后快照一样只有 wlan0：车机 WiFi 还开着时兜底先不用，到点再用。
        assertNull(CarHotspotRules.pickInterface(early, early, stationIp = null, wlanFallback = false))
        assertEquals("wlan0" to station, CarHotspotRules.pickInterface(early, early, stationIp = null, wlanFallback = true))
        // 开热点时车机 WiFi 断开、热点就在 wlan0 上（比亚迪安卓 10）：照旧选 wlan0。
        assertEquals("wlan0" to "192.168.46.1", CarHotspotRules.pickInterface(emptyMap(), mapOf("wlan0" to setOf("192.168.46.1")), stationIp = null))
    }

    // ---------------------------------------------------------------- 频率

    @Test
    fun frequencyIsTakenFromAConfiguredChannelOtherwiseGuessedByBand() {
        assertEquals(
            2412 to HotspotFrequencySource.CONFIGURED,
            CarHotspotRules.estimateFrequency(HotspotBandHint(WifiBand.GHZ_2, 1)),
        )
        assertEquals(
            5180 to HotspotFrequencySource.CONFIGURED,
            CarHotspotRules.estimateFrequency(HotspotBandHint(WifiBand.GHZ_5, 36)),
        )
        assertEquals(
            2437 to HotspotFrequencySource.ASSUMED_BAND,
            CarHotspotRules.estimateFrequency(HotspotBandHint(WifiBand.GHZ_2, 0)),
        )
        assertEquals(
            5745 to HotspotFrequencySource.ASSUMED_BAND,
            CarHotspotRules.estimateFrequency(HotspotBandHint(WifiBand.GHZ_5, 0)),
        )
        // 信道和频段对不上：不信信道，按频段推测。
        assertEquals(
            2437 to HotspotFrequencySource.ASSUMED_BAND,
            CarHotspotRules.estimateFrequency(HotspotBandHint(WifiBand.GHZ_2, 149)),
        )
        assertEquals(2437 to HotspotFrequencySource.ASSUMED_DEFAULT, CarHotspotRules.estimateFrequency(null))
        assertEquals(2437 to HotspotFrequencySource.ASSUMED_DEFAULT, CarHotspotRules.estimateFrequency(HotspotBandHint(null, 6)))
        assertFalse(HotspotFrequencySource.ASSUMED_DEFAULT.verified)
        assertTrue(HotspotFrequencySource.CONFIGURED.verified)
    }

    @Test
    fun reportedFrequencyBeatsGuesses() {
        assertEquals(5180 to HotspotFrequencySource.REPORTED, CarHotspotRules.estimateFrequency(HotspotBandHint(WifiBand.GHZ_2, 0), reportedMhz = 5180))
        assertEquals(2412 to HotspotFrequencySource.REPORTED, CarHotspotRules.estimateFrequency(null, reportedMhz = 2412))
        assertEquals(2437 to HotspotFrequencySource.ASSUMED_DEFAULT, CarHotspotRules.estimateFrequency(null, reportedMhz = 0))
        // 连接串只认 2.4 / 5 GHz：6 GHz 或不合法的值不用，照旧推测。
        assertEquals(2437 to HotspotFrequencySource.ASSUMED_DEFAULT, CarHotspotRules.estimateFrequency(null, reportedMhz = 5955))
        assertEquals(2437 to HotspotFrequencySource.ASSUMED_DEFAULT, CarHotspotRules.estimateFrequency(null, reportedMhz = 2413))
        assertTrue(CarHotspotRules.isWifiChannelFrequency(2484))
        assertTrue(CarHotspotRules.isWifiChannelFrequency(5745))
    }

    // ---------------------------------------------------------------- BSSID

    @Test
    fun bssidPrefersTheConfigThenTheInterfaceThenAPlaceholder() {
        assertEquals("0a:1b:2c:3d:4e:5f" to HotspotMacSource.CONFIG, CarHotspotRules.pickBssid("0A:1B:2C:3D:4E:5F", null))
        val mac = byteArrayOf(0x0a, 0x11, 0x22, 0x33, 0x44, 0x55)
        assertEquals("0a:11:22:33:44:55" to HotspotMacSource.INTERFACE, CarHotspotRules.pickBssid(null, mac))
        assertEquals("0a:11:22:33:44:55" to HotspotMacSource.INTERFACE, CarHotspotRules.pickBssid("02:00:00:00:00:00", mac))
        assertEquals(MacText.PLACEHOLDER to HotspotMacSource.PLACEHOLDER, CarHotspotRules.pickBssid(null, null))
        assertEquals(MacText.PLACEHOLDER to HotspotMacSource.PLACEHOLDER, CarHotspotRules.pickBssid("", ByteArray(6)))
    }

    @Test
    fun reportedBssidComesAfterConfigBeforeInterface() {
        val mac = byteArrayOf(0x0A, 0x11, 0x22, 0x33, 0x44, 0x55)
        assertEquals("1a:2b:3c:4d:5e:6f" to HotspotMacSource.REPORTED, CarHotspotRules.pickBssid(null, mac, reportedBssid = "1A:2B:3C:4D:5E:6F"))
        assertEquals("0a:1b:2c:3d:4e:5f" to HotspotMacSource.CONFIG, CarHotspotRules.pickBssid("0a:1b:2c:3d:4e:5f", mac, reportedBssid = "1a:2b:3c:4d:5e:6f"))
        // 系统回报的是占位值：跳过，用网卡地址；都没有才用占位值。
        assertEquals("0a:11:22:33:44:55" to HotspotMacSource.INTERFACE, CarHotspotRules.pickBssid(null, mac, reportedBssid = MacText.PLACEHOLDER))
        assertEquals(MacText.PLACEHOLDER to HotspotMacSource.PLACEHOLDER, CarHotspotRules.pickBssid(null, null, reportedBssid = null))
        // 读不到网卡硬件地址（安卓 11 起）：用 IPv6 链路本地地址反推的；硬件地址读得到时仍用硬件地址。
        assertEquals("1a:2b:3c:4d:5e:6f" to HotspotMacSource.LINK_LOCAL, CarHotspotRules.pickBssid(null, null, null, "1a:2b:3c:4d:5e:6f"))
        assertEquals("0a:11:22:33:44:55" to HotspotMacSource.INTERFACE, CarHotspotRules.pickBssid(null, mac, null, "1a:2b:3c:4d:5e:6f"))
        assertEquals(MacText.PLACEHOLDER to HotspotMacSource.PLACEHOLDER, CarHotspotRules.pickBssid(null, null, null, MacText.PLACEHOLDER))
    }
}
