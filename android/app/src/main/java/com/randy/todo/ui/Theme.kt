package com.randy.todo.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.sp

/** 颜色照网页 static/css/app.css（浅 / 深两套） */
@Immutable
class Palette(
    val dark: Boolean, val bg: Color, val side: Color, val row: Color, val raise: Color, val text: Color, val muted: Color, val faint: Color,
    val line: Color, val accent: Color, val danger: Color, val term: Color, val fest: Color, val sel: Color,
    private val lists: Map<String, Color>,
) {
    /** 清单主题色（服务端 store.COLORS 认这几个） */
    fun list(name: String?): Color = lists[name] ?: accent
}

val LIST_COLORS = listOf("blue", "purple", "pink", "red", "orange", "green", "teal", "gray")
/** 读屏用 */
val COLOR_NAMES = LIST_COLORS.zip(listOf("蓝", "紫", "粉", "红", "橙", "绿", "青", "灰")).toMap()

private val Light = Palette(
    dark = false, bg = Color(0xFFF4F5F7), side = Color(0xFFEEF0F3), row = Color.White, raise = Color.White, text = Color(0xFF1D2125),
    muted = Color(0xFF687280), faint = Color(0xFF9AA2AD), line = Color(0xFFE3E6EA), accent = Color(0xFF2563EB), danger = Color(0xFFD92D20),
    term = Color(0xFF0F8A72), fest = Color(0xFFD92D20), sel = Color(0x1A2563EB),
    lists = LIST_COLORS.zip(listOf(0xFF2563EB, 0xFF7C3AED, 0xFFDB2777, 0xFFDC2626, 0xFFEA580C, 0xFF16A34A, 0xFF0D9488, 0xFF64748B).map { Color(it) }).toMap())

// 清单色比网页深色模式亮一档：原样放在近黑底上看不清
private val Dark = Palette(
    dark = true, bg = Color(0xFF111317), side = Color(0xFF16191E), row = Color(0xFF20242B), raise = Color(0xFF262B33), text = Color(0xFFE7E9EC),
    muted = Color(0xFF9CA5B1), faint = Color(0xFF6D7682), line = Color(0xFF2C313A), accent = Color(0xFF5B8CFF), danger = Color(0xFFFF6B5E),
    term = Color(0xFF3CC4A4), fest = Color(0xFFFF7A6E), sel = Color(0x29608CFF),
    lists = LIST_COLORS.zip(listOf(0xFF5B8CFF, 0xFFA78BFA, 0xFFF472B6, 0xFFF87171, 0xFFFB923C, 0xFF4ADE80, 0xFF2DD4BF, 0xFF94A3B8).map { Color(it) }).toMap())

private val LocalPalette = staticCompositionLocalOf { Light }
private val LocalAccent = compositionLocalOf { Light.accent }

val C: Palette @Composable @ReadOnlyComposable get() = LocalPalette.current
/** 这一块的主题色：页面、任务行跟着清单走 */
val accent: Color @Composable @ReadOnlyComposable get() = LocalAccent.current

@Composable fun Accent(color: Color, content: @Composable () -> Unit) = CompositionLocalProvider(LocalAccent provides color, content = content)

private val base = TextStyle(
    platformStyle = PlatformTextStyle(includeFontPadding = false),
    lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None))

object T {
    val body = base.copy(fontSize = 16.sp, lineHeight = 23.sp)
    val small = base.copy(fontSize = 13.sp, lineHeight = 18.sp)
    val tiny = base.copy(fontSize = 11.sp, lineHeight = 13.sp)
    val strong = body.copy(fontWeight = FontWeight.SemiBold)
    val title = base.copy(fontSize = 24.sp, lineHeight = 30.sp, fontWeight = FontWeight.Bold)
    val head = base.copy(fontSize = 18.sp, lineHeight = 25.sp, fontWeight = FontWeight.SemiBold)
}

@Composable fun TodoTheme(content: @Composable () -> Unit) {
    val p = if (isSystemInDarkTheme()) Dark else Light
    val scheme = (if (p.dark) darkColorScheme() else lightColorScheme()).copy(
        primary = p.accent, onPrimary = Color.White, background = p.bg, onBackground = p.text, surface = p.raise, onSurface = p.text,
        surfaceVariant = p.line, onSurfaceVariant = p.muted, surfaceContainer = p.raise, surfaceContainerLow = p.raise, surfaceContainerHigh = p.raise,
        surfaceContainerHighest = p.line, outline = p.faint, outlineVariant = p.line, error = p.danger)
    MaterialTheme(colorScheme = scheme, typography = Typography(bodyLarge = T.body, bodyMedium = T.body, labelLarge = T.strong.copy(fontSize = 15.sp), headlineSmall = T.head)) {
        CompositionLocalProvider(LocalPalette provides p, LocalAccent provides p.accent, content = content)
    }
}
