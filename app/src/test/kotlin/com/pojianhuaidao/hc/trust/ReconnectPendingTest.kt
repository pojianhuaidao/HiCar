package com.pojianhuaidao.hc.trust

import com.pojianhuaidao.hc.core.auth.LocalIdentity
import com.pojianhuaidao.hc.core.auth.ServiceId
import com.pojianhuaidao.hc.core.auth.TrustedPeer
import com.pojianhuaidao.hc.core.common.identity.AuthServiceIdentity
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 「待重配」标记要跟着信任库一起落盘：只放内存的话，下次开机又把这台手机当已信任去免码回连，
 * 手机端照样回 `Peer(17)`。重启后必须还记得，并且「已连接台数」不再把它算进去。
 */
class ReconnectPendingTest {
    private val root: File = Files.createTempDirectory("hicar-app-pending").toFile()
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

    private fun identity() = LocalIdentity(service, carId, ByteArray(32) { it.toByte() })

    private fun peer(id: ByteArray) = TrustedPeer(service, id, ByteArray(32) { (0x50 + it).toByte() })

    private fun pairedStore(): FileTrustStore = FileTrustStore.open(dir).apply {
        commitPairing(identity(), peer(phoneA))
        commitPairing(identity(), peer(phoneB))
    }

    @Test
    fun pendingMarkSurvivesRestart() {
        val store = pairedStore()
        assertEquals(2, store.trustedPeerCount, "两台都还不可疑时都算已配对")

        store.markReconnectPending(service, phoneA)
        assertEquals(1, store.trustedPeerCount, "待重配的不算进「已配对台数」")
        assertTrue(store.isReconnectPending(service, phoneA))
        assertEquals(2, store.peerCount, "记录不删，设置里还要看得见、能删")

        val reopened = FileTrustStore.open(dir)
        assertTrue(reopened.isReconnectPending(service, phoneA), "重启后还记得")
        assertFalse(reopened.isReconnectPending(service, phoneB))
        assertEquals(1, reopened.trustedPeerCount)
        assertEquals(2, reopened.peerCount)

        val devices = reopened.devices().associateBy { it.authId }
        assertTrue(devices.getValue(hex(phoneA)).reconnectPending)
        assertFalse(devices.getValue(hex(phoneB)).reconnectPending)
    }

    @Test
    fun authSuccessAloneKeepsTheMark() {
        val store = pairedStore()
        store.markReconnectPending(service, phoneA)
        store.noteConnected(service, phoneA)
        assertTrue(
            store.isReconnectPending(service, phoneA),
            "只跑完认证不算数：后面 P2P、投屏还可能失败，标记得留着，别让提示闪一下就没了",
        )
        store.clearReconnectPending(service, phoneA)
        assertFalse(store.isReconnectPending(service, phoneA), "会话真进了数据通道（或重配成功）才清标记")
        assertEquals(2, FileTrustStore.open(dir).trustedPeerCount)
    }

    @Test
    fun deletingTheDeviceAlsoDropsTheMark() {
        val store = pairedStore()
        store.markReconnectPending(service, phoneA)
        assertTrue(store.forgetDevice(hex(phoneA)))
        val reopened = FileTrustStore.open(dir)
        assertEquals(1, reopened.peerCount)
        assertEquals(1, reopened.trustedPeerCount)
        assertFalse(reopened.isReconnectPending(service, phoneA), "删掉的设备不该留标记")
    }

    @Test
    fun brokenPendingFileFallsBackToNothingPending() {
        pairedStore().markReconnectPending(service, phoneA)
        File(dir, FileTrustStore.PENDING_NAME).writeText(
            "  \nnot-hex\n" + hex(phoneA).uppercase() + "\n",
            Charsets.UTF_8,
        )
        val reopened = FileTrustStore.open(dir)
        assertTrue(reopened.isReconnectPending(service, phoneA), "大小写不同的合法十六进制仍认")
        assertEquals(1, reopened.trustedPeerCount, "乱行被跳过，不影响信任库可用")
        assertEquals(2, reopened.peerCount)
    }

    @Test
    fun missingPendingFileMeansAllTrusted() {
        pairedStore()
        val reopened = FileTrustStore.open(dir)
        assertEquals(2, reopened.trustedPeerCount)
        assertEquals(2, reopened.devices().size)
        assertTrue(reopened.devices().none { it.reconnectPending })
    }

    private fun hex(id: ByteArray): String =
        id.joinToString(separator = "") { "%02X".format(it) }.lowercase()
}
