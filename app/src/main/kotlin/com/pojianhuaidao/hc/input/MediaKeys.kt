package com.pojianhuaidao.hc.input

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import com.pojianhuaidao.hc.core.hisight.HiSightInput
import com.pojianhuaidao.hc.core.session.SessionAction
import com.pojianhuaidao.hc.core.session.SessionOutput
import com.pojianhuaidao.hc.platform.log.Log
import com.pojianhuaidao.hc.platform.media.MediaKeyForwarder
import com.pojianhuaidao.hc.platform.media.MediaKeySession

/**
 * 车机的方向盘、媒体键转给手机（全进程唯一；有线和无线同时只有一个连接）。日志标签 `HiCar-Keys`。
 *
 * 三个入口共用一个 [MediaKeyForwarder]（配对按下抬起、去掉重复）：
 * - **前台窗口**：主界面先把按键交给 [onWindowKey]，是媒体键、又有能发键的连接就吃掉并转给手机；
 * - **媒体按钮会话**（[MediaKeySession]）：补本应用不在前台（例如回到车机桌面）的情况。只要「按键已就绪」就常驻，
 *   连接结束才关掉——方向盘切歌本来就该在车机上任何界面都好使，不再要求本应用替手机拿着媒体焦点；
 * - **语音键**：短按叫小艺（转发一次语音助手键），长按留给原车语音（不插一手），见 [onVoiceKey]。
 *
 * 连接这边：手机选回了按键、接受了 PLAY 后调 [ready]；协商结果经 [negotiated] 带进来；收尾时调 [gone]，之后所有
 * 按键原样交还车机。公开方法任意线程可调，状态都在主线程上改；[onWindowKey] 只在主线程上调。
 */
object MediaKeys {
    private const val TAG = "HiCar-Keys"

    /** 按住超过这个时长算长按（原厂一般也是这个量级）。 */
    private const val VOICE_LONG_PRESS_MS = 600L

    /** 语音键：这台车机可能报成语音助手键，也可能是耳机钩键。 */
    private val VOICE_KEY_CODES = setOf(KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.KEYCODE_HEADSETHOOK)

    /** 一次连接：[label] 用于日志，[send] 把一个按键投到协议线程上发出（不阻塞，主线程上调用）。 */
    class Target(val label: String, val send: (HiSightInput.Key) -> Unit) {
        internal var keysReady = false
        internal var mediaFocus = false
        internal var retired = false

        /** 手机选了源设备类型 7，按键包能带任意安卓键码（语音键靠它）。 */
        internal var androidKeyCodes = false
    }

    private val main = Handler(Looper.getMainLooper())

    // 以下只在主线程上访问。
    private val forwarder = MediaKeyForwarder()
    private var appContext: Context? = null
    private var target: Target? = null
    private var session: MediaKeySession? = null

    /** 语音键按下的时刻（eventTime），0 表示没在按。 */
    private var voiceDownAt = 0L

    /** 这次连接可以发键了（手机选回了按键事件、接受了 PLAY）。 */
    fun ready(context: Context, target: Target) {
        val app = context.applicationContext ?: context
        main.post {
            if (target.retired) return@post
            appContext = app
            this.target?.takeIf { it !== target }?.let {
                Log.w(TAG, "上一个连接（${it.label}）没报结束，按已结束处理")
                forwarder.ready = false
            }
            this.target = target
            target.keysReady = true
            forwarder.ready = true
            Log.i(TAG, "按键已就绪（${target.label}）：方向盘、媒体键转给手机；替手机拿着媒体焦点：${yesNo(target.mediaFocus)}")
            updateSession("按键就绪")
        }
    }

    /** 连接收尾：不再转键，关掉媒体按钮会话。可重复调用。 */
    fun gone(target: Target) {
        main.post {
            target.retired = true
            target.keysReady = false
            target.mediaFocus = false
            if (this.target !== target) return@post
            this.target = null
            forwarder.ready = false
            voiceDownAt = 0L
            Log.i(TAG, "按键停用（${target.label}）：连接结束，媒体键交还车机")
            updateSession("连接结束")
        }
    }

