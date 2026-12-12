package io.github.gcbond.openhc.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.gcbond.openhc.HiCarApp
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.platform.wifi.LocalHotspotRules
import io.github.gcbond.openhc.settings.CarHotspotAutoReader
import io.github.gcbond.openhc.settings.WirelessPreferences
import io.github.gcbond.openhc.settings.WirelessRouteMode
import kotlinx.coroutines.delay

/**
 * 无线连接的两项设置在设置页里分在两组：「连接方式」里是只用数据线连接，「启动」里是自动连接手机。切换立即生效。
 *
 * 这两行分在不同的组里、又互相影响（只用数据线连接开着时提示别的不起作用，自动连接手机开着时「启动」组要列出悬浮窗权限），
 * 所以状态放在这里，由设置页创建一份（[rememberWirelessSettingsState]）传给各行。BLE 广播的调试项随被动等待一起不再显示。
 */
@Stable
internal class WirelessSettingsState(context: Context) {
    private val prefs = WirelessPreferences(context)
    private val controller = (context.applicationContext as? HiCarApp)?.wireless

    var wiredOnly by mutableStateOf(prefs.wiredOnly)
        private set
    var connectOnBluetooth by mutableStateOf(prefs.connectOnBluetooth)
        private set
    var carHotspotName by mutableStateOf(prefs.carHotspotName)
        private set
    var carHotspotPassword by mutableStateOf(prefs.carHotspotPassword)
        private set
    var carHotspotFiveGhz by mutableStateOf(prefs.carHotspotFiveGhz)
        private set
    var carHotspotBssid by mutableStateOf(prefs.carHotspotBssid)
        private set
    var carHotspotChannel by mutableStateOf(prefs.carHotspotChannel)
        private set

    /** 无线方式：自动判定 / 车机自带热点 / WiFi 直连组。 */
    var routeMode by mutableStateOf(prefs.routeMode)
        private set

    /** 直连组固定下来的组名（只做展示，口令不显示）。 */
    val directGroupName: String = prefs.directGroupName

    fun changeWiredOnly(value: Boolean) {
        wiredOnly = value
        prefs.wiredOnly = value
        controller?.onWiredOnlyChanged()
    }

    fun changeRouteMode(value: Int) {
        val mode = when (value) {
            1 -> WirelessRouteMode.HOTSPOT
            2 -> WirelessRouteMode.DIRECT
            else -> WirelessRouteMode.AUTO
        }
        if (routeMode == mode) return
        routeMode = mode
        prefs.routeMode = mode
        controller?.onWirelessModeChanged()
    }

    fun changeCarHotspotName(value: String) {
        carHotspotName = value
        prefs.carHotspotName = value
    }

    fun changeCarHotspotPassword(value: String) {
        carHotspotPassword = value
        prefs.carHotspotPassword = value
    }

    fun changeCarHotspotFiveGhz(value: Boolean) {
        carHotspotFiveGhz = value
        prefs.carHotspotFiveGhz = value
    }

    fun changeCarHotspotBssid(value: String) {
        carHotspotBssid = value
        prefs.carHotspotBssid = value
    }

    fun changeCarHotspotChannel(value: String) {
        carHotspotChannel = value
        prefs.carHotspotChannel = value
    }

    fun changeConnectOnBluetooth(value: Boolean) {
        connectOnBluetooth = value
        prefs.connectOnBluetooth = value
        controller?.onConnectOnBluetoothChanged()
    }

}

@Composable
internal fun rememberWirelessSettingsState(): WirelessSettingsState {
    val context = LocalContext.current
    return remember(context) { WirelessSettingsState(context) }
}

