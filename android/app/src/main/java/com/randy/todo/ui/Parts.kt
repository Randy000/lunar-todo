package com.randy.todo.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter

/** 没有水波纹的点击（水波纹会盖到行外面的地方用） */
@Composable fun Modifier.tap(onClick: () -> Unit) = clickable(remember { MutableInteractionSource() }, null, onClick = onClick)

@Composable fun Ico(v: ImageVector, size: Dp = 22.dp, color: Color = C.muted, modifier: Modifier = Modifier) =
    Icon(v, contentDescription = null, modifier = modifier.size(size), tint = color)

@Composable fun IconBtn(v: ImageVector, label: String, modifier: Modifier = Modifier, color: Color = C.muted, enabled: Boolean = true, size: Dp = 44.dp, ico: Dp = 22.dp, onClick: () -> Unit) {
    Box(modifier.size(size).clip(CircleShape).clickable(enabled = enabled, role = Role.Button, onClick = onClick).semantics { contentDescription = label }
        .alpha(if (enabled) 1f else .25f), contentAlignment = Alignment.Center) { Ico(v, ico, color) }
}

@Composable fun Txt(s: String, style: TextStyle = T.body, color: Color = C.text, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE, align: TextAlign? = null) =
    Text(s, modifier, color = color, style = style, maxLines = maxLines, overflow = TextOverflow.Ellipsis, textAlign = align)

/** 圆圈勾选：圈填色 + 勾画出来 */
@Composable fun Check(on: Boolean, label: String, modifier: Modifier = Modifier, ring: Dp = 21.dp, touch: Dp = 46.dp, onClick: () -> Unit) {
    val fill by animateFloatAsState(if (on) 1f else 0f, if (on) tween(120) else tween(80), label = "圈")
    val draw by animateFloatAsState(if (on) 1f else 0f, if (on) tween(200, delayMillis = 40) else tween(80), label = "勾")
    val pop by animateFloatAsState(if (on) 1f else .0f, spring(dampingRatio = .45f, stiffness = 500f), label = "弹")
    val c = accent
    val idle = C.muted
    val path = remember { Path() }
    val part = remember { Path() }
    val measure = remember { PathMeasure() }
    Box(modifier.size(touch).clip(CircleShape).clickable(role = Role.Checkbox, onClick = onClick)
        .semantics { contentDescription = label; toggleableState = if (on) ToggleableState.On else ToggleableState.Off }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(ring)) {
            val w = 1.7.dp.toPx()
            val r = size.minDimension / 2
            val k = .9f + .1f * pop
            if (fill > 0f) drawCircle(c, r * k, alpha = fill)
            if (fill < 1f) drawCircle(idle, r - w / 2, style = Stroke(w), alpha = 1 - fill)
            if (draw > 0f) {
                val s = size.width / 24f
                path.reset(); path.moveTo(6.6f * s, 12.6f * s); path.lineTo(10.4f * s, 16.3f * s); path.lineTo(17.6f * s, 8.4f * s)
                measure.setPath(path, false)
                part.reset(); measure.getSegment(0f, measure.length * draw, part, true)
                drawPath(part, Color.White, style = Stroke(2.1.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
    }
}

/** 星标：重要性 ≥ 1 实心，紧急（2）红色。点它只在普通 ↔ 重要之间切（紧急的点了 = 普通） */
@Composable fun Star(level: Int, modifier: Modifier = Modifier, onClick: () -> Unit) =
    IconBtn(if (level > 0) Ic.starF else Ic.star, if (level > 0) "取消重要" else "标为重要", modifier,
        color = if (level >= 2) C.danger else if (level > 0) accent else C.muted, onClick = onClick)

/** 几选一（公历 / 农历、普通 / 重要 / 紧急……） */
@Composable fun <V> Seg(options: List<Pair<V, String>>, value: V?, modifier: Modifier = Modifier, red: V? = null, pad: Dp = 13.dp, onPick: (V) -> Unit) {
    Row(modifier.clip(RoundedCornerShape(10.dp)).background(C.bg).padding(3.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        for ((v, name) in options) {
            val on = v == value
            val bg by animateColorAsState(if (on) (if (C.dark) C.faint.copy(alpha = .45f) else C.raise) else Color.Transparent, label = "段")
            Box(Modifier.clip(RoundedCornerShape(8.dp)).background(bg).clickable(role = Role.RadioButton) { onPick(v) }
                .semantics { stateDescription = if (on) "已选" else "" }.defaultMinSize(minHeight = 36.dp).padding(horizontal = pad), contentAlignment = Alignment.Center) {
                Txt(name, T.small.copy(fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal, fontSize = T.small.fontSize * 1.06f),
                    if (v == red) C.danger else if (on) C.text else C.muted, maxLines = 1)
            }
        }
    }
}

@Composable fun Chip(text: String, on: Boolean, modifier: Modifier = Modifier, icon: ImageVector? = null, color: Color = accent, onClear: (() -> Unit)? = null, onClick: () -> Unit) {
    Row(modifier.clip(RoundedCornerShape(50)).background(if (on) color.copy(alpha = if (C.dark) .22f else .12f) else C.bg).clickable(onClick = onClick)
        .defaultMinSize(minHeight = 38.dp).padding(start = 12.dp, end = if (on && onClear != null) 4.dp else 12.dp), verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) { Ico(icon, 18.dp, if (on) color else C.muted); Spacer(Modifier.width(6.dp)) }
        Txt(text, T.small.copy(fontSize = T.small.fontSize * 1.08f), if (on) color else C.muted, maxLines = 1)
        if (on && onClear != null) IconBtn(Ic.x, "去掉$text", size = 30.dp, ico = 15.dp, color = color, onClick = onClear)
    }
}

/** 主按钮 / 次按钮 */
@Composable fun Btn(text: String, modifier: Modifier = Modifier, primary: Boolean = false, danger: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val bg = if (danger) C.danger else if (primary) C.accent else C.bg
    Box(modifier.clip(RoundedCornerShape(12.dp)).alpha(if (enabled) 1f else .5f).background(bg).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .defaultMinSize(minHeight = 46.dp).padding(horizontal = 20.dp), contentAlignment = Alignment.Center) {
        Txt(text, T.strong.copy(fontSize = T.small.fontSize * 1.16f), if (primary || danger) Color.White else C.text, maxLines = 1)
    }
}

@Composable fun Line(modifier: Modifier = Modifier) = Box(modifier.fillMaxWidth().height(1.dp).background(C.line))

/** 弹层里的一行：图标 + 字（下面可带小字）+ 右边的提示 */
@Composable fun MenuRow(label: String, icon: ImageVector? = null, sub: String = "", hint: String = "", tick: Boolean = false, danger: Boolean = false, emoji: String = "",
                        tint: Color? = null, onClick: () -> Unit) {
    val c = if (danger) C.danger else C.text
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick).defaultMinSize(minHeight = 50.dp).padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (emoji.isNotEmpty()) { Box(Modifier.width(22.dp), contentAlignment = Alignment.Center) { Txt(emoji, T.body, maxLines = 1) }; Spacer(Modifier.width(14.dp)) }
        else if (icon != null) { Ico(icon, color = if (danger) C.danger else tint ?: C.muted); Spacer(Modifier.width(14.dp)) }
        Column(Modifier.weight(1f)) {
            Txt(label, color = c)
            if (sub.isNotEmpty()) Txt(sub, T.small, C.muted, Modifier.padding(top = 2.dp))
        }
        if (hint.isNotEmpty()) Txt(hint, T.small, C.muted, Modifier.padding(start = 10.dp), maxLines = 1)
        if (tick) Ico(Ic.check, 20.dp, C.accent, Modifier.padding(start = 8.dp))
    }
}

@Composable fun SheetTitle(s: String, modifier: Modifier = Modifier, extra: @Composable RowScope.() -> Unit = {}) =
    Row(modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Txt(s, T.small.copy(fontWeight = FontWeight.SemiBold), C.muted, Modifier.weight(1f), maxLines = 2)
        extra()
    }

private object EatLeftover : NestedScrollConnection {  // 滚到头了剩下的劲别传给弹层：不然拨滚轮会把整个弹层甩下去
    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource) = available
    override suspend fun onPostFling(consumed: Velocity, available: Velocity) = available
}

