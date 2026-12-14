package com.pojianhuaidao.hc.ui

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import android.util.Log
import com.pojianhuaidao.hc.BuildConfig
import com.pojianhuaidao.hc.R
import com.pojianhuaidao.hc.update.UpdateChecker
import com.pojianhuaidao.hc.update.UpdateInstaller
import com.pojianhuaidao.hc.update.UpdatePreferences
import com.pojianhuaidao.hc.update.UpdateScheduler
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 设置页「关于」一组：版本、更新来源、每天自动检查的开关、手动检查更新，以及发现新版本后的下载安装。
 *
 * 检查在后台线程跑（见 [UpdateScheduler]），结果落在 [UpdatePreferences] 里；这里只负责把状态摆出来。
 */
@Composable
internal fun AboutSettingsSection() {
    val context = LocalContext.current
    val app = remember { context.applicationContext }
    val prefs = remember { UpdatePreferences(app) }

    // 改完 prefs 就 revision++，让下面的值重新读一遍。
    var revision by remember { mutableStateOf(0) }
    val autoCheck = remember(revision) { prefs.autoCheckEnabled }
    val lastCheckAt = remember(revision) { prefs.lastCheckAt }
    val lastCheckFailed = remember(revision) { prefs.lastCheckFailed }
    val lastCheckNote = remember(revision) { prefs.lastCheckNote }
    val pending = remember(revision) { prefs.pendingRelease() }
    val latest = remember(revision) { prefs.latestRelease() }

    var checking by remember { mutableStateOf(false) }
    var installing by remember { mutableStateOf(false) }
    var tip by remember { mutableStateOf<String?>(null) }
    var tipWarn by remember { mutableStateOf(false) }
    var tipOpensPermission by remember { mutableStateOf(false) }

    // 点「下载安装」：下载 → 系统安装器。放在这里是为了从系统设置「安装未知应用」页返回后能直接接着装。
    val installNow: () -> Unit = {
        val release = pending
        if (release != null) {
            installing = true
            tip = null
            tipWarn = false
            tipOpensPermission = false
            UpdateInstaller.downloadAndInstall(app, release) { result ->
                installing = false
                when (result) {
                    UpdateInstaller.Result.NeedPermission -> {
                        tip = app.getString(R.string.about_need_permission)
                        tipWarn = true
                        tipOpensPermission = true
                    }
                    UpdateInstaller.Result.Started -> {
                        tip = app.getString(R.string.about_install_started)
                        tipWarn = false
                        tipOpensPermission = false
                    }
                    is UpdateInstaller.Result.Failed -> {
                        tip = app.getString(R.string.about_download_failed, result.reason)
                        tipWarn = true
                        tipOpensPermission = false
                    }
                }
            }
        }
    }

    // 车主去系统里允许了「安装未知应用」再返回：开关已经开了就直接接着装，不用再点一次按钮。
    // 只在「刚跳去授权过」这一种情况下自动续装，平时回到前台不会平白无故开始下载。
    var retriedAfterGrant by remember { mutableStateOf(false) }
    val activity = LocalActivity.current
    val currentInstall by rememberUpdatedState(installNow)
    DisposableEffect(activity) {
        // LocalActivity 给的是 Activity；生命周期要 LifecycleOwner（ComponentActivity 才有）。取不到就退化为「不自动续装」。
        val owner = activity as? LifecycleOwner
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && tipOpensPermission && !installing && !retriedAfterGrant &&
                pending != null && UpdateInstaller.canInstall(app)
            ) {
                retriedAfterGrant = true
                Log.i("HiCar-Update", "已允许安装未知应用，从设置页返回后继续安装")
                currentInstall()
            }
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }

    val status = when {
        lastCheckFailed && lastCheckNote.isNotEmpty() -> lastCheckNote
        lastCheckAt <= 0L -> stringResource(R.string.about_never_checked)
        pending != null -> context.getString(R.string.about_status_new, pending.versionName, timeText(lastCheckAt))
        latest != null -> context.getString(R.string.about_status_latest, latest.versionName, timeText(lastCheckAt))
        else -> context.getString(R.string.about_checked_at, timeText(lastCheckAt))
    }

    SettingsGroup(stringResource(R.string.about_group)) {
        GroupRow(spacing = 4.dp) {
            RowTitle(stringResource(R.string.about_app_title))
            RowDescription(
                stringResource(
                    R.string.about_version,
                    BuildConfig.VERSION_NAME,
                    BuildConfig.VERSION_CODE,
                    BuildConfig.BUILD_TYPE,
                ),
            )
            RowDescription(stringResource(R.string.about_source, UpdateChecker.REPO_PATH))
            RowDescription(stringResource(R.string.about_source_hint))
        }

        SwitchRow(
            title = stringResource(R.string.about_auto_check),
            checked = autoCheck,
            summary = stringResource(R.string.about_auto_check_summary),
            onCheckedChange = { checked ->
                prefs.autoCheckEnabled = checked
                if (checked) UpdateScheduler.ensureScheduled(app) else UpdateScheduler.cancel(app)
                revision++
            },
        )

        GroupRow(spacing = 8.dp) {
            RowHeader(
                stringResource(R.string.about_check_title),
                stringResource(R.string.about_check_help, UpdateChecker.REPO_PATH),
                summary = status,
            )

            ActionButton(
                text = stringResource(if (checking) R.string.about_checking else R.string.about_check_button),
                enabled = !checking && !installing,
                onClick = {
                    checking = true
                    tip = null
                    tipOpensPermission = false
                    UpdateScheduler.checkNow(app, auto = false) { result ->
                        checking = false
                        revision++
                        when (result) {
                            null -> {
                                tip = app.getString(R.string.about_check_busy)
                                tipWarn = true
                            }
                            is UpdateChecker.Result.Failed -> {
                                tip = result.reason
                                tipWarn = true
                            }
                            else -> {
                                tip = null
                                tipWarn = false
                            }
                        }
                    }
                },
            )

            if (pending != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton(
                        text = stringResource(R.string.about_install_button, pending.versionName),
                        kind = ActionKind.PRIMARY,
                        enabled = !installing && !checking,
                        onClick = installNow,
                    )
                    ActionButton(
                        text = stringResource(R.string.about_skip_button),
                        enabled = !checking && !installing,
                        onClick = {
                            prefs.skippedVersionCode = pending.versionCode
                            tip = app.getString(R.string.about_skipped, pending.versionName)
                            tipWarn = false
                            tipOpensPermission = false
                            revision++
                        },
                    )
                }
            }

            if (installing) RowNote(stringResource(R.string.about_downloading), warn = false)
            tip?.let {
                RowNote(
                    it,
                    warn = tipWarn,
                    onClick = if (tipOpensPermission) ({ UpdateInstaller.openPermissionSettings(app) }) else null,
                )
            }
        }
    }
}

private fun timeText(millis: Long): String =
    if (millis <= 0L) "" else SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
