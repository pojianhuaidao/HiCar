package com.pojianhuaidao.hc.trust

import com.pojianhuaidao.hc.core.auth.LocalIdentity
import com.pojianhuaidao.hc.core.auth.ServiceId
import com.pojianhuaidao.hc.core.auth.TrustedPeer
import com.pojianhuaidao.hc.core.common.identity.AuthServiceIdentity
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 落盘的信任库：读写、原子替换、损坏处理。身份、密钥都是合成值。 */
class FileTrustStoreTest {
    private val root: File = Files.createTempDirectory("hicar-app-trust").toFile()
    private val dir = File(root, "trust")
    private val service = ServiceId.of(AuthServiceIdentity("org.example.auth", "EXAMPLE"))
    private val carId = "0123456789ABCDEF".toByteArray(Charsets.US_ASCII)
    private val phoneA = "FEDCBA9876543210".toByteArray(Charsets.US_ASCII)
    private val phoneB = "AAAABBBBCCCCDDDD".toByteArray(Charsets.US_ASCII)

    @AfterTest
    fun cleanUp() {
        root.walkTopDown().forEach { it.setWritable(true) }
        root.walkBottomUp().forEach { it.delete() }
    }

    /** 目录真的写不进去（以 root 身份运行时只读权限不起作用）。 */
    private fun cannotWrite(directory: File): Boolean = try {
        val probe = File(directory, "probe")
        val created = probe.createNewFile()
        if (created) probe.delete()
        !created
    } catch (e: IOException) {
        true
    }

    /**
     * 这台机器的临时目录能不能真的删掉文件。有的环境（例如装了实时扫描的 Windows）[File.delete] 返回 true、
     * 但目录项还在，目录整洁类的断言就无从谈起；行为类断言不做让步。
     */
    private val deletesWork: Boolean by lazy {
        val probe = File(root, "delete-probe")
        probe.writeBytes(byteArrayOf(1))
        probe.delete()
        !probe.exists()
    }

    /** 没有残留临时文件（文件删不掉的环境跳过）。 */
    private fun assertNoStrayFiles(files: List<String>, what: String) {
        if (deletesWork) assertEquals(listOf(FileTrustStore.FILE_NAME), files, what)
    }

    private fun identity() = LocalIdentity(service, carId, ByteArray(32) { it.toByte() })
    private fun peer(id: ByteArray, seed: Int = 0xA0) = TrustedPeer(service, id, ByteArray(32) { (seed + it).toByte() })
    private fun names(): List<String> = dir.list()!!.sorted()

    @Test
    fun missingDirectoryAndFileMeanAnEmptyStore() {
        val store = FileTrustStore.open(dir)
        assertTrue(dir.isDirectory)
        assertEquals(0, store.peerCount)
        assertNull(store.findPeer(service, phoneA))
        assertNull(store.findLocalIdentity(service, carId))
        assertEquals(emptyList(), names(), "只读不写，不建文件")
    }

    @Test
    fun pairingIsPersistedAndSurvivesReopen() {
        FileTrustStore.open(dir).commitPairing(identity(), peer(phoneA))
        assertNoStrayFiles(names(), "临时文件已改名，没有残留")

        val reopened = FileTrustStore.open(dir)
        assertEquals(1, reopened.peerCount)
        assertContentEquals(peer(phoneA).publicKey, assertNotNull(reopened.findPeer(service, phoneA)).publicKey)
        assertContentEquals(identity().privateKey, assertNotNull(reopened.findLocalIdentity(service, carId)).privateKey)
    }

    @Test
    fun laterPairingsReplaceTheWholeFile() {
        val store = FileTrustStore.open(dir)
        store.commitPairing(identity(), peer(phoneA))
        store.commitPairing(identity(), peer(phoneB))
        // 同一台手机重新配对：旧记录被新公钥覆盖。
        store.commitPairing(identity(), peer(phoneA, seed = 0x10))
        assertNoStrayFiles(names(), "临时文件已改名，没有残留")

        val reopened = FileTrustStore.open(dir)
        assertEquals(2, reopened.peerCount)
        assertContentEquals(peer(phoneA, seed = 0x10).publicKey, assertNotNull(reopened.findPeer(service, phoneA)).publicKey)
        assertNotNull(reopened.findPeer(service, phoneB))
    }

    @Test
    fun leftoverTempFileFromAnInterruptedWriteIsIgnoredAndRemoved() {
        FileTrustStore.open(dir).commitPairing(identity(), peer(phoneA))
        // 上次写到一半（改名之前）断电：临时文件是残缺的，原文件没动过。
        File(dir, ".${FileTrustStore.FILE_NAME}.tmp").writeBytes(byteArrayOf(1, 2, 3))

        val reopened = FileTrustStore.open(dir)
        assertEquals(1, reopened.peerCount, "残缺的临时文件不影响读到原文件")
        assertNoStrayFiles(names(), "临时文件被清掉")
    }

