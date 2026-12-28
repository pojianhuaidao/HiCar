package com.pojianhuaidao.hc.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.pojianhuaidao.hc.BuildConfig
import com.pojianhuaidao.hc.IdentityLoader
import com.pojianhuaidao.hc.R
import com.pojianhuaidao.hc.connection.ConnectionUiState
import com.pojianhuaidao.hc.connection.Notice
import com.pojianhuaidao.hc.connection.Phase
import com.pojianhuaidao.hc.connection.Step

/** 首页上和有线连接有关的操作。 */
internal class HomeActions(
    val onStart: () -> Unit,
    val onStop: () -> Unit,
    val onRetryNow: () -> Unit,
    val onGrantVpn: () -> Unit,
    val onResetTrustStore: () -> Unit,
    /** 车机上插着华为 / 荣耀手机。 */
    val phonePlugged: () -> Boolean,
)

/** 内容宽到这个值，等扫码时二维码和说明左右排、空闲时两种连法并排。 */
private val WIDE_CARD_MIN = 640.dp

/**
 * 首页（USB 有线连接界面）：右边一组是主题切换、「设置」、「退出」，下面是「连接手机」卡片、页脚。
 * 缺身份参数时卡片上面一条提示。
 *
 * 0.4.0：只做 USB 有线，无线（扫码 / 二维码 / 关闭有线开关）已全部删除。插着数据线时卡片显示有线状态，
 * 配对时给一排连接码；空闲时提示插线并给「开始连接」。窄屏整页滚动。
 */
@Composable
internal fun HomeScreen(
    wired: ConnectionUiState,
    identity: IdentityLoader.Result,
    actions: HomeActions,
    onShowProjection: () -> Unit,
    onOpenSettings: () -> Unit,
    onExit: () -> Unit,
) {
    // 设置是在设置页里改的，回到首页时首页重新组合，这里每次读到的都是新值。
    val wiredState = wired.withoutIdentityNotice()
    // 插着线（或有线正在连）：无线的二维码 / 配对码位置换成「请用数据线连接手机」。
    // 「关闭有线」时插线不归本应用管，照旧显示二维码走无线。
    val plugged = remember(wired.phase) { actions.phonePlugged() }
    val cable = wired.phase != Phase.IDLE || plugged
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(Palette.Background)
            .systemBarsPadding(),
    ) {
        val compact = maxHeight < Dimens.CompactHeight
        val side = if (maxWidth >= Dimens.WIDE_PAGE_MIN) Dimens.PageSide else Dimens.PageSideNarrow
        val wide = maxWidth - side * 2 >= WIDE_CARD_MIN
        // 够高才让卡片撑满一屏（二维码按剩下的空间取大小）；竖屏小屏整页滚动。
        val fill = wide || maxHeight >= maxWidth
        val gap = if (compact) 12.dp else 20.dp
        CompositionLocalProvider(LocalCompact provides compact) {
            Column(
                Modifier
                    .fillMaxSize()
                    .then(if (fill) Modifier else Modifier.verticalScroll(rememberScrollState()))
                    .padding(horizontal = side),
            ) {
                HomeTopBar(
                    onOpenSettings,
                    onExit,
                    Modifier.padding(top = if (compact) 10.dp else 18.dp),
                )
                IdentityHomeNotice(identity, Modifier.padding(top = gap))
                HomeBanners(wiredState, Modifier.padding(top = gap))
                ConnectCard(
                    wiredState,
                    actions,
                    onShowProjection,
                    cable = cable,
                    fillHeight = fill,
                    wide = wide,
                    modifier = (if (fill) Modifier.weight(1f) else Modifier)
                        .fillMaxWidth()
                        .padding(top = gap, bottom = if (compact) 8.dp else 12.dp),
                )
                HomeFooter()
            }
        }
    }
}

/**
 * 顶栏：左边应用标记和名称；右边一组是主题切换、「设置」、「退出」。
 */
