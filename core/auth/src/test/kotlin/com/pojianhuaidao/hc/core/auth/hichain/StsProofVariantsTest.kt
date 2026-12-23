/*
 * 0.3.62：STS 证明签名口径变体的单元测试。
 *
 * 这里只钉死「轮换不会跑飞」「变体 0 与历史口径各自是最初那套拼法」这两件容易被后续改动弄坏的事，
 * 至于哪一套是手机真正接受的，只能靠实机日志判定，不在测试里断言。
 */
package com.pojianhuaidao.hc.core.auth.hichain

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StsProofVariantsTest {

    private val selfEpk = ByteArray(32) { 1 }
    private val peerEpk = ByteArray(32) { 2 }
    private val selfId = "4142434445464748494a4b4c4d4e4f505152535455565758595a5b5c5d5e5f60".toByteArray(Charsets.US_ASCII)
    private val peerId = "6162636465666768696a6b6c6d6e6f707172737475767778797a7b7c7d7e7f80".toByteArray(Charsets.US_ASCII)

    @Test
    fun nextWrapsAroundAfterCount() {
        var variant = 0
        repeat(StsProofVariants.SWEEP) { variant = StsProofVariants.next(variant) }
        assertEquals(0, variant)
    }

    /**
     * 0.3.67：推进顺序不再连续（peer-first 占 8..11），改按穷举优先级表走。
     *
     * 这里钉的是「一轮刚好把所有套数各走一遍、不重复、最后回到 0」，外加「现场已存的 #3 之后
     * 下一格就是最可能的 #8」——这两条一破，实车穷举就会漏套或原地打转。
     */
    @Test
    fun nextFollowsSweepOrder() {
        val seen = mutableListOf<Int>()
        var variant = 0
        repeat(StsProofVariants.SWEEP) {
            seen += variant
            variant = StsProofVariants.next(variant)
        }
        assertEquals(0, variant)
        assertEquals(StsProofVariants.SWEEP, seen.toSet().size)
        assertEquals(listOf(0, 1, 2, 3, 8), seen.take(5))
    }

    /** 不在表里的变体号不许让推进跑飞：回到第一格。 */
    @Test
    fun nextFallsBackToFirstForUnknownVariant() {
        assertEquals(0, StsProofVariants.next(10))
    }

    @Test
    fun describeCarriesVariantNumber() {
        for (variant in 0 until StsProofVariants.COUNT) {
            assertTrue(StsProofVariants.describe(variant).startsWith("#$variant("))
        }
    }

    @Test
    fun variantZeroIsRawAsciiSelfFirst() {
        assertTrue(StsProofVariants.isRaw(0))
        assertFalse(StsProofVariants.isBinaryId(0))
        assertTrue(StsProofVariants.isSelfFirst(0))
    }

    @Test
    fun historyVariantIsSha256AsciiSelfFirst() {
        val history = StsProofVariants.HISTORY
        assertFalse(StsProofVariants.isRaw(history))
        assertFalse(StsProofVariants.isBinaryId(history))
        assertTrue(StsProofVariants.isSelfFirst(history))
    }

    @Test
    fun variantZeroProofKeepsOfficialOrder() {
        val proof = StsProofVariants.buildProof(selfEpk, selfId, peerEpk, peerId, variant = 0)
        assertArrayEquals(selfEpk + selfId + peerEpk + peerId, proof)
    }

    @Test
    fun pairedOrderPutsBothPublicKeysFirst() {
        val proof = StsProofVariants.buildProof(selfEpk, selfId, peerEpk, peerId, variant = 2)
        assertArrayEquals(selfEpk + peerEpk + selfId + peerId, proof)
    }

    @Test
    fun binaryIdVariantShrinksIdFieldTo32Bytes() {
        val binary = StsProofVariants.encodeId(selfId, variant = 3)
        assertEquals(32, binary.size)
        assertArrayEquals(selfId, StsProofVariants.encodeId(selfId, variant = 0))
    }

    /** 0.3.67：peer-first 把手机（对端）放前面，与官方函数在服务端的拼法一致。 */
    @Test
    fun peerFirstPutsPeerBeforeSelf() {
        val proof = StsProofVariants.buildProof(selfEpk, selfId, peerEpk, peerId, variant = 8)
        assertArrayEquals(peerEpk + peerId + selfEpk + selfId, proof)
        assertTrue(StsProofVariants.isPeerFirst(8))
        assertTrue(StsProofVariants.describe(8).contains("peer-first"))
    }

    /** peer-first + 二进制 id：四段都是 32 字节。 */
    @Test
    fun peerFirstBinaryIdProofHasExpectedLength() {
        val proof = StsProofVariants.buildProof(selfEpk, selfId, peerEpk, peerId, variant = 9)
        assertEquals(32 + 32 + 32 + 32, proof.size)
    }

    @Test
    fun binaryIdProofHasExpectedLength() {
        val proof = StsProofVariants.buildProof(
            selfEphemeralPublic = selfEpk,
            selfId = StsProofVariants.encodeId(selfId, variant = 3),
            peerEphemeralPublic = peerEpk,
            peerId = StsProofVariants.encodeId(peerId, variant = 3),
            variant = 3,
        )
        assertEquals(32 + 32 + 32 + 32, proof.size)
    }
}
