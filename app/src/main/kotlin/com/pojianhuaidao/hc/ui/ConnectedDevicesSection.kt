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
 * 设置页一类「已配对手机」（0.3.59 从「启动与连接」里搬出来独立成页）：连过一次的手机自动记在这里。设备本身以
 * 信任库为准（[PeerRecord] 由 [com.pojianhuaidao.hc.trust.FileTrustStore.devices] 给出），名称、地址、最后连接
 * 时间、配对写入与真机确认时刻都合并在这一条记录里。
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
        title = stringResource(R.string.settings_devices_title_count, devices.size),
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
    // 0.3.59：这一页最常被问的两件事写在下面——蓝牙列表里为什么没有手机、手机上不删为什么回连会被拒。
    SettingsGroup(stringResource(R.string.settings_devices_help_title)) {
        GroupRow {
            RowDescription(stringResource(R.string.settings_devices_help_body))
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
                // 0.3.59：这条记录什么时候写进信任库、有没有被真机确认过，和诊断日志同一套口径。
                val pairing = pairingSummary(device)
                if (pairing != null) {
                    RowDescription(pairing, color = Palette.Muted)
                }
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

/**
 * 0.3.59：配对记录本身的两条事实——什么时候写进信任库、有没有被真机确认过（首帧视频建立时才算）。
 * 老库（0.3.24 及更早）没有写入时刻，这时返回 null，这一行不显示，免得让人以为记录坏了。
 */
@Composable
private fun pairingSummary(device: PeerRecord): String? {
    val writtenAt = device.pairingWrittenAt?.takeIf { it > 0 } ?: return null
    val written = formatTime(writtenAt)
    return if (device.pairingVerifiedAt != null) {
        stringResource(R.string.settings_devices_paired_verified, written)
    } else {
        stringResource(R.string.settings_devices_paired_unverified, written)
    }
}