    /** 我们是不是在替手机拿着媒体焦点（音频焦点控制报来的变化）。 */
    fun mediaFocus(target: Target, held: Boolean) {
        main.post {
            if (target.retired || target.mediaFocus == held) return@post
            target.mediaFocus = held
            if (this.target !== target) return@post
            Log.i(TAG, "替手机拿着媒体焦点：${yesNo(held)}（${target.label}）")
            updateSession(if (held) "拿到媒体焦点" else "媒体焦点放掉了")
        }
    }

    /** 投屏参数协商完了（任意线程）：记一行这次能不能转键，并记下手机给没给任意键码。 */
    fun negotiated(target: Target, declared: Boolean, keyInput: Boolean, androidKeyCodes: Boolean) {
        main.post {
            if (target.retired) return@post
            target.androidKeyCodes = keyInput && androidKeyCodes
        }
        when {
            !declared -> Log.i(TAG, "（${target.label}）设置里关了方向盘切歌，这次没声明按键")
            keyInput -> Log.i(
                TAG,
                "（${target.label}）手机选回了按键事件，手机接受 PLAY 后开始转键" +
                    if (androidKeyCodes) "（源设备类型 7：语音键也能发）" else "（手机没选源设备类型 7：只能发基础键）",
            )
            else -> Log.w(TAG, "（${target.label}）手机没选回按键事件或没给回控端口：这次方向盘切歌不可用，投屏照常")
        }
    }