/** 滚轮：农历年 / 月 / 日、钟点 */
@Composable fun Wheel(items: List<String>, index: Int, modifier: Modifier = Modifier, row: Dp = 38.dp, onPick: (Int) -> Unit) {
    val state = rememberLazyListState(index)
    val px = with(LocalDensity.current) { row.toPx() }
    val pick by rememberUpdatedState(onPick)
    val want by rememberUpdatedState(index)
    LaunchedEffect(index, items.size) { if (!state.isScrollInProgress && state.firstVisibleItemIndex != index) state.scrollToItem(index) }
    LaunchedEffect(state) {
        snapshotFlow { state.isScrollInProgress }.distinctUntilChanged().filter { !it }.collect {
            val i = state.firstVisibleItemIndex + if (state.firstVisibleItemScrollOffset > px / 2) 1 else 0
            if (i != want) pick(i)
        }
    }
    Box(modifier.height(row * 5), contentAlignment = Alignment.Center) {
        Box(Modifier.fillMaxWidth().height(row).clip(RoundedCornerShape(9.dp)).background(C.bg))
        LazyColumn(Modifier.fillMaxWidth().height(row * 5).nestedScroll(EatLeftover)
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent { drawContent(); drawRect(Brush.verticalGradient(0f to Color.Transparent, .38f to Color.Black, .62f to Color.Black, 1f to Color.Transparent), blendMode = BlendMode.DstIn) },
            state, contentPadding = PaddingValues(vertical = row * 2), flingBehavior = rememberSnapFlingBehavior(state), horizontalAlignment = Alignment.CenterHorizontally) {
            items(items.size) { i ->
                Box(Modifier.fillMaxWidth().height(row).tap { pick(i) }, contentAlignment = Alignment.Center) {
                    Txt(items[i], if (i == index) T.strong else T.body, if (i == index) C.text else C.muted, maxLines = 1)
                }
            }
        }
    }
}

@Composable fun SwitchRow(title: String, sub: String = "", on: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Switch) { onChange(!on) }.padding(horizontal = 16.dp, vertical = 11.dp).semantics { role = Role.Switch; toggleableState = if (on) ToggleableState.On else ToggleableState.Off },
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 14.dp)) { Txt(title); if (sub.isNotEmpty()) Txt(sub, T.small, C.muted, Modifier.padding(top = 2.dp)) }
        Toggle(on)
    }
}

@Composable private fun Toggle(on: Boolean) {
    val p by animateFloatAsState(if (on) 1f else 0f, tween(160), label = "开关")
    val c = C.accent
    val off = C.faint
    Canvas(Modifier.size(46.dp, 28.dp)) {
        val r = size.height / 2
        drawRoundRect(androidx.compose.ui.graphics.lerp(off, c, p), cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r))
        drawCircle(Color.White, r - 3.dp.toPx(), Offset(r + (size.width - 2 * r) * p, r))
    }
}
