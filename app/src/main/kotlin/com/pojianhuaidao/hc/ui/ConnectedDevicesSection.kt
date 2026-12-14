package com.pojianhuaidao.hc.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.pojianhuaidao.hc.R
import com.pojianhuaidao.hc.trust.PeerRecord
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 设置页第一组「已连接设备」：连过一次的手机自动记在这里。设备本身以信任库为准（[PeerRecord] 由
 * [com.pojianhuaidao.hc.trust.FileTrustStore.devices] 给出），名称、地址、最后连接时间是旁路元数据里的。
 *
 * 标题右边「新增」去首页：首页会强制显示二维码和连接码（[com.pojianhuaidao.hc.wireless.PairMode.MANUAL_ADD]），
 * 配对完成后自动回到只显二维码。每行右边「删除」只删这台手机的配对记录和元数据，车机本机身份（identities）不动。
 */
@Composable
internal fun ConnectedDevicesSection(
    devices: List<PeerRecord>,
    onAddDevice: () -> Unit,
    onForgetDevice: (PeerRecord) -> Unit,
) {
    // 要删的那台：先问一句，删了就再也免码连不上了。
    var pending by remember { mutableStateOf<PeerRecord?>(null) }
    SettingsGroup(
        title = stringResource(R.string.settings_devices_title),
        trailing = {
            ActionButton(
                stringResource(R.string.settings_devices_add),
                onClick = onAddDevice,
                kind = ActionKind.PRIMARY,
            )
        },
    ) {
        if (devices.isEmpty()) {
            GroupRow {
                RowDescription(stringResource(R.string.settings_devices_empty))
            }
        } else {
            for (device in devices) {
                DeviceRow(device) { pending = device }
            }
        }
    }
    val target = pending
    if (target != null) {
        val label = deviceName(target)
        DialogCard(
            title = stringResource(R.string.settings_devices_delete),
            onDismiss = { pending = null },
            buttons = {
                ActionButton(stringResource(R.string.settings_devices_cancel), onClick = { pending = null })
                ActionButton(
                    stringResource(R.string.settings_devices_delete),
                    onClick = {
                        pending = null
                        onForgetDevice(target)
                    },
                    kind = ActionKind.DANGER,
                )
            },
        ) {
            DialogText(stringResource(R.string.settings_devices_delete_confirm, label))
        }
    }
}

/** 一台手机：名称（没有就用地址）、最后连接时间，右边「删除」。 */
@Composable
private fun DeviceRow(device: PeerRecord, onDelete: () -> Unit) {
    GroupRow {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                RowTitle(deviceName(device))
                RowDescription(deviceSummary(device))
                // 这台手机拒过免码回连（手机报 Peer(17)），得当新手机重配：留在列表里能删，但要标出来。
                if (device.reconnectPending) {
                    RowDescription(stringResource(R.string.settings_devices_needs_pairing), color = Palette.Warn)
                }
            }
            Spacer(Modifier.width(16.dp))
            ActionButton(stringResource(R.string.settings_devices_delete), onClick = onDelete)
        }
    }
}

/** 可读名称：手机自己报的名字优先，其次蓝牙地址，都没有就说「未命名手机」。 */
@Composable
private fun deviceName(device: PeerRecord): String {
    val name = device.name?.takeIf { it.isNotBlank() }
    val address = device.address?.takeIf { it.isNotBlank() }
    return name ?: address ?: stringResource(R.string.settings_devices_unknown)
}

/** 最后连接时间；名称已经用掉时把地址排在后面（测试无常量时间格式，跟随系统语言）。 */
@Composable
private fun deviceSummary(device: PeerRecord): String {
    val last = if (device.lastConnectedAt > 0) {
        stringResource(R.string.settings_devices_last, formatTime(device.lastConnectedAt))
    } else {
        stringResource(R.string.settings_devices_never)
    }
    val address = device.address?.takeIf { it.isNotBlank() }
    val showsName = !device.name.isNullOrBlank()
    return if (showsName && address != null) {
        stringResource(R.string.settings_devices_last_with_address, last, address)
    } else {
        last
    }
}

private fun formatTime(at: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(at))
