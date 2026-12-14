package com.pojianhuaidao.hc.core.session

import com.pojianhuaidao.hc.core.auth.AccessoryAuthenticatorFactory
import com.pojianhuaidao.hc.core.auth.HiCarAuthAction
import com.pojianhuaidao.hc.core.auth.HiCarAuthSession
import com.pojianhuaidao.hc.core.auth.KotlinAccessoryAuthenticator
import com.pojianhuaidao.hc.core.dmsdp.DmsdpChannel
import com.pojianhuaidao.hc.core.dmsdp.DmsdpOutput
import com.pojianhuaidao.hc.core.dmsdp.DmsdpSession
import com.pojianhuaidao.hc.core.dmsdp.audio.AudioStreamListener
import com.pojianhuaidao.hc.core.dmsdp.audio.CarAudioFocus
import com.pojianhuaidao.hc.core.dmsdp.audio.MicStreamListener
import com.pojianhuaidao.hc.core.hisight.AccessUnitSink
import com.pojianhuaidao.hc.core.hisight.HiSightInput
import com.pojianhuaidao.hc.core.hisight.HiSightOutput
import com.pojianhuaidao.hc.core.hisight.HiSightReceiver
import com.pojianhuaidao.hc.core.nearby.NearbyAction
import com.pojianhuaidao.hc.core.nearby.NearbyEvent
import com.pojianhuaidao.hc.core.nearby.NearbySession

/*
 * 编排器看到的各层接口。正式实现原样转给各层的会话对象；单元测试换成假的层，
 * 只验证编排器的交接顺序和异常路径，不依赖各层内部的加密细节。
 * auth、dmsdp、hisight 的输出类型可以直接构造，假层原样复用；nearby 的事件只能由它自己构造，
 * 所以这里转成 [NearbyOutput]。
 */

internal interface Layers {
    /** 手机连上控制通道时创建。 */
    fun nearby(): NearbyLayer

    /** 手机连上认证端口时创建。 */
    fun auth(): AuthLayer

    /** 手机连上业务 20 时创建；[phoneIp] 是这条连接的对端地址。 */
    /** [phoneVersion]：认证时手机报的 HiCar 版本（没有为 null），扬声器按手机记的传输方式时一起比对。 */
    fun dmsdp(sessionKey: ByteArray, phoneIp: String, phoneVersion: String?): DmsdpLayer

    /** 手机通告投屏端口时创建；视频帧同步交给 [sink]。 */
    fun hisight(sessionKey: ByteArray, sink: AccessUnitSink): HiSightLayer

    /**
     * 0.3.25：首帧视频解出来时把真机确认时间交给认证层写。
     *
     * 有线与正式层默认没有可转的目标（有线走 [ReceiverSession] 自己的 [AuthLayer]）；
     * 无线则由 [WifiPhaseLayers] 转给蓝牙阶段那次认证的认证层——无线认证发生在蓝牙阶段，
     * WiFi 阶段新建的会话自己没有认证层。
     *
     * 返回本次真正写进去的墙钟毫秒；没有可写目标或已写过时返回 null。
     */
    fun onFirstVideoFrame(): Long? = null
}

internal sealed class NearbyOutput {
    class Send(val bytes: ByteArray) : NearbyOutput()
    class HandshakeCompleted(val encrypted: Boolean) : NearbyOutput()
    object HandshakeTimedOut : NearbyOutput()

    /** 手机请求为某项业务新开 TCP；[handle] 是正式实现里原来的事件，回应时原样交回。 */
    class SocketRequest(val businessId: Int, val channel: Int, val tag: String, val handle: Any?) : NearbyOutput() {
        override fun toString() = "SocketRequest(业务=$businessId, 通道=$channel, 标签=$tag)"
    }

    /** 不影响流程的事件，[text] 可以直接写日志。 */
    class Note(val text: String) : NearbyOutput()
}

internal interface NearbyLayer {
    val nextTickAtMillis: Long?
    fun start(nowMillis: Long): List<NearbyOutput>
    fun feed(data: ByteArray, offset: Int, length: Int): List<NearbyOutput>
    fun onTick(nowMillis: Long): List<NearbyOutput>
    fun accept(request: NearbyOutput.SocketRequest, port: Int): List<NearbyOutput>
    fun reject(request: NearbyOutput.SocketRequest): List<NearbyOutput>
}

internal interface AuthLayer {
    fun feed(data: ByteArray, offset: Int, length: Int): List<HiCarAuthAction>
    fun onConnectionClosed(): List<HiCarAuthAction>