@Composable
private fun HomeTopBar(
    onOpenSettings: () -> Unit,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    TopBar(
        start = {
            AppMark()
            PageTitle(stringResource(R.string.app_name))
        },
        end = {
            ThemeToggle()
            TopBarButton(stringResource(R.string.action_settings), onOpenSettings, glyph = Glyphs.Gear)
            // 退出：停连接、按「退出时重新打开车机热点」开关决定要不要重开车机热点，然后结束进程（见 MainActivity.exitApp）。
            TopBarButton(stringResource(R.string.action_exit), onExit, glyph = Glyphs.Power)
        },
        modifier = modifier,
        themeToggle = false,
    )
}

/**
 * 首页的卡片：有线在进行就显示有线的状态（配对时给一排连接码），空闲时提示插数据线和「开始连接」。
 * 都是居中排：大图标、状态、一两句说明、按钮；内容少时在卡片里上下居中，多了能滚动。
 * 0.4.0：只做 USB 有线，无线那一栏已删除。
 */
@Composable
private fun ConnectCard(
    wired: ConnectionUiState,
    actions: HomeActions,
    onShowProjection: () -> Unit,
    cable: Boolean,
    fillHeight: Boolean,
    wide: Boolean,
    modifier: Modifier,
) {
    CardBox(modifier) {
        when {
            wired.phase != Phase.IDLE -> {
                // 要用户动手处理的状态（关 USB 调试、拔线重插、手机迟迟不响应）用提醒色。
                val warning = wired.phase == Phase.USB_DEBUGGING_ON || wired.phase == Phase.REPLUG_REQUIRED ||
                    wired.step == Step.PHONE_SWITCH_SLOW
                Hero(
                    fillHeight,
                    top = { StatusHead(Glyphs.Plug, phaseTitle(wired.phase), if (warning) Palette.Warn else Palette.Text) },
                    body = { WiredBody(wired, warning) },
                    buttons = { WiredButtons(wired, actions, onShowProjection) },
                )
            }
            else -> Hero(
                fillHeight,
                top = { StatusHead(Glyphs.Plug, stringResource(R.string.phase_waiting_for_phone), Palette.Text) },
                body = { Line(stringResource(R.string.hint_idle), Palette.Muted) },
                buttons = { IdleButtons(wired, actions) },
                buttonsFirst = true,
            )
        }
    }
}

/**
 * 居中的一屏：[top]（大图标和状态，或两种连法），[body]（说明），[buttons]。[buttonsFirst] 时按钮紧跟在 [top] 下面、
 * 说明放最后（空闲时「开始连接」要显眼）。[fillHeight] 时在卡片里上下居中，内容多了能滚动。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColumnScope.Hero(
    fillHeight: Boolean,
    top: @Composable ColumnScope.() -> Unit,
    body: @Composable ColumnScope.() -> Unit,
    buttons: @Composable () -> Unit,
    buttonsFirst: Boolean = false,
) {
    val compact = LocalCompact.current
    val gap = if (compact) 14.dp else 24.dp
    val buttonRow: @Composable () -> Unit = {
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) { buttons() }
    }
    val content: @Composable ColumnScope.() -> Unit = {
        top()
        Spacer(Modifier.height(gap))
        CompositionLocalProvider(LocalCenteredText provides true) {
            if (buttonsFirst) {
                buttonRow()
                Spacer(Modifier.height(gap / 2))
                body()
            } else {
                body()
                Spacer(Modifier.height(gap))
                buttonRow()
            }
        }
    }
    if (fillHeight) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .heightIn(min = maxHeight),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                content = content,
            )
        }
    } else {
        Column(
            Modifier.fillMaxWidth().padding(vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            content = content,
        )
    }
}

/** 进行中的状态：大图标，下面状态（「等待插线」「正在连接」「投屏中」……）。 */
@Composable
private fun StatusHead(glyph: ImageVector, title: String, titleColor: Color) {
    val compact = LocalCompact.current
    IconTile(glyph, large = true)
    Text(
        title,
        style = UiType.cardTitle(compact),
        color = titleColor,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(top = if (compact) 10.dp else 16.dp),
    )
}