    /**
     * 协议线程上把一个按键交给会话（[send] 是会话的 sendInput），写一行发出了多少字节。不合法或顺序不对只记日志、
     * 不影响连接。不走触摸那条路：那边按触摸是否就绪放行，出错还会清掉触摸状态。
     */
    fun sendNow(label: String, key: HiSightInput.Key, send: (HiSightInput) -> List<SessionOutput>): List<SessionOutput> {
        val what = "${if (key.action == HiSightInput.Key.Action.DOWN) "按下" else "抬起"} ${MediaKeyForwarder.label(key.keyCode)}"
        return try {
            val outputs = send(key)
            val bytes = outputs.sumOf { (it as? SessionAction.Write)?.bytes?.size ?: 0 }
            if (bytes > 0) {
                Log.i(TAG, "（$label）回控连接写出按键包：$what，$bytes 字节")
            } else {
                Log.w(TAG, "（$label）$what 没发出：回控连接还没就绪或会话已结束")
            }
            outputs
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "（$label）$what 没发出：${e.message}")
            emptyList()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "（$label）$what 没发出：${e.message}")
            emptyList()
        }
    }

    /**
     * 主界面收到的按键（主线程，在交给界面之前）。返回 true 表示吃掉了（转给了手机，或是已转过的按键的后续），
     * 调用方不要再往下派；返回 false 照常处理。
     */
    fun onWindowKey(event: KeyEvent): Boolean {
        if (event.keyCode in VOICE_KEY_CODES) return onVoiceKey(event)
        if (event.keyCode !in MediaKeyForwarder.KEY_CODES) return false
        return handle(event, MediaKeyForwarder.Source.WINDOW)
    }

    /**
     * 语音键：短按叫小艺，长按留给原车语音。
     *
     * 按下不动它（返回 false），因为原厂的长按动作一般在系统层或车机自己的应用里，抢了就再也起不来；只在抬起时按
     * 按住时长分流：短按吃掉并给手机发一次语音助手键（叫小艺），到了长按时长就当你是在叫原车语音，抬起也交还。
     * 没连接、按键还没就绪、或者手机没选源设备类型 7（发不了语音助手键）时一律放行，断开后方向盘照旧纯操控车机。
     */
    private fun onVoiceKey(event: KeyEvent): Boolean {
        val current = target ?: return false
        if (!current.keysReady) return false
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount > 0) return false
                voiceDownAt = event.eventTime
                Log.i(TAG, "收到语音键按下（${current.label}）：先放行，抬起时短按给小艺、长按留给原车")
                return false
            }
            KeyEvent.ACTION_UP -> {
                val downAt = voiceDownAt
                voiceDownAt = 0L
                if (downAt == 0L) return false
                val held = event.eventTime - downAt
                if (held >= VOICE_LONG_PRESS_MS) {
                    Log.i(TAG, "语音键按住 ${held}ms，算长按：交还系统给原车语音，不转发")
                    return false
                }
                if (!current.androidKeyCodes) {
                    Log.w(TAG, "语音键短按没转发（按了 ${held}ms）：手机没选源设备类型 7，发不了语音助手键")
                    return false
                }
                sendVoiceKey(current, held)
                return true
            }
            else -> return false
        }
    }

    /** 给手机发一次「语音助手」按下+抬起，剩下的交给手机上的小艺。 */
    private fun sendVoiceKey(current: Target, held: Long) {
        val code = KeyEvent.KEYCODE_VOICE_ASSIST
        Log.i(TAG, "语音键短按（${held}ms）：给手机发 ${MediaKeyForwarder.label(code)}（${current.label}）")
        current.send(HiSightInput.Key(HiSightInput.Key.Action.DOWN, code, 0L))
        current.send(HiSightInput.Key(HiSightInput.Key.Action.UP, code, 0L))
    }

    // ---------------- 主线程 ----------------

    private fun handle(event: KeyEvent, source: MediaKeyForwarder.Source): Boolean {
        val down = when (event.action) {
            KeyEvent.ACTION_DOWN -> true
            KeyEvent.ACTION_UP -> false
            else -> return false
        }
        val result = forwarder.onKey(event.keyCode, down, event.repeatCount, event.eventTime)
        if (event.repeatCount == 0) {
            Log.i(
                TAG,
                "收到 ${MediaKeyForwarder.label(event.keyCode)} ${if (down) "按下" else "抬起"}，来自${source.label}：" +
                    "${result.note}${if (result.handled) "" else "（不吃掉）"}",
            )
        }
        deliver(result)
        return result.handled
    }

    private fun deliver(result: MediaKeyForwarder.Result) {
        if (result.keys.isEmpty()) return
        val current = target ?: return
        for (key in result.keys) {
            Log.i(
                TAG,
                "发给手机（${current.label}）：${if (key.action == HiSightInput.Key.Action.DOWN) "按下" else "抬起"} " +
                    MediaKeyForwarder.label(key.keyCode),
            )
            current.send(key)
        }
    }

    /** 媒体按钮会话在「按键就绪」期间常驻，连接结束才关。 */
    private fun updateSession(why: String) {
        val current = target
        // 只要有能发键的连接就常驻：方向盘切歌不该因为本应用不在前台、或没替手机拿着媒体焦点就失效。
        val want = current != null && current.keysReady
        val open = session
        if (want && open == null) {
            val context = appContext ?: return
            session = try {
                MediaKeySession(context, SESSION_TAG, SessionListener)
            } catch (e: RuntimeException) {
                Log.w(TAG, "建媒体按钮会话失败（${e.javaClass.simpleName}：${e.message}），只能在投屏页前台时转键")
                null
            }
            if (session != null) Log.i(TAG, "建媒体按钮会话（$why）：不在前台时按方向盘也转给手机")
        } else if (!want && open != null) {
            open.close()
            session = null
            Log.i(TAG, "关媒体按钮会话（$why）：不在前台时方向盘键交还车机")
        }
    }

    private object SessionListener : MediaKeySession.Listener {
        override fun onMediaKey(event: KeyEvent): Boolean = handle(event, MediaKeyForwarder.Source.SESSION)

        override fun onCommand(command: MediaKeyForwarder.Command) {
            val result = forwarder.onCommand(command)
            Log.i(TAG, "收到播放控制命令 ${MediaKeyForwarder.label(command.keyCode)}，来自媒体会话：${result.note}")
            deliver(result)
        }
    }

    private fun yesNo(value: Boolean) = if (value) "是" else "否"

    private const val SESSION_TAG = "HiCar"
}
