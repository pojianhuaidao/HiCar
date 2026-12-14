package com.pojianhuaidao.hc.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.pojianhuaidao.hc.R
import com.pojianhuaidao.hc.settings.AppSettings

/**
 * 主题切换：自动跟随车机的白天 / 黑夜、一直浅色、一直深色。点了马上换、记进设置。
 * 首页顶栏右侧用它（设置页仍在顶栏正中）。
 */
@Composable
internal fun ThemeToggle(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val settings = remember(context) { AppSettings(context) }
    val compact = LocalCompact.current
    val mode = settings.themeMode
    val pick = { next: Int ->
        settings.themeMode = next
        // 自动：按车机此刻的白天 / 黑夜先定下来；之后系统切昼夜时由 MainActivity 跟着改。
        Palette.dark = when (next) {
            AppSettings.THEME_LIGHT -> false
            AppSettings.THEME_DARK -> true
            else -> systemNightMode(context)
        }
    }
    val night = Palette.dark
    Row(
        modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(Palette.Card)
            .border(1.dp, Palette.CardBorder, RoundedCornerShape(percent = 50))
            .padding(4.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        ThemeChoice(
            Glyphs.Auto,
            stringResource(R.string.theme_auto),
            mode == AppSettings.THEME_AUTO,
            if (night) Palette.Moon else Palette.Sun,
            compact,
        ) { pick(AppSettings.THEME_AUTO) }
        ThemeChoice(Glyphs.Sun, stringResource(R.string.theme_light), mode == AppSettings.THEME_LIGHT, Palette.Sun, compact) {
            pick(AppSettings.THEME_LIGHT)
        }
        ThemeChoice(Glyphs.Moon, stringResource(R.string.theme_dark), mode == AppSettings.THEME_DARK, Palette.Moon, compact) {
            pick(AppSettings.THEME_DARK)
        }
    }
}

@Composable
private fun ThemeChoice(
    glyph: ImageVector,
    label: String,
    selected: Boolean,
    selectedTint: Color,
    compact: Boolean,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .size(if (compact) 48.dp else 54.dp, if (compact) 36.dp else 40.dp)
            .clip(RoundedCornerShape(percent = 50))
            .background(if (selected) Palette.Button else Color.Transparent)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(glyph, contentDescription = label, tint = if (selected) selectedTint else Palette.Muted, modifier = Modifier.size(22.dp))
    }
}