    /** 会话已经跑进数据通道：配对记录在这时候落库（手机不再发 AUTH_ACK，见 HiCarAuthSession.onDataChannelEntered）。 */
    fun onDataChannelEntered(): List<HiCarAuthAction> = emptyList()

    /**
     * 0.3.24：首帧视频真的解出来了，会话层在这里把真机确认时间（verifiedAt）交给认证层写。
     * 返回本次真正写进去的墙钟毫秒；本次会话已经写过、或落库失败时返回 null。
     */
    fun onFirstVideoFrame(): Long? = null
}

internal interface DmsdpLayer {
    val nextTickAtMillis: Long?
    fun feed(channel: DmsdpChannel, data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<DmsdpOutput>
    fun controlListenerReady(port: Int): List<DmsdpOutput>
    fun onConnected(channel: DmsdpChannel, nowMillis: Long): List<DmsdpOutput>
    fun onClosed(channel: DmsdpChannel, nowMillis: Long): List<DmsdpOutput>
    fun onDatagram(data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<DmsdpOutput>
    fun onTick(nowMillis: Long): List<DmsdpOutput>
    fun close(): List<DmsdpOutput>

    /** 音频的数据端口开好了。 */
    fun audioListenersReady(port: Int, nowMillis: Long): List<DmsdpOutput> = emptyList()

    /** 音频端口开不了。 */
    fun audioListenersFailed(reason: String): List<DmsdpOutput> = emptyList()

    /** 麦克风数据端口开好了。 */
    fun micListenerReady(port: Int): List<DmsdpOutput> = emptyList()

    /** 麦克风数据端口开不了。 */
    fun micListenerFailed(reason: String): List<DmsdpOutput> = emptyList()

    /** 送一块车机麦克风的声音。 */
    fun sendMicAudio(data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<DmsdpOutput> = emptyList()

    /** 把车机这边的音频焦点变化告诉手机。 */
    fun sendAudioFocus(change: CarAudioFocus): List<DmsdpOutput> = emptyList()
}

internal interface HiSightLayer {
    fun start(): List<HiSightOutput>
    fun feedControl(data: ByteArray, offset: Int, length: Int, wallClockMillis: Long): List<HiSightOutput>
    fun onControlClosed(): List<HiSightOutput>
    fun onVideoConnected(): List<HiSightOutput>
    fun onRemoteControlConnected(): List<HiSightOutput>
    fun feedVideo(data: ByteArray, offset: Int, length: Int)
    fun onVideoClosed(): List<HiSightOutput>
    fun feedRemoteControl(data: ByteArray, offset: Int, length: Int)
    fun onRemoteControlClosed(): List<HiSightOutput>
    fun sendInput(input: HiSightInput): List<HiSightOutput>
    fun shutdown(): List<HiSightOutput>
}

/** 正式实现：按 [ReceiverConfig] 创建各层的会话对象；音频、麦克风数据会话的出口交给 dmsdp 层。 */
internal class ProductionLayers(
    private val config: ReceiverConfig,
    private val audio: AudioStreamListener = AudioStreamListener.NONE,
    private val mic: MicStreamListener = MicStreamListener.NONE,
) : Layers {
    override fun nearby(): NearbyLayer = NearbyAdapter(
        NearbySession(config.identity.host, config.identity.nearbyKeys, config.bluetoothAddress, config.random),
    )

    override fun auth(): AuthLayer {
        val factory = AccessoryAuthenticatorFactory { KotlinAccessoryAuthenticator(it, config.trustStore, config.random) }
        val info = config.authDeviceInfo()
        val session = HiCarAuthSession(config.authConfig(), factory, config.random, stsRawProof = true) { info }
        return object : AuthLayer {
            override fun feed(data: ByteArray, offset: Int, length: Int) = session.feed(data, offset, length)
            override fun onConnectionClosed() = session.onConnectionClosed()

            // 有线一样不认 AUTH_ACK：业务通道加密就绪时写配对记录（调用点在 ReceiverSession 的 EncryptionEnabled）。
            override fun onDataChannelEntered() = session.onDataChannelEntered()

            // 0.3.24：真机确认时间只认首帧视频（见 HiCarAuthSession.onFirstVideoFrame）。
            override fun onFirstVideoFrame() = session.onFirstVideoFrame()
        }
    }

    override fun dmsdp(sessionKey: ByteArray, phoneIp: String, phoneVersion: String?): DmsdpLayer {
        val session = DmsdpSession(config.dmsdpConfig(phoneIp, phoneVersion), sessionKey, config.random, audio, mic)
        return object : DmsdpLayer {
            override val nextTickAtMillis: Long? get() = session.nextTickAtMillis
            override fun feed(channel: DmsdpChannel, data: ByteArray, offset: Int, length: Int, nowMillis: Long) =
                session.feed(channel, data, offset, length, nowMillis)
            override fun controlListenerReady(port: Int) = session.controlListenerReady(port)
            override fun onConnected(channel: DmsdpChannel, nowMillis: Long) = session.onConnected(channel, nowMillis)
            override fun onClosed(channel: DmsdpChannel, nowMillis: Long) = session.onClosed(channel, nowMillis)
            override fun onDatagram(data: ByteArray, offset: Int, length: Int, nowMillis: Long) =
                session.onDatagram(data, offset, length, nowMillis)
            override fun onTick(nowMillis: Long) = session.onTick(nowMillis)
            override fun close() = session.close()
            override fun audioListenersReady(port: Int, nowMillis: Long) = session.audioListenersReady(port, nowMillis)
            override fun audioListenersFailed(reason: String) = session.audioListenersFailed(reason)
            override fun micListenerReady(port: Int) = session.micListenerReady(port)
            override fun micListenerFailed(reason: String) = session.micListenerFailed(reason)
            override fun sendMicAudio(data: ByteArray, offset: Int, length: Int, nowMillis: Long) =
                session.sendMicAudio(data, offset, length, nowMillis)
            override fun sendAudioFocus(change: CarAudioFocus) = session.sendAudioFocus(change)
        }
    }

    override fun hisight(sessionKey: ByteArray, sink: AccessUnitSink): HiSightLayer {
        val receiver = HiSightReceiver(sessionKey, config.hisightConfig(), config.random, sink, config.timeZone)
        return object : HiSightLayer {
            override fun start() = receiver.start()
            override fun feedControl(data: ByteArray, offset: Int, length: Int, wallClockMillis: Long) =
                receiver.feedControl(data, offset, length, wallClockMillis)
            override fun onControlClosed() = receiver.onControlClosed()
            override fun onVideoConnected() = receiver.onVideoConnected()
            override fun onRemoteControlConnected() = receiver.onRemoteControlConnected()
            override fun feedVideo(data: ByteArray, offset: Int, length: Int) = receiver.feedVideo(data, offset, length)
            override fun onVideoClosed() = receiver.onVideoClosed()
            override fun feedRemoteControl(data: ByteArray, offset: Int, length: Int) =
                receiver.feedRemoteControl(data, offset, length)
            override fun onRemoteControlClosed() = receiver.onRemoteControlClosed()
            override fun sendInput(input: HiSightInput) = receiver.sendInput(input)
            override fun shutdown() = receiver.shutdown()
        }
    }
}

/** 把 nearby 层的动作和事件转成 [NearbyOutput]。 */
internal class NearbyAdapter(private val session: NearbySession) : NearbyLayer {
    override val nextTickAtMillis: Long? get() = session.nextTickAtMillis

    override fun start(nowMillis: Long) = convert(session.start(nowMillis))

    override fun feed(data: ByteArray, offset: Int, length: Int) = convert(session.feed(data, offset, length))

    override fun onTick(nowMillis: Long) = convert(session.onTick(nowMillis))

    override fun accept(request: NearbyOutput.SocketRequest, port: Int) =
        convert(session.acceptSocket(request.handle as NearbyEvent.SocketRequested, port))

    override fun reject(request: NearbyOutput.SocketRequest) =
        convert(session.rejectSocket(request.handle as NearbyEvent.SocketRequested))

    private fun convert(actions: List<NearbyAction>): List<NearbyOutput> = actions.map { action ->
        when (action) {
            is NearbyAction.Send -> NearbyOutput.Send(action.frame)
            is NearbyEvent.HandshakeCompleted -> NearbyOutput.HandshakeCompleted(action.encrypted)
            NearbyEvent.HandshakeTimedOut -> NearbyOutput.HandshakeTimedOut
            is NearbyEvent.SocketRequested ->
                NearbyOutput.SocketRequest(action.businessId, action.channel, action.tag, action)
            // 其余事件（对端蓝牙地址、自动拒绝、未处理条目、丢弃的数据）的 toString 都不含设备标识。
            is NearbyEvent -> NearbyOutput.Note(action.toString())
        }
    }
}
