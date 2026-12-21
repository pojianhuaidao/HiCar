package com.pojianhuaidao.hc.diagnostics

import android.Manifest
import android.annotation.TargetApi
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
// 0.3.36：热点逐路读取写进应用日志（诊断文件），不能用 android.util.Log，否则导出的文件里没有这些行。
import com.pojianhuaidao.hc.platform.log.Log
import com.pojianhuaidao.hc.BuildConfig
import com.pojianhuaidao.hc.IdentityLoader
import com.pojianhuaidao.hc.audio.MicPermission
import com.pojianhuaidao.hc.connection.CarName
import com.pojianhuaidao.hc.connection.DeviceInfo
import com.pojianhuaidao.hc.connection.DisplayArea
import com.pojianhuaidao.hc.connection.DisplayPlan
import com.pojianhuaidao.hc.connection.ResolutionChoice
import com.pojianhuaidao.hc.connection.VideoClarity
import com.pojianhuaidao.hc.core.auth.AuthDiagnostics
import com.pojianhuaidao.hc.core.auth.LocalAuthId
import com.pojianhuaidao.hc.core.auth.ServiceId
import com.pojianhuaidao.hc.core.common.identity.DeviceId
import com.pojianhuaidao.hc.connection.UsbAutoConnect
import com.pojianhuaidao.hc.identity.BuildStamp
import com.pojianhuaidao.hc.location.CarLocationFeed
import com.pojianhuaidao.hc.platform.wifi.HotspotProbe
import com.pojianhuaidao.hc.platform.wifi.LocalHotspotRules
import com.pojianhuaidao.hc.platform.wifi.SoftApConfigReader
import com.pojianhuaidao.hc.settings.AppSettings
import com.pojianhuaidao.hc.settings.AudioPreferences
import com.pojianhuaidao.hc.settings.ClarityPreferences
import com.pojianhuaidao.hc.settings.WirelessPreferences
import com.pojianhuaidao.hc.trust.FileTrustStore
import com.pojianhuaidao.hc.startup.BootStart
import com.pojianhuaidao.hc.wireless.WirelessPermissions
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.pojianhuaidao.hc.platform.bluetooth.BlePayloadPeek

/**
 * 「导出诊断日志」：开头一段摘要（版本、系统、车机型号、关键设置、缺的权限，不含地址和密钥），接着上次崩溃的记录和
 * [LogRecorder] 记下的运行日志，存成一个文本文件，车主报告问题时附上。
 *
 * 存到哪：安卓 10 起经系统的媒体库存进公共的「下载/HiCar」（不要权限，文件管理里能看到）；
 * 更早的系统写公共下载目录要存储权限，所以存进本应用的外部目录（`Android/data/…/files/HiCar`），那些系统的文件管理一般也看得到。
 *
 * 阻塞：要读写几 MB 文件，别在界面线程上调。
 */
internal object DiagnosticsExport {
    sealed class Result {
        /** 存好了；[location] 是给车主看的位置。 */
        class Saved(val location: String) : Result()

        class Failed(val reason: String) : Result()
    }