/** 只用数据线连接（默认关）：开着时无线关掉，提示自动连接手机不起作用。 */
@Composable
internal fun WiredOnlySetting(state: WirelessSettingsState) {
    SwitchRow(
        title = stringResource(R.string.settings_wireless_wired_only),
        summary = stringResource(R.string.settings_wireless_wired_only_summary),
        checked = state.wiredOnly,
        description = stringResource(R.string.settings_wireless_wired_only_hint),
        note = if (state.wiredOnly) stringResource(R.string.settings_wireless_wired_only_note) else null,
        onCheckedChange = state::changeWiredOnly,
    )
}

/** 自动连接手机（默认开；存储的键沿用旧名「蓝牙连上自动连接」）。 */
@Composable
internal fun ConnectOnBluetoothSetting(state: WirelessSettingsState) {
    SwitchRow(
        title = stringResource(R.string.settings_wireless_connect_on_bt),
        summary = stringResource(R.string.settings_wireless_connect_on_bt_summary),
        checked = state.connectOnBluetooth,
        description = stringResource(R.string.settings_wireless_connect_on_bt_hint),
        onCheckedChange = state::changeConnectOnBluetooth,
    )
}

/**
 * 无线方式两条路，都是原版 HiCar 走过的：车机自带热点（车机系统里那个热点，手机按普通终端加入）和
 * WiFi 直连组（车机自己建组做组主，把这个组发给手机加入）。
 *
 * 两条路的设置各自挂在选中的卡片下面：车机自带热点显示热点名、密码、BSSID、信道、自动打开、连接前重开、扫描暂停；
 * 直连组只显示固定下来的组名和一段说明。连不上就换另一条，不用重装。
 */
@Composable
internal fun WirelessModeSetting(state: WirelessSettingsState) {
    val mode = state.routeMode
    CardChoiceRow(
        title = stringResource(R.string.settings_wireless_mode),
        summary = stringResource(R.string.settings_wireless_mode_summary),
        options = listOf(
            CardOption(
                stringResource(R.string.settings_wireless_mode_auto),
                stringResource(R.string.settings_wireless_mode_auto_text),
            ),
            CardOption(
                stringResource(R.string.settings_wireless_mode_car),
                stringResource(R.string.settings_wireless_mode_car_text),
            ),
            CardOption(
                stringResource(R.string.settings_wireless_mode_direct_group),
                stringResource(R.string.settings_wireless_mode_direct_group_text),
                stringResource(R.string.settings_wireless_mode_direct_group_tag),
            ),
        ),
        selected = when (mode) {
            WirelessRouteMode.AUTO -> 0
            WirelessRouteMode.HOTSPOT -> 1
            WirelessRouteMode.DIRECT -> 2
        },
        // 这条方式自己的设置放在卡片下面的面板里（见 CardChoiceRow）。
        detail = { index ->
            {
                when (index) {
                    0 -> {
                        DetailNote(stringResource(R.string.settings_wireless_mode_auto_note))
                        CarHotspotFields(state)
                    }
                    2 -> {
                        DetailNote(stringResource(R.string.settings_wireless_mode_direct_group_note))
                        DetailNote(stringResource(R.string.settings_wireless_direct_group_identity, state.directGroupName))
                    }
                    else -> {
                        DetailNote(stringResource(R.string.settings_wireless_mode_car_note))
                        CarHotspotFields(state)
                        CarHotspotAutoSetting()
                        ScanPauseSetting()
                    }
                }
            }
        },
        onSelect = { state.changeRouteMode(it) },
    )
}


/**
 * 车机自带热点的名称、密码（输入即保存，密码显示成圆点；宽屏时并排）和频段。
 *
 * 留空时连接时自动读车机系统里保存的热点名和密码，一般不用填。
 */
