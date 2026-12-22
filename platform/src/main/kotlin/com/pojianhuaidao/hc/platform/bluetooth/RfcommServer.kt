package com.pojianhuaidao.hc.platform.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.os.SystemClock
import java.io.Closeable
import java.io.IOException
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue

/**
 * 经典蓝牙 RFCOMM 服务端：不加密、不要求认证，带服务记录（SDP 里登记 [uuid]；服务名 [serviceName] 随意，手机不看），
 * 只接受一条连接。无线连接的蓝牙控制通道、认证子通道各用一个。
 *
 * 线程：[start] 之后一个线程依次「开监听 → 读通道号（[RfcommChannel]）→ onListening → accept → onAccepted → 读」，
 * 回调都在这个线程上按顺序发生；写在另一个线程上排队按顺序做，[write] 不阻塞。
 *
 * 关闭：关监听只撤掉服务记录、不再接受连接，已接受的连接不受影响；关连接先把排着的写发完（最多等 [FLUSH_LIMIT_MS]），
 * 刚写过就再稍等一下让数据发出去，然后关掉。本机关掉的监听和连接不再回调。
 *
 * 安卓 12 起开监听要先拿到「附近的设备」权限（BLUETOOTH_CONNECT），没有时报 onListenFailed。
 */
class RfcommServer(
    private val adapter: BluetoothAdapter,
    private val serviceName: String,
    private val uuid: UUID,
    private val events: RfcommEvents,
    private val threadName: String = "HiCar-Rfcomm",
) : RfcommEndpoint {

    private val lock = Any()
    private var started = false
    private var server: BluetoothServerSocket? = null
    private var socket: BluetoothSocket? = null
    private var listenerClosed = false
    private var connectionClosed = false

    /** 待写的数据（ByteArray）和关闭标记 [CLOSE]，写线程按顺序处理。 */
    private val writes = LinkedBlockingQueue<Any>()

    @Volatile
    private var lastWriteAt = 0L

    override fun start() {
        synchronized(lock) {
            check(!started) { "start 只能调用一次" }
            started = true
        }
        daemon(threadName) { run() }
    }

    override fun write(bytes: ByteArray) {
        if (isConnectionClosed()) return
        writes.add(bytes)
    }

    override fun closeListener() {
        val s = synchronized(lock) {
            if (listenerClosed) return
            listenerClosed = true
            server
        }
        // 关掉就撤掉了服务记录；正卡在 accept 上的线程随之出错退出，不再上报。
        s?.let { closeQuietly(it) }
    }

    override fun closeConnection() {
        val client = synchronized(lock) {
            if (connectionClosed) return
            connectionClosed = true
            socket
        } ?: return // 还没接受连接：之后接受到的直接关掉。
        writes.add(CLOSE)
        // 对端不收、写被卡住时兜底：到时间直接关，卡住的写随之出错。
        daemon("$threadName-close") {
            sleepQuietly(FLUSH_LIMIT_MS)
            closeQuietly(client)
        }
    }

    // ---------------------------------------------------------------- 监听线程

    // 权限由调用方在开始前确认；没有时系统抛 SecurityException，下面按开监听失败上报。
    @SuppressLint("MissingPermission")
    private fun run() {
        var restarts = 0
        while (true) {
            // null：这条监听已经结束（接完读完 / 本机已关 / 开不起来）。否则是等连接时被打断的原因。
            val interrupted = serveOnce() ?: return
            if (isListenerClosed()) return
            if (restarts >= MAX_LISTEN_RESTARTS) {
                failListen("监听反复被打断（$interrupted），不再重开")
                return
            }
            restarts++
            // 一条连接都还没接受过，只能报“监听被打断”，绝不能报 onClosed（那会被上层当成手机关闭了连接）。
            events.onListenInterrupted(interrupted)
            // 蓝牙关着时开不了监听：等它回来再重开。只在重开前等，首次监听不等。
            if (!awaitBluetoothBack()) {
                failListen("蓝牙关了太久没回来，不再等连接")
                return
            }
        }
    }

    /**
     * 开一次监听并等一条连接。返回 null 表示这条监听已经结束；返回原因字符串表示等连接时系统把监听
     * 打断了（蓝牙被关、蓝牙服务重启、对端异常断开），由 [run] 等蓝牙回来后重开。
     */
    @SuppressLint("MissingPermission")
    private fun serveOnce(): String? {
        val opened = try {
            adapter.listenUsingInsecureRfcommWithServiceRecord(serviceName, uuid)
        } catch (e: IOException) {
            failListen("开监听失败：${describe(e)}")
            return null
        } catch (e: SecurityException) {
            failListen("没有蓝牙权限（安卓 12 起要「附近的设备」权限）：${describe(e)}")
            return null
        } catch (e: RuntimeException) {
            failListen("开监听失败：${describe(e)}")
            return null
        }
        val keep = synchronized(lock) {
            if (!listenerClosed) server = opened
            !listenerClosed
        }
        if (!keep) {
            closeQuietly(opened)
            return null
        }
        val channel = RfcommChannel.read(opened)
        if (!isListenerClosed()) events.onListening(channel)

        val client = try {
            opened.accept()
        } catch (e: IOException) {
            forgotServer(opened)
            if (isListenerClosed()) return null
            return "等连接时被系统打断：${describe(e)}"
        } catch (e: SecurityException) {
            forgotServer(opened)
            if (isListenerClosed()) return null
            return "等连接时被系统打断：${describe(e)}"
        } catch (e: RuntimeException) {
            forgotServer(opened)
            if (isListenerClosed()) return null
            return "等连接时被系统打断：${describe(e)}"
        }
        val accepted = synchronized(lock) {
            if (!connectionClosed) socket = client
            !connectionClosed
        }
        if (!accepted) {
            closeQuietly(client)
            return null
        }
        val address = try {
            client.remoteDevice?.address
        } catch (e: RuntimeException) {
            null
        } ?: ""
        daemon("$threadName-write") { writeLoop(client) }
        if (!isConnectionClosed()) events.onAccepted(address)
        readLoop(client)
        return null
    }

    /** accept 抛异常后把那个服务端 socket 收掉，免得 [closeListener] 关到已经没用的旧对象。 */
    private fun forgotServer(opened: BluetoothServerSocket) {
        synchronized(lock) {
            if (server === opened) server = null
        }
        closeQuietly(opened)
    }

    /**
     * 蓝牙关着就等着它回来（最多 [WAIT_BLUETOOTH_MS]）。回来了返回 true；
     * 本机中途关了监听、或等太久没回来返回 false。
     */
    @SuppressLint("MissingPermission")
    private fun awaitBluetoothBack(): Boolean {
        val deadline = SystemClock.elapsedRealtime() + WAIT_BLUETOOTH_MS
        while (isBluetoothOff()) {
            if (isListenerClosed()) return false
            if (SystemClock.elapsedRealtime() >= deadline) return false
            sleepQuietly(POLL_BLUETOOTH_MS)
        }
        return !isListenerClosed()
    }

    private fun isBluetoothOff(): Boolean = try {
        adapter.state != BluetoothAdapter.STATE_ON
    } catch (e: RuntimeException) {
        false
    }

    private fun readLoop(client: BluetoothSocket) {
        val buffer = ByteArray(READ_BUFFER_BYTES)
        try {
            val input = client.inputStream
            while (true) {
                val n = input.read(buffer)
                if (n < 0) {
                    if (!isConnectionClosed()) events.onClosed()
                    return
                }
                if (n > 0 && !isConnectionClosed()) events.onData(buffer.copyOf(n))
            }
        } catch (e: IOException) {
            if (isConnectionClosed()) return
            // 对端关闭时安卓的蓝牙 socket 不返回 -1，而是抛出带「read return: -1」的异常。
            if (isPeerClosedError(e.message)) {
                // 0.3.49：安卓 12 起同一件事的异常文案变成「read failed, socket might closed or timeout, read ret: -1」，
                // 旧判断只认「read return: -1」，于是把对端正常断开报成了蓝牙控制通道故障。
                events.onClosed()
            } else {
                events.onConnectionError(describeReadFailure(e, client))
            }
        }
    }

    // ---------------------------------------------------------------- 写线程

    private fun writeLoop(client: BluetoothSocket) {
        try {
            val output = client.outputStream
            while (true) {
                val item = writes.take()
                if (item === CLOSE) break
                output.write(item as ByteArray)
                output.flush()
                lastWriteAt = SystemClock.elapsedRealtime()
            }
            // 关闭前刚写过：稍等一下，免得最后一帧还在系统缓冲里就随连接一起被丢掉。
            val sinceWrite = SystemClock.elapsedRealtime() - lastWriteAt
            if (lastWriteAt != 0L && sinceWrite < LINGER_MS) sleepQuietly(LINGER_MS - sinceWrite)
        } catch (e: IOException) {
            if (!isConnectionClosed()) events.onConnectionError("写失败：${describe(e)}")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        closeQuietly(client)
    }

    // ---------------------------------------------------------------- 工具

    private fun failListen(message: String) {
        if (!isListenerClosed()) events.onListenFailed(message)
    }

    private fun isListenerClosed() = synchronized(lock) { listenerClosed }

    private fun isConnectionClosed() = synchronized(lock) { connectionClosed }

    private companion object {
        /** 关闭标记。 */
        val CLOSE = Any()

        /** 关连接时等排着的写发完的上限。 */
        const val FLUSH_LIMIT_MS = 1_500L

        /** 刚写完就关时多等这么久。 */
        const val LINGER_MS = 200L

        /** 等连接时监听被打断后最多重开几次。 */
        const val MAX_LISTEN_RESTARTS = 3

        /** 重开监听前等蓝牙回来最多等多久。 */
        const val WAIT_BLUETOOTH_MS = 20_000L

        /** 等蓝牙回来时的轮询间隔。 */
        const val POLL_BLUETOOTH_MS = 300L

        /** RFCOMM 一帧通常不到 1 KB，读缓冲给足。 */
        const val READ_BUFFER_BYTES = 4096

        const val PEER_CLOSED_TEXT = "read return: -1"

        fun daemon(name: String, body: () -> Unit) {
            val t = Thread(body, name)
            t.isDaemon = true
            t.start()
        }

        fun sleepQuietly(millis: Long) {
            try {
                Thread.sleep(millis)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        fun closeQuietly(closeable: Closeable) {
            try {
                closeable.close()
            } catch (e: IOException) {
                // 关闭时的错误没有意义。
            }
        }

        fun describe(e: Throwable): String = e.javaClass.simpleName + (e.message?.let { "：$it" } ?: "")
    }
}