    @Test
    fun failedWriteLeavesMemoryAndFileUnchanged() {
        val store = FileTrustStore.open(dir)
        store.commitPairing(identity(), peer(phoneA))
        val before = File(dir, FileTrustStore.FILE_NAME).readBytes()

        // 目标位置被一个非空目录占着，改名一定失败（同样适用于以 root 身份运行的测试）。
        val occupied = File(root, "occupied")
        val target = File(occupied, FileTrustStore.FILE_NAME)
        assertTrue(File(target, "keep").mkdirs())
        assertFailsWith<IOException> { FileTrustStore.writeAtomically(target, byteArrayOf(9)) }
        assertNoStrayFiles(occupied.list()!!.toList(), "失败时临时文件已删掉")

        // 写不进去（目录只读）：配对按失败处理，内存和文件都保持原样。
        if (dir.setWritable(false) && cannotWrite(dir)) {
            assertFailsWith<IOException> { store.commitPairing(identity(), peer(phoneB)) }
            assertNull(store.findPeer(service, phoneB))
            assertEquals(1, store.peerCount)
            assertContentEquals(before, File(dir, FileTrustStore.FILE_NAME).readBytes())
        }
        dir.setWritable(true)
    }

    @Test
    fun corruptFileIsAnErrorNotAnEmptyStore() {
        dir.mkdirs()
        File(dir, FileTrustStore.FILE_NAME).writeBytes(byteArrayOf(1, 2, 3))
        val e = assertFailsWith<TrustStoreCorruptException> { FileTrustStore.open(dir) }
        assertTrue(e.message!!.contains("无法解析"), e.message)
        assertTrue(File(dir, FileTrustStore.FILE_NAME).exists(), "不擅自删掉")
    }

    @Test
    fun unknownVersionIsAnError() {
        dir.mkdirs()
        // 魔数对、版本是以后的版本 2。
        File(dir, FileTrustStore.FILE_NAME).writeBytes(byteArrayOf('O'.code.toByte(), 'H'.code.toByte(), 'T'.code.toByte(), 'S'.code.toByte(), 0, 2, 0, 0, 0, 0))
        val e = assertFailsWith<TrustStoreCorruptException> { FileTrustStore.open(dir) }
        assertTrue(e.message!!.contains("版本"), e.message)
    }

    @Test
    fun userConfirmedResetSetsTheBadFileAside() {
        dir.mkdirs()
        val bad = byteArrayOf(1, 2, 3)
        File(dir, FileTrustStore.FILE_NAME).writeBytes(bad)

        val kept = assertNotNull(FileTrustStore.setAside(dir, wallClockMillis = 1_000))
        assertFalse(File(dir, FileTrustStore.FILE_NAME).exists())
        assertContentEquals(bad, kept.readBytes(), "坏文件原样留存，排查用")
        assertEquals(0, FileTrustStore.open(dir).peerCount)

        // 同一时刻再留存一次也不覆盖之前留下的。
        File(dir, FileTrustStore.FILE_NAME).writeBytes(byteArrayOf(4))
        val second = assertNotNull(FileTrustStore.setAside(dir, wallClockMillis = 1_000))
        assertFalse(second == kept)
        assertContentEquals(bad, kept.readBytes())
        assertNull(FileTrustStore.setAside(dir, wallClockMillis = 2_000), "没有文件时什么都不做")
    }

    @Test
    fun aPathThatIsNotAFileIsAnIoError() {
        assertTrue(File(dir, FileTrustStore.FILE_NAME).mkdirs())
        val e = assertFailsWith<IOException> { FileTrustStore.open(dir) }
        assertFalse(e is TrustStoreCorruptException)
    }

    /**
     * 0.3.25：可信免码台数要按 verifiedAt 过滤，和认证门禁同一套标准。
     *
     * 0.3.24 只过滤「待重配」，于是同一份库里同时说「可信免码 1 台」和「verifiedAt 为空，按未配对处理」。
     */
    @Test
    fun verifiedCountOnlyCountsFirstFrameConfirmedPeers() {
        val store = FileTrustStore.open(dir)
        store.commitPairing(identity(), peer(phoneA))
        assertEquals(1, store.peerCount)
        assertEquals(0, store.verifiedPeerCount, "只有配对记录、没有首帧确认，过不了免码门禁")
        assertEquals(1, store.trustedPeerCount, "界面台数沿用老口径，不因升级瞬间清零")

        store.markPairingWritten(service, phoneA, 1_000L)
        assertEquals(0, store.verifiedPeerCount, "写库不等于真机确认")

        store.markPairingVerified(service, phoneA, 2_000L)
        assertEquals(1, store.verifiedPeerCount, "首帧确认后才算过得了门禁")

        // 换一份重新打开也认这个口径（确认时刻是落盘的）。
        assertEquals(1, FileTrustStore.open(dir).verifiedPeerCount)

        store.markReconnectPending(service, phoneA)
        assertEquals(0, store.verifiedPeerCount, "标了待重配就不可用")
    }
}
