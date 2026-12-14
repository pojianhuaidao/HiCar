package com.pojianhuaidao.hc.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.pojianhuaidao.hc.R
import com.pojianhuaidao.hc.settings.WirelessPreferences

/**
 * 退出时重新打开车机热点（默认关，见 [WirelessPreferences.carHotspotRebuild]），排在设置页「启动」组里。
 *
 * 打开后退出 HiCar 时先停连接，再经车机本机的网络 ADB 按车机系统里存着的名称、口令、频段把热点打开；名称和口令都不改。
 * 和「自动打开车机热点」是两个独立设置项：那个管「热点没开着时替车主打开」，这个只管「退出后让热点继续开着」。
 * 重开是静默的：不申请 ADB 授权、不弹「允许调试吗」，没开网络 ADB 或没授权时只记日志，照样退出。改完立即生效。
 */
@Composable
internal fun CarHotspotOnExitSetting() {
    val context = LocalContext.current
    val prefs = remember(context) { WirelessPreferences(context) }
    var enabled by remember { mutableStateOf(prefs.carHotspotRebuild) }
    SwitchRow(
        title = stringResource(R.string.settings_car_hotspot_on_exit),
        summary = stringResource(R.string.settings_car_hotspot_on_exit_summary),
        checked = enabled,
        description = stringResource(R.string.settings_car_hotspot_on_exit_hint),
        note = if (enabled) stringResource(R.string.settings_car_hotspot_on_exit_on) else null,
        noteWarn = false,
    ) {
        enabled = it
        prefs.carHotspotRebuild = it
    }
}