    fun export(context: Context): Result {
        val app = context.applicationContext ?: context
        LogRecorder.flush()
        val now = Date()
        val name = DiagnosticsReport.fileName(SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now))
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) saveToDownloads(app, name, now) else saveToAppFolder(app, name, now)
        } catch (e: IOException) {
            Result.Failed(describe(e))
        } catch (e: RuntimeException) {
            Result.Failed(describe(e))
        }
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private fun saveToDownloads(app: Context, name: String, now: Date): Result {
        val resolver = app.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/${DiagnosticsReport.FOLDER}")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: return Result.Failed("系统不让在「下载」里建文件")
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("打不开要写的文件")
            out.use { writeReport(app, it, now) }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: IOException) {
            resolver.delete(uri, null, null)
            throw e
        }
        return Result.Saved("下载/${DiagnosticsReport.FOLDER}/$name")
    }

    private fun saveToAppFolder(app: Context, name: String, now: Date): Result {
        val base = app.getExternalFilesDir(null) ?: return Result.Failed("读不到存储（可能没挂载）")
        val dir = File(base, DiagnosticsReport.FOLDER)
        if (!dir.isDirectory && !dir.mkdirs()) return Result.Failed("建不了文件夹 ${dir.absolutePath}")
        val file = File(dir, name)
        FileOutputStream(file).use { writeReport(app, it, now) }
        return Result.Saved(file.absolutePath)
    }

    private fun writeReport(app: Context, out: OutputStream, now: Date) {
        val writer = out.bufferedWriter(Charsets.UTF_8)
        // 现场快照要跑一次车机本机的 ADB（几秒），先取：摘要里要报它到底取到没取到。
        val snapshot = HotspotSnapshot.collect(app)
        writer.write(DiagnosticsReport.header(facts(app, now, snapshot.summary)))
        writer.write(DiagnosticsReport.section("车机 GPS（本机采集，0.3.31 起默认开启）"))
        writer.write(CarLocationFeed.snapshot(app))
        writer.write("\n")
        writer.write(DiagnosticsReport.section("网络现场快照（车机本机 ADB，shell 身份；只读，不启停热点、不改设置）"))
        for (line in snapshot.lines) {
            writer.write(DiagnosticsReport.redact(line))
            writer.write("\n")
        }
        // 0.3.39：认证层那份内存副本单独成段。写进文件的那份受「两份 × 2MB」轮转限制，免码回连 17
        // 的现场只有几行，一旦被后续日志挤掉就白跑一次实车；这里直接从内存取，导出必带。
        val authLines = AuthDiagnostics.recentLines()
        writer.write(
            DiagnosticsReport.section(
                if (authLines.isEmpty()) {
                    "认证诊断（本次运行还没有认证记录）"
                } else {
                    "认证诊断（最近 ${authLines.size} 行，按发生顺序；含 0x8080 错误通知原文与 STS 全量参数）"
                },
            ),
        )
        for (line in authLines) {
            writer.write(DiagnosticsReport.redact(line))
            writer.write("\n")
        }
        // 0.3.66：近场服务自检单独成段。自检写在设置页里跑一次就有，导出时不用重跑（重跑要几秒且会再试绑一次）。
        NearbyServiceProbe.lastReport(app)?.let { probe ->
            writer.write(DiagnosticsReport.section("近场服务自检（最近一次在设置里跑的结果）"))
            writer.write(probe)
            if (!probe.endsWith("\n")) writer.write("\n")
        }
        LogRecorder.crashFile()?.let {
            writer.write(DiagnosticsReport.section("上次崩溃的记录"))
            copy(it, writer)
        }
        val logs = LogRecorder.logFiles()
        writer.write(DiagnosticsReport.section(if (logs.isEmpty()) "运行日志（没有记录：可能这台车机不让本应用读日志）" else "运行日志（旧的在前）"))
        for (file in logs) copy(file, writer)
        writer.flush()
    }

    /** 逐行抄进导出文件，抄的时候遮掉完整地址（[DiagnosticsReport.redact]）。 */
    private fun copy(file: File, writer: Writer) {
        file.bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (line in lines) {
                writer.write(DiagnosticsReport.redact(line))
                writer.write("\n")
            }
        }
    }

    private fun facts(app: Context, now: Date, snapshot: String): List<Pair<String, String>> {
        val sdk = Build.VERSION.SDK_INT
        val wireless = WirelessPreferences(app)
        val metrics = app.resources.displayMetrics
        val missing = WirelessPermissions.missing(sdk) { app.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        return listOf(
            "导出时间" to SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(now),
            "HiCar" to "${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}，${BuildConfig.BUILD_TYPE}）",
            "系统" to "Android ${Build.VERSION.RELEASE}（API $sdk）",
            "车机" to "${Build.MANUFACTURER} / ${Build.BRAND} / ${Build.MODEL}（${Build.DEVICE}，${Build.HARDWARE}）",
            // 0.3.22：单列 Build.MODEL。同一厂商的多个车型共用一个 brand 串，排查「这是哪台车」只看上面那行不好分辨。
            "车机型号" to Build.MODEL,
            // 0.3.22：手机在蓝牙列表里看到的名字就是它，补配对广播（0x180F，带设备名）带的也是它。
            "车机蓝牙名称" to adapterNameFact(app),
            // 0.3.28：手机端记这台车用的名字（HiCar 服务声明与服务状态里的 deviceName），与上面蓝牙名是两回事。
            "手机端显示的车机名" to deviceNameFact(app),
            // 0.3.40：车机名三路候选（出厂名属性 / 身份资产 / 适配器名），名字对不上时看这行定位是哪一路在给名。
            "车机名候选" to carNameCandidatesFact(app),
            "BLUETOOTH_CONNECT 权限" to permissionFact(app, Manifest.permission.BLUETOOTH_CONNECT),
            "BLUETOOTH_ADVERTISE 权限" to permissionFact(app, Manifest.permission.BLUETOOTH_ADVERTISE),
            "固件" to Build.DISPLAY,
            "屏幕" to "${metrics.widthPixels}x${metrics.heightPixels}，${metrics.densityDpi} dpi",
            "界面大小" to "${AppSettings(app).uiScalePercent}%",
            // 0.3.44：向手机声明的码率与画布，并排给出固件口径（原厂默认 5、上限 10 Mbps）。回连差异要先排除编码参数不同。
            "投屏参数（码率取证）" to streamFact(app),
            "连接参数" to identityFact(app),
            // 0.3.23：车型标识 / 子型号 / BLE 广播载荷与两条通道的发现标识，用来自证通道一致
            "车型与广播载荷" to identityChannelFact(app),
            "发现标识" to discoveryIdFact(app),
            "这一份安装包" to BuildStamp.of(app),
            "系统读得到车机蓝牙地址" to yesNo(DeviceInfo.systemBluetoothAddress() != null),
            "只用数据线连接" to yesNo(wireless.wiredOnly),
            "无线方式" to if (wireless.usesWifiDirect) {
                // 组名写进头部：车主要能拿它对上手机里看到的组名，也对上日志里「组名核对」那一行。
                "WiFi 直连组（车机建组做组主，试验路；车机 WiFi 关着就建不了组），" +
                    "固定组名「${wireless.directGroupName}」，${wireless.directGroupPassphrase.length} 位口令"
            } else {
                "车机自带热点（车机没开就自动打开）"
            },
            "车机热点配置" to hotspotFact(app),
            "网络现场快照" to snapshot,
            "自建热点（备选路线）" to HotspotProbe.planBFact(app),
            "自动连接手机" to yesNo(wireless.connectOnBluetooth),
            "用无线连成功过的手机" to "${wireless.knownPhones.size} 台",
            "插线时不再弹窗" to yesNo(UsbAutoConnect.isEnabled(app)),
            "开机自动打开" to yesNo(BootStart.isEnabled(app)),
            "悬浮窗权限" to yesNo(BootStart.canDrawOverlays(app)),
            "无线缺的权限" to if (missing.isEmpty()) "无" else missing.joinToString("、") { it.substringAfterLast('.') },
            "麦克风（上行）" to micFact(app),
            // 0.3.22：0x8080 / errorCode=17 的直接对照数据（对端 id 前 16 位、写库时刻、真机确认时刻、是否待重配）。
            "配对记录（0x8080 排查）" to pairingFact(app),
            // 0.3.26：本机认证身份的现值和期望值（authId 后 8 位 = 公钥指纹），用于判断「手机按 authId 拿错公钥」。
            "认证身份（免码回连排查）" to authIdentityFact(app),
            // 0.3.31：车机 GPS 采集状态与最近一次定位，判断这台车机的 GPS 能不能用、精度多少。
            "车机 GPS" to CarLocationFeed.factLine(app),
        )
    }

    /**
     * 0.3.22：车机蓝牙名称的实际值。手机在蓝牙列表里看到的、补配对广播里带的就是它。
     * 三种读不到的情况分开写清楚：没给 `BLUETOOTH_CONNECT`（安卓 12 起读名要权限）、蓝牙关着、本机没蓝牙。
     */
    private fun adapterNameFact(app: Context): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            return "读不到（没给 BLUETOOTH_CONNECT）"
        }
        val manager = app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = manager?.adapter ?: return "读不到（本机没有蓝牙）"
        if (!adapter.isEnabled) return "读不到（蓝牙关着）"
        return try {
            val name = adapter.name
            if (name.isNullOrEmpty()) "空（系统没给名字，蓝牙栈会用默认名）" else name
        } catch (e: SecurityException) {
            "读不到（SecurityException）"
        }
    }

    /**
     * 0.3.28：手机端记这台车用的名字——`host.deviceName`，也就是 HiCar 服务声明、设备信息里给手机的名字。
     * 蓝牙适配器名（上面那行）是系统给的，身份里的名字是这份连接参数给的，两者本来就不同，
     * 以前日志里完全看不到这一项，手机显示「Car」还是「Huawei Hicar」都只能靠猜。
     *
     * 0.3.29：认证握手应答里 `CAR_BRAND` 以前回 `host.brand`（值是 `car`），手机列表按它显示成「Car」，
     * 与这里的 deviceName 不是一回事。现在两处统一取 deviceName，这里把 brand 也一并打出来，
     * 方便对照手机端到底显示哪一个。
     */
    /**
     * 手机端记这台车用的名字：0.3.40 起只由 `CarName` 一处决定——固件出厂名（系统属性）优先，
     * 其次身份资产里的 deviceName，最后才是蓝牙适配器名。
     *
     * 0.3.38 把「适配器名优先」当统一口径，结果手机端的记录名成了方案商型号串（`uis7870sc_2h10_nosec`），
     * 而车主在手机上看到的一直是固件出厂名（`HUAWEI HiCar`），两者对不上。这一版改回出厂名优先。
     * 二维码 `devicename`、握手应答 `CAR_BRAND`、会话里 101 设备信息、102 服务声明仍然是同一个值。
     */
    private fun deviceNameFact(app: Context): String {
        val identity = when (val loaded = IdentityLoader.load(app)) {
            is IdentityLoader.Result.Loaded -> loaded.assets.host.deviceName
            IdentityLoader.Result.Missing -> "（缺 hicar-identity.json）"
            is IdentityLoader.Result.Invalid -> "（身份文件不能用）"
        }
        val identityValue = identity.takeUnless { it.startsWith("（") }
        val chosen = CarName.forPhone(app, runCatching { BluetoothAdapter.getDefaultAdapter() }.getOrNull(), identityValue)
        return when {
            chosen != null ->
                "$chosen（二维码 devicename、CAR_BRAND、101 设备信息、102 服务声明都用它；取法：固件出厂名 > 身份资产 > 蓝牙适配器名）"
            identityValue != null -> "$identityValue（出厂名和蓝牙名都读不到，退回身份资产）"
            else -> "$identity，出厂名和蓝牙名也读不到：手机端会自己编一个名字"
        }
    }

    /** 车机名的三路候选：哪个属性给了出厂名、身份资产叫什么、适配器名是什么。车主对着手机核名时看这行。 */
    private fun carNameCandidatesFact(app: Context): String {
        val identity = when (val loaded = IdentityLoader.load(app)) {
            is IdentityLoader.Result.Loaded -> loaded.assets.host.deviceName
            IdentityLoader.Result.Missing -> null
            is IdentityLoader.Result.Invalid -> null
        }
        val adapter = runCatching { BluetoothAdapter.getDefaultAdapter() }.getOrNull()
        return CarName.candidates(app, adapter, identity).joinToString("；") { "${it.first}=${it.second}" }
    }

    /** 安卓 12 起蓝牙扫描/广播要单独授权；`BLUETOOTH_SCAN` 在 12 以下同样用不到，这里按版本直接写「不需要」。 */
    private fun permissionFact(app: Context, permission: String): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return "不需要（安卓 12 以下）"
        return yesNo(app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED)
    }

    /**
     * 0.3.22：信任库里每条配对记录的时间戳与待重配状态，只含对端 id 前 16 位，不含公钥。
     * 读不出来（文件坏了、正被别人改）就说读不到，不影响整份导出。
     *
     * 0.3.24：拆成「写库时间 / 原真机确认时间 / 当前是否有效 / 是否待重配」四项。0.3.23 的实机日志里
     * 同一行先写「真机确认无」、后又在后面报出 `真机确认时间=…`，就是因为「当前有效的确认」和「历史上的确认」
     * 混在一个字段里。现在有效确认只看 verifiedAt，被作废的历史确认单独列在「原真机确认」里。
     */
    private fun pairingFact(app: Context): String {
        val store = runCatching {
            FileTrustStore.open(File(app.noBackupFilesDir, TRUST_DIR))
        }.getOrElse { return "读不到（${it.javaClass.simpleName}）" }
        val facts = runCatching { store.pairingFacts() }.getOrElse { return "读不到（${it.javaClass.simpleName}）" }
        if (facts.isEmpty()) return "0 台（本机没有这台手机的配对记录）"
        return facts.joinToString("；") { fact ->
            val written = fact.writtenAt?.let { clock(it) } ?: "无"
            val verified = fact.verifiedAt
            val voided = fact.voidedVerifiedAt
            // 原真机确认时间：本次有效值优先；已被作废的（待重配/重新写库搬走的）标注作废，不再静默丢掉。
            val originalVerified = when {
                verified != null -> clock(verified)
                voided != null -> "${clock(voided)}（已作废）"
                else -> "无"
            }
            val valid = if (verified != null) "是" else "否"
            val pending = if (fact.reconnectPending) "是" else "否"
            "${fact.peerId.take(16)}：写库 $written，原真机确认 $originalVerified，当前有效 $valid，待重配 $pending"
        }
    }

    /**
     * 0.3.26：本机认证身份（authId）与长期身份公钥指纹。
     *
     * 免码回连被手机回 `0x8080 / errorCode=17` 时，两种可能的死因必须能一眼分开：
     * ①手机按 authId 拿的是旧公钥（0.3.25 及以前的错位）——那这里报出来的 authId 后 8 位会与其公钥指纹对不上；
     * ②报文本身算错——那这里一切自洽，问题在别处。
     * 所以这行同时给「库里现存的每个本机身份」和「按当前蓝牙地址应得的 authId 前缀 + 该身份指纹」。
     * 只输出 authId 与指纹（公钥摘要），不输出私钥、不含公钥原文。
     */
    private fun authIdentityFact(app: Context): String {
        val loaded = IdentityLoader.load(app)
        if (loaded !is IdentityLoader.Result.Loaded) {
            return identityFact(app)
        }
        val store = runCatching { FileTrustStore.open(File(app.noBackupFilesDir, TRUST_DIR)) }
            .getOrElse { return "读不到信任库（${it.javaClass.simpleName}）" }
        val serviceId = ServiceId.of(loaded.assets.authService)
        val identities = runCatching { store.localIdentities(serviceId) }
            .getOrElse { return "读不到本机身份（${it.javaClass.simpleName}）" }
        val prefix = DeviceInfo.systemBluetoothAddress()
            ?.let { address -> runCatching { DeviceId.hex(loaded.assets.host, address) }.getOrNull() }
            ?.take(LocalAuthId.DEVICE_PREFIX_LENGTH)
        if (prefix == null) {
            return "读不到车机蓝牙地址，算不出 authId 前缀；库里本机身份 ${identities.size} 个"
        }
        if (identities.isEmpty()) {
            return "前缀 $prefix；库里没有本机身份——下次连手机会新生密钥，authId 后 8 位随公钥变化，手机必然要重配一次"
        }
        val detail = identities.joinToString("；") { identity ->
            val authId = String(identity.authId, Charsets.US_ASCII)
            val fingerprint = LocalAuthId.fingerprint(identity.publicKey)
            // 0.3.27：authId 只要「后缀就是这把公钥的指纹」就算合规——设备前缀是随蓝牙地址走的，
            // 这里算出的前缀和落盘时用的前缀不同，不代表身份有问题（反而说明地址取址路径又变了）。
            val bound = LocalAuthId.matches(identity.authId, prefix, identity.publicKey)
            val anchored = LocalAuthId.isAnchored(identity.authId, identity.publicKey)
            val verdict = when {
                bound -> yesNo(true)
                anchored -> "是（已锚定；本行按当前地址算的前缀 $prefix 与落盘时不同，不会再改号）"
                else -> yesNo(false)
            }
            "$authId（公钥指纹 $fingerprint，符合新规则 $verdict）"
        }
        return "前缀 $prefix；库里本机身份 ${identities.size} 个：$detail"
    }

    /** 时间戳按导出文件的本地时间写法，方便和日志行、手机端日志直接对时。 */
    private fun clock(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(millis))

    /**
     * 上行麦克风：开关、录音权限、这次会不会声明 `mic1`。
     * 对方说「声音小、有呼呼风声、时大时小」时先看这一行：不声明 `mic1` 就是手机自己在采，
     * 车里远场加上手机侧自动增益，听感必然是又小又飘。
     */
    private fun micFact(app: Context): String {
        val prefs = AudioPreferences(app)
        val granted = MicPermission.granted(app)
        val declared = prefs.micEnabled && granted
        val profile = when {
            !declared -> "—"
            prefs.micDeclareProfile -> "PCM_16K_MONO（挂 2102）"
            else -> "按手机默认（不挂 2102）"
        }
        return "开关 ${if (prefs.micEnabled) "开" else "关"}，录音权限 ${if (granted) "有" else "没有"}，" +
            "声明 mic1 ${if (declared) "会" else "不会"}，能力 $profile"
    }

    /**
     * 0.3.44：向手机声明了什么——清晰度档位、声明码率、上报画布，并在后面并排给出车机固件的口径
     * （`/system/etc/hicar.properties`：DefaultBitrate=5000000、MaxBitrate=10000000、MinBitrate=500000）。
     *
     * 以前诊断里看不到本机声明的码率，「同一台手机连原厂和连本机的编码参数是否一致」这条线只能靠猜。
     * 车型编号不在这里改，报的是实际用的值（见「车型与广播载荷」那行的十六进制）。
     */
    private fun streamFact(app: Context): String {
        val settings = AppSettings(app)
        val clarity = ClarityPreferences(app).clarity
        val canvas = try {
            val plan = DisplayPlan.resolve(
                DisplayArea.screenFor(app, settings.fullScreen),
                ResolutionChoice.Auto,
                settings.fps,
                settings.uiScalePercent,
            )
            "${plan.width}x${plan.height}@${plan.fps}，dpi ${plan.dpi}，全屏${if (settings.fullScreen) "开" else "关"}"
        } catch (e: IllegalArgumentException) {
            "算不出来（${e.message}）"
        }
        return "清晰度 ${clarity.key}，声明码率 ${VideoClarity.describe(clarity.bitrate)}；" +
            "本机允许范围 ${VideoClarity.MIN_BITRATE}～${VideoClarity.MAX_BITRATE} bit/s；" +
            "上报画布 $canvas；" +
            "车机固件口径 DefaultBitrate=5000000 / MaxBitrate=10000000 / MinBitrate=500000"
    }

    /**
     * 连接参数有没有打进来：只报结论和字节数，不报内容。
     * 「缺」说明这份安装包里没有 assets/hicar-identity.json；「不能用」后面跟的原因不含密钥。
     */
    private fun identityFact(app: Context): String = when (val loaded = IdentityLoader.load(app)) {
        is IdentityLoader.Result.Loaded -> "已带"
        IdentityLoader.Result.Missing -> "缺（这份安装包里没有 assets/hicar-identity.json）"
        is IdentityLoader.Result.Invalid -> "不能用（${loaded.reason}）"
    }

    /** 0.3.23：本机车型编号、子型号与当前 BLE 广播载荷十六进制，并对载荷做一次回读校验 */
    private fun identityChannelFact(app: Context): String = when (val loaded = IdentityLoader.load(app)) {
        is IdentityLoader.Result.Loaded -> {
            val host = loaded.assets.host
            "modelId=${host.modelId}（${hexBytes(host.modelIdBytes)}）；" +
                "subModelId=${host.subModelId}（${hexBytes(host.subModelIdByte)}）；" +
                "BLE 广播载荷=${BlePayloadPeek.payloadHex(host)}；${BlePayloadPeek.readBackModelIds(host)}"
        }
        IdentityLoader.Result.Missing -> "缺 assets/hicar-identity.json"
        is IdentityLoader.Result.Invalid -> "不能用（${loaded.reason}）"
    }

    /** 0.3.23：BLE 与经典两条通道各自对外声明的发现标识 */
    private fun discoveryIdFact(app: Context): String = when (val loaded = IdentityLoader.load(app)) {
        is IdentityLoader.Result.Loaded -> {
            val host = loaded.assets.host
            "BLE 通道（广播载荷 tag 0x03/0x04）：${BlePayloadPeek.readBackModelIds(host)}；" +
                "经典通道（carInfo tag 0x01/0x02）：${BlePayloadPeek.classicDiscoveryIds(host)}"
        }
        IdentityLoader.Result.Missing -> "缺 assets/hicar-identity.json"
        is IdentityLoader.Result.Invalid -> "不能用（${loaded.reason}）"
    }

    private fun hexBytes(bytes: ByteArray): String =
        bytes.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

    /**
     * 车机热点配置从哪来的（不含名称与密码明文，只给名称指纹）。
     *
     * 这里也把逐路读取经过写进日志：导出诊断时才会重新读一次热点，那时热点往往已经关了，
     * 车载阅读器缓存里那份早过期，光看头部一句「读不到」判断不了是哪一层被拒。
     */
    private fun hotspotFact(app: Context): String {
        // 导出诊断是车主亲手点的动作（跑在 HiCar-DiagExport 线程上）：允许车机弹一次「允许调试吗」，
        // 点过允许这枚钥匙就留在车机里，诊断里能直接看到「授权后读到的热点」，也省得每轮都靠电脑 adb 抄。
        val reading = SoftApConfigReader.read(
            app,
            log = { Log.i(TAG, "热点读取：$it") },
            allowBlockingShell = true,
            askShellApproval = true,
        )
        if (reading == null || reading.networkName.isEmpty() || !reading.confident) {
            return "读不到：属性、热点配置文件、系统设置条目、系统热点接口都没有给出名称" +
                "（每一路被拒的原因见日志里以「热点读取」开头的行），" +
                "车主要去设置页手填车机设置里显示的热点名和密码（连过原厂 HiCar 后每次都不一样）"
        }
        val trust = "从车机系统里读到的"
        val passphrase = if (reading.passphrase.isEmpty()) "口令空（按开放热点报）" else "口令指纹 ${HotspotProbe.digest(reading.passphrase)}"
        // 加密方式：只开 WPA3 时手机按 WPA2 连永远关联不上，这一条能直接判死因，别只写「频段 + 有没有口令」。
        val security = LocalHotspotRules.securityOf(reading.securityType)
        val channel = if (reading.channel > 0) "配置第 ${reading.channel} 信道" else "配置信道没读到"
        return "${reading.source.label}，${reading.band?.label ?: "频段未知"}，$channel，" +
            "加密 ${security.label}，名称${HotspotProbe.nameFact(reading.networkName)}，$passphrase，$trust"
    }

    private fun yesNo(value: Boolean) = if (value) "是" else "否"

    /** 热点读取经过写进日志用的 tag，和前台的读取器保持一致。 */
    private const val TAG = "HiCar-Diagnostics"

    /** 和 [com.pojianhuaidao.hc.wireless.WirelessController] 里用的信任库目录同名（那边是 private，取不到）。 */
    private const val TRUST_DIR = "trust"

    private fun describe(e: Throwable): String = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
}