@Composable
private fun CarHotspotFields(state: WirelessSettingsState) {
    val context = LocalContext.current
    var detected by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        // 车主自己走进了「车机自带热点」这一段：允许车机弹一次「允许调试吗」把授权给本应用，
        // 点过允许就能自动读出热点名/口令，不用再手填。
        CarHotspotAutoReader.warmUp(context, askApproval = true)
        repeat(20) {
            // 只认真从车机系统里读到的名称：刷机包内置出厂默认值多半已经过时，显示成「已读到」反而误导车主。
            val reading = CarHotspotAutoReader.cached()?.takeIf { it.confident }
            val name = reading?.networkName
            if (!name.isNullOrEmpty()) {
                detected = name
                return@LaunchedEffect
            }
            delay(150)
        }
    }
    // 手填的 BSSID / 信道是保底值：填错了不进连接串（见 LocalHotspotRules.manualBssid / manualChannel），这里先说一声。
    val bssidInvalid = state.carHotspotBssid.isNotBlank() && LocalHotspotRules.manualBssid(state.carHotspotBssid) == null
    val channelInvalid = state.carHotspotChannel.isNotBlank() && LocalHotspotRules.manualChannel(state.carHotspotChannel) == 0
    GroupRow(spacing = 8.dp) {
        val name: @Composable (Modifier) -> Unit = { modifier ->
            OutlinedTextField(
                value = state.carHotspotName,
                onValueChange = { state.changeCarHotspotName(it) },
                label = { Text(stringResource(R.string.settings_car_hotspot_name)) },
                singleLine = true,
                modifier = modifier,
            )
        }
        val password: @Composable (Modifier) -> Unit = { modifier ->
            OutlinedTextField(
                value = state.carHotspotPassword,
                onValueChange = { state.changeCarHotspotPassword(it) },
                label = { Text(stringResource(R.string.settings_car_hotspot_password)) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = modifier,
            )
        }
        val bssid: @Composable (Modifier) -> Unit = { modifier ->
            OutlinedTextField(
                value = state.carHotspotBssid,
                onValueChange = { state.changeCarHotspotBssid(it) },
                label = { Text(stringResource(R.string.settings_car_hotspot_bssid)) },
                singleLine = true,
                isError = bssidInvalid,
                modifier = modifier,
            )
        }
        val channel: @Composable (Modifier) -> Unit = { modifier ->
            OutlinedTextField(
                value = state.carHotspotChannel,
                onValueChange = { state.changeCarHotspotChannel(it) },
                label = { Text(stringResource(R.string.settings_car_hotspot_channel)) },
                singleLine = true,
                isError = channelInvalid,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = modifier,
            )
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth >= FIELDS_ACROSS_MIN) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        name(Modifier.weight(1f))
                        password(Modifier.weight(1f))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        bssid(Modifier.weight(1f))
                        channel(Modifier.weight(1f))
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    name(Modifier.fillMaxWidth())
                    password(Modifier.fillMaxWidth())
                    bssid(Modifier.fillMaxWidth())
                    channel(Modifier.fillMaxWidth())
                }
            }
        }
        if (state.carHotspotName.isEmpty() || state.carHotspotPassword.isEmpty()) {
            RowNote(stringResource(R.string.settings_car_hotspot_missing))
            detected?.let { RowNote(stringResource(R.string.settings_car_hotspot_detected, it), warn = false) }
        }
        if (bssidInvalid) RowNote(stringResource(R.string.settings_car_hotspot_bssid_invalid))
        if (channelInvalid) RowNote(stringResource(R.string.settings_car_hotspot_channel_invalid))
        RowNote(stringResource(R.string.settings_car_hotspot_fallback_hint), warn = false)
    }
    ChoiceRow(
        title = stringResource(R.string.settings_car_hotspot_band),
        summary = stringResource(R.string.settings_car_hotspot_band_summary),
        options = listOf("2.4 GHz", "5 GHz"),
        selected = if (state.carHotspotFiveGhz) 1 else 0,
        description = stringResource(R.string.settings_car_hotspot_band_hint),
    ) { state.changeCarHotspotFiveGhz(it == 1) }
}

/** 热点名和密码并排放的最小宽度。 */
private val FIELDS_ACROSS_MIN = 560.dp
