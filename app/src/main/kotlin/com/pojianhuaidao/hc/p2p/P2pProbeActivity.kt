package com.pojianhuaidao.hc.p2p

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.pojianhuaidao.hc.platform.wifi.DirectGroup
import com.pojianhuaidao.hc.platform.wifi.DirectGroupEvents
import com.pojianhuaidao.hc.platform.wifi.WifiDirectGroupOwner
import java.io.File

/**
 * WiFi 直连（P2P GO）探测界面。
 *
 * 只做一件事：让车机自己用系统接口建一个直连组，把过程与结果打出来，验证完就拆。
 * 不碰连接编排、不改车机热点路径，纯粹回答「这台车机能不能建 P2P GO、能建在哪个频率」。
 *
 * 触发：`adb shell am start -n com.pojianhuaidao.hc/com.pojianhuaidao.hc.p2p.P2pProbeActivity`
 * 日志：`adb logcat -s P2pProbe`
 * 落盘：`adb pull /sdcard/Android/data/com.pojianhuaidao.hc/files/p2p-probe.log`
 *
 * 验证完可以整份删掉（本文件 + AndroidManifest 里的 activity 声明），不留常驻组件。
 */
class P2pProbeActivity : Activity(), DirectGroupEvents {

    private lateinit var output: TextView
    private var owner: WifiDirectGroupOwner? = null
    private var built: DirectGroup? = null
    private val lines = ArrayList<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildLayout())
        say("包名 $packageName，系统 Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）")
        if (intent.getBooleanExtra(EXTRA_AUTO, true)) ensurePermissionThenCreate()
    }

    override fun onDestroy() {
        drop(quiet = true)
        super.onDestroy()
    }

    // —— 界面 ——

    private fun buildLayout(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            setBackgroundColor(Color.BLACK)
        }
        root.addView(
            TextView(this).apply {
                text = "WiFi 直连建组探测（调试）"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                typeface = Typeface.DEFAULT_BOLD
            },
        )
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(button("建组") { ensurePermissionThenCreate() })
        buttons.addView(button("拆组") { drop() })
        buttons.addView(button("清屏") {
            lines.clear()
            render()
        })
        root.addView(buttons)
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        output = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.MONOSPACE
        }
        scroll.addView(output)
        root.addView(scroll)
        return root
    }

    private fun button(text: String, onClick: () -> Unit): Button = Button(this).apply {
        this.text = text
        setOnClickListener { onClick() }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    // —— 建组 ——

    private fun ensurePermissionThenCreate() {
        val missing = when {
            // 安卓 13 起建直连组要「附近的 WiFi 设备」。
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                checkPermission(Manifest.permission.NEARBY_WIFI_DEVICES)
            // 安卓 12 及以下要精确位置。
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ->
                checkPermission(Manifest.permission.ACCESS_FINE_LOCATION)
            else -> false
        }
        if (missing) {
            requestPermissions(
                arrayOf(
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        Manifest.permission.NEARBY_WIFI_DEVICES
                    } else {
                        Manifest.permission.ACCESS_FINE_LOCATION
                    },
                ),
                REQUEST_PERMISSION,
            )
            return
        }
        create()
    }

    private fun checkPermission(name: String): Boolean =
        checkSelfPermission(name) != PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_PERMISSION) return
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            create()
        } else {
            say("没给权限（${permissions.firstOrNull() ?: "?"}），建不了组")
        }
    }

    private fun create() {
        drop(quiet = true)
        built = null
        say("—— 开始建组 ——")
        val handle = WifiDirectGroupOwner(applicationContext, this) { message ->
            say(message)
            Log.i(TAG, message)
        }
        owner = handle
        handle.start()
    }

    private fun drop(quiet: Boolean = false) {
        val handle = owner ?: return
        owner = null
        built = null
        if (!quiet) say("—— 拆组 ——")
        handle.stop()
    }

    // —— 建组事件（都在工作线程上回调） ——

    override fun onReady(group: DirectGroup) {
        built = group
        val text = buildString {
            append("建组成功：网卡 ").append(group.interfaceName)
            append("，组主 IP ").append(group.localIp)
            append("，频率 ").append(group.frequencyMhz).append(" MHz（申请 ")
            append(group.requestedMhz?.toString() ?: "由系统定").append("）")
        }
        say(text)
        // 组名与口令只上屏、只进界面，不写日志（沿用「热点名与口令不进日志」的约定）。
        say("组名 ${group.networkName}")
        say("口令 ${group.passphrase}")
        say("组主 MAC ${group.ownerMac}")
        Log.i(TAG, "$text，组名与口令不写日志")
    }

    override fun onFailed(message: String) {
        say("建组失败：$message")
        Log.i(TAG, "建组失败：$message")
    }

    override fun onLost(message: String) {
        built = null
        say("组丢了：$message")
        Log.i(TAG, "组丢了：$message")
    }

    // —— 输出 ——

    private fun say(message: String) {
        val line = "${time()} $message"
        if (Thread.currentThread() !== mainThread) {
            runOnUiThread { append(line) }
        } else {
            append(line)
        }
    }

    private fun append(line: String) {
        lines.add(line)
        if (lines.size > MAX_LINES) lines.removeAt(0)
        render()
        write(line)
    }

    private fun render() {
        if (!::output.isInitialized) return
        output.text = lines.joinToString("\n")
    }

    private fun write(line: String) {
        try {
            val dir = getExternalFilesDir(null) ?: return
            File(dir, LOG_NAME).appendText(line + "\n")
        } catch (e: Exception) {
            Log.i(TAG, "日志落盘失败：${e.javaClass.simpleName}")
        }
    }

    private fun time(): String {
        val now = android.os.SystemClock.elapsedRealtime() / 1000
        return "%02d:%02d".format(now / 60 % 100, now % 60)
    }

    private val mainThread: Thread get() = mainLooper.thread

    companion object {
        private const val TAG = "P2pProbe"
        private const val EXTRA_AUTO = "auto"
        private const val REQUEST_PERMISSION = 0x9b01
        private const val LOG_NAME = "p2p-probe.log"
        private const val MAX_LINES = 500
    }
}
