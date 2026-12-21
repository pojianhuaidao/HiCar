package com.pojianhuaidao.hc.platform.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.os.SystemClock
import android.util.Log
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
        // 0.3.67：车机的蓝牙服务会不定期重启（日志里的 onBluetoothServiceDown → 0.4 秒后 onBluetoothServiceUp）。
        // 服务一停，卡在 accept 的线程立刻抛 IOException，以前这里直接报「蓝牙已关闭，不再等连接」，
        // 上层就把整趟连接判死、停广播，服务回来也不再有监听——现场表现就是「以前能连，现在连都连不上」。
        // 现在改成：蓝牙短暂关掉就地等它回来，回来重开监听接着收连接，只有真等不到才报失败。
        var lastChannel = NO_CHANNEL
        var restarts = 0
        while (true) {
            if (isListenerClosed()) return
            if (!awaitBluetoothBack()) return
            val opened = try {
                adapter.listenUsingInsecureRfcommWithServiceRecord(serviceName, uuid)
            } catch (e: IOException) {
                return failListen("开监听失败：${describe(e)}")
            } catch (e: SecurityException) {
                return failListen("没有蓝牙权限（安卓 12 起要「附近的设备」权限）：${describe(e)}")
            } catch (e: RuntimeException) {
                return failListen("开监听失败：${describe(e)}")
            }
            val keep = synchronized(lock) {
                if (!listenerClosed) server = opened
                !listenerClosed
            }
            if (!keep) return closeQuietly(opened)
            val channel = RfcommChannel.read(opened)
            // 重开监听时通道号可能变（服务重启后系统重新分配），变了要重新报给上层，手机才知道连哪个子通道。
            if (!isListenerClosed() && channel != lastChannel) {
                lastChannel = channel
                events.onListening(channel)
            }

            val client = try {
                opened.accept()
            } catch (e: IOException) {
                if (!isListenerClosed()) {
                    // 车机一关蓝牙（日志里的 onBluetoothServiceDown），卡在 accept 的线程会立刻抛。
                    // 0.3.50 前这里一律报「等连接时出错」，上层就显示成「蓝牙控制通道失败」——是误报。
                    when {
                        isBluetoothOff() -> {
                            // 蓝牙服务重启：撤掉这次的监听等它回来，回来重新开一轮，不结束这趟连接。
                            closeQuietly(opened)
                            synchronized(lock) { if (server === opened) server = null }
                            if (restarts >= MAX_BLUETOOTH_RESTARTS) {
                                return failListen("蓝牙反复关闭，不再等连接")
                            }
                            restarts++
                            Log.w(TAG, "蓝牙关掉了，等它回来再看监听（第 $restarts 次）")
                            continue
                        }
                        isPeerClosedError(e.message) -> events.onClosed()
                        else -> events.onListenFailed("等连接时出错：${describe(e)}")
                    }
                }
                return
            }
            val accepted = synchronized(lock) {
                if (!connectionClosed) socket = client
                !connectionClosed
            }
            if (!accepted) {
                closeQuietly(client)
                continue
            }
            val address = try {
                client.remoteDevice?.address
            } catch (e: RuntimeException) {
                null
            } ?: ""
            daemon("$threadName-write") { writeLoop(client) }
            if (!isConnectionClosed()) events.onAccepted(address)
            // 一条连接就够（这个端点只服务一条通道），读完就地收尾，不再回头等新连接。
            readLoop(client)
            return
        }
    }

    /** 蓝牙是不是被关了（适配器没开、或系统把蓝牙服务停了）。读不到状态时按没关处理。 */
    @SuppressLint("MissingPermission")
    private fun isBluetoothOff(): Boolean = try {
        adapter.state != BluetoothAdapter.STATE_ON
    } catch (e: RuntimeException) {
        false
    }

    /**
     * 蓝牙关着就等它回来（车机蓝牙服务重启通常几百毫秒就回来了）。回来返回 true；等到 [BLUETOOTH_BACK_WAIT_MS]
     * 还没回来、或监听被关掉时返回 false 并报失败。
     *
     * 0.3.67：以前蓝牙一关就报「蓝牙已关闭，不再等连接」，整趟连接当场作废，服务 0.4 秒后回来也接不上了。
     */
    @SuppressLint("MissingPermission")
    private fun awaitBluetoothBack(): Boolean {
        if (!isBluetoothOff()) return true
        val start = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - start < BLUETOOTH_BACK_WAIT_MS) {
            if (isListenerClosed()) return false
            if (!isBluetoothOff()) {
                Log.w(TAG, "蓝牙回来了（等了 ${SystemClock.elapsedRealtime() - start} ms），重新开监听")
                return true
            }
            sleepQuietly(BLUETOOTH_POLL_MS)
        }
        if (isListenerClosed()) return false
        failListen("蓝牙关闭超过 ${BLUETOOTH_BACK_WAIT_MS / 1000} 秒，不再等连接")
        return false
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
        const val TAG = "HiCar-Rfcomm"

        /** 关闭标记。 */
        val CLOSE = Any()

        /** 还没读到通道号。 */
        const val NO_CHANNEL = -1

        /** 蓝牙关着时最多等它回来这么久（车机蓝牙服务重启一般几百毫秒）。 */
        const val BLUETOOTH_BACK_WAIT_MS = 30_000L

        /** 等蓝牙回来时多久查一次状态。 */
        const val BLUETOOTH_POLL_MS = 200L

        /** 蓝牙反复关了又回来，最多重开这么多轮监听（再多说明是蓝牙真坏了，别无限转）。 */
        const val MAX_BLUETOOTH_RESTARTS = 5

        /** 关连接时等排着的写发完的上限。 */
        const val FLUSH_LIMIT_MS = 1_500L

        /** 刚写完就关时多等这么久。 */
        const val LINGER_MS = 200L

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