/**
 * 空闲时要车主注意的事，放在卡片上方的琥珀色提示条里：上次连接为什么结束、为什么开始不了。
 * 连接进行中这些写在卡片里。
 */
@Composable
private fun HomeBanners(wired: ConnectionUiState, modifier: Modifier) {
    if (wired.phase != Phase.IDLE) return
    val wiredNotice = wired.notice?.let { noticeText(it) } ?: return
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        WarnBanner(wiredNotice)
    }
}

@Composable
private fun IdleButtons(
    wired: ConnectionUiState,
    actions: HomeActions,
) {
    when {
        wired.notice == Notice.VpnConsentRequired -> PillButton(stringResource(R.string.action_grant_vpn), actions.onGrantVpn, wide = true)
        wired.notice is Notice.TrustStoreCorrupt ->
            PillButton(stringResource(R.string.action_reset_trust), actions.onResetTrustStore, wide = true)
        else -> {
            // 手机插着却没在连（点过停止、还没同意 VPN 授权、插线时界面没开）：给一个连它的按钮，不用拔了重插。
            val plugged = remember(wired.phase, wired.notice) { actions.phonePlugged() }
            if (plugged) PillButton(stringResource(R.string.home_connect_plugged), actions.onStart, primary = true, wide = true)
        }
    }
}

/** 有线连接中的正文：现在在做什么，配对时一排连接码，要注意的事。 */
@Composable
private fun WiredBody(state: ConnectionUiState, warning: Boolean) {
    val compact = LocalCompact.current
    BodyText(phaseHint(state), if (warning) Palette.Warn else Palette.Text2)
    val pin = state.pinCode
    if (state.phase == Phase.PAIRING && pin != null) {
        BoxWithConstraints(
            Modifier
                .widthIn(max = 720.dp)
                .fillMaxWidth()
                .padding(top = 14.dp),
        ) {
            val (box, gap) = QrPinLayout.pinRow(
                maxWidth.value,
                pin.length,
                if (compact) QrPinLayout.PIN_BOX_COMPACT else QrPinLayout.PIN_BOX,
            )
            PinBoxes(pin, box.dp, gap.dp, Modifier.fillMaxWidth(), description = stringResource(R.string.home_pin_description, pin))
        }
    }
    state.notice?.let { Line(noticeText(it), Palette.Warn) }
}

@Composable
private fun WiredButtons(state: ConnectionUiState, actions: HomeActions, onShowProjection: () -> Unit) {
    if (state.phase == Phase.PROJECTING) {
        PillButton(stringResource(R.string.action_show_projection), onShowProjection)
    }
    if (state.phase == Phase.REPLUG_REQUIRED) {
        PillButton(stringResource(R.string.action_retry_now), actions.onRetryNow, primary = false)
    }
    PillButton(
        stringResource(R.string.action_stop),
        actions.onStop,
        primary = false,
        enabled = state.phase != Phase.STOPPING,
    )
}

/** 页脚：左边当前模式（只有 USB 数据线），右边版本。 */
@Composable
private fun HomeFooter(modifier: Modifier = Modifier) {
    val style = UiType.footer(LocalCompact.current)
    Row(
        modifier
            .fillMaxWidth()
            .padding(bottom = if (LocalCompact.current) 8.dp else 14.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        Text(stringResource(R.string.home_mode, modeSummary()), style = style, color = Palette.Muted, modifier = Modifier.weight(1f))
        Text(stringResource(R.string.home_version, BuildConfig.VERSION_NAME), style = style, color = Palette.Muted)
    }
}

/** 当前模式一句话：本应用只做有线，固定显示「仅 USB 数据线」。 */
@Composable
internal fun modeSummary(): String =
    stringResource(R.string.home_mode_wired_only)
