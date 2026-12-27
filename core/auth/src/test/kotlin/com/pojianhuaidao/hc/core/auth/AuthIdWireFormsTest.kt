package com.pojianhuaidao.hc.core.auth

import com.pojianhuaidao.hc.core.auth.hichain.AuthIdForms
import com.pojianhuaidao.hc.core.auth.hichain.HiChainBuild
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 0.3.72：authId 两种形态的契约测试。
 *
 * 现实约束：手机 hichain 内部按 **32 字节二进制**给 authId 建索引（手机 hilog
 * `AuthMetaGetPeerMetaNodeIdByPeerAuthId# not found by authId` / `generate_service_id Service type length is: 0`），
 * 而 0.3.71 及以前报文里下发的是 `hex()` 之后的 **128 个字符**（64 字节 ASCII 文本再逐字节转十六进制），
 * 超过 hichain 自己的 `AUTH_ID = 64` 上限，手机永远对不上。
 *
 * C 参考实现向量（[Vectors]）用的是 64 字节 ASCII 口径，因此那一套测试由
 * `core/auth/build.gradle.kts` 注入 `hicar.authIdWire=false` 锁回旧形态；
 * 本文件只验证「二进制 32 字节 → 报文里 64 个字符」这条真机口径的换算契约，不参与向量比对。
 */
class AuthIdWireFormsTest {

    private val hexText = "00112233445566778899AABBCCDDEEFF00112233445566778899AABBCCDDEEFF"

    @AfterTest
    fun restoreFlags() {
        // 测试任务默认注入了 hicar.authIdWire=false，这里改回单测基线，避免影响其它用例。
        AuthCompatFlags.authIdWireBinary = false
    }

    @Test
    fun hexTextDecodesTo32BytesAndRoundTrips() {
        val wire = AuthIdForms.toWire(hexText.toByteArray(Charsets.US_ASCII))
        assertEquals(32, wire.size)
        assertTrue(AuthIdForms.isBinary(wire))
        assertEquals(hexText, AuthIdForms.toText(wire))
    }

    @Test
    fun nonHexIdIsLeftUntouched() {
        // 前缀 + 公钥指纹之外的历史写法不是合法十六进制时不能抛，原样返回（老记录仍能查）。
        val raw = "CAR-DEVICE-0001".toByteArray(Charsets.US_ASCII)
        assertContentEquals(raw, AuthIdForms.toWire(raw))
        assertFalse(AuthIdForms.isHexText(raw))
    }

    @Test
    fun binaryIdProduces64CharPeerAuthIdInStartResponse() {
        // 32 字节二进制经 hex() 后是 64 个字符，正好卡在 hichain 的 AUTH_ID 上限。
        val text = HiChainBuild.authStartResponse(
            authData = ByteArray(92),
            challenge = ByteArray(16),
            epk = ByteArray(32),
            salt = ByteArray(16),
            selfAuthId = AuthIdForms.toWire(hexText.toByteArray(Charsets.US_ASCII)),
            peerUserType = 0,
        )
        val value = peerAuthIdOf(text)
        assertEquals(64, value.length)
        assertEquals(hexText, value)
    }

    @Test
    fun asciiIdStillProducesTheLegacy128CharForm() {
        // 0.3.71 及以前：把 64 个 ASCII 字符再 hex 一次，得到 128 个字符——超上限，手机查不到。
        val text = HiChainBuild.authStartResponse(
            authData = ByteArray(92),
            challenge = ByteArray(16),
            epk = ByteArray(32),
            salt = ByteArray(16),
            selfAuthId = hexText.toByteArray(Charsets.US_ASCII),
            peerUserType = 0,
        )
        assertEquals(128, peerAuthIdOf(text).length)
    }

    private fun peerAuthIdOf(text: String): String {
        val key = "\"peerAuthId\":\""
        val start = text.indexOf(key)
        assertTrue(start >= 0, "应答里没有 peerAuthId 字段：$text")
        val from = start + key.length
        return text.substring(from, text.indexOf('"', from))
    }
}
