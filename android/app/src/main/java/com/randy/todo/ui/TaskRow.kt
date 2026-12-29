package com.randy.todo.ui

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.randy.todo.core.*

@Composable fun dayColor(k: DayKind): Color = when (k) { DayKind.FEST -> C.fest; DayKind.TERM -> C.term; else -> C.muted }

@Composable private fun Bit(text: AnnotatedString, icon: ImageVector? = null, color: Color = C.muted) = Row(verticalAlignment = Alignment.CenterVertically) {
    if (icon != null) { Ico(icon, 14.dp, color); Spacer(Modifier.width(3.dp)) }
    Text(text, color = color, style = T.small)
}
@Composable private fun Bit(text: String, icon: ImageVector? = null, color: Color = C.muted) = Bit(AnnotatedString(text), icon, color)

/** 一行任务。view = null 是搜索结果；grip 给了就能拖（触摸区从列表左边往右 42dp：曲面屏按把手，落点会往右飘） */
@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable fun TaskRow(t: Task, lens: Lens, view: View?, modifier: Modifier = Modifier, grip: Modifier? = null, lifted: Boolean = false) {
    val ui = LocalUi.current
    val v = LocalView.current
    val list = lens.data.list(t.listId)
    val shape = RoundedCornerShape(10.dp)
    Accent(C.list(list?.color)) {
        Box(modifier.padding(bottom = 3.dp).fillMaxWidth().shadow(if (lifted) 10.dp else if (C.dark) 0.dp else 1.dp, shape).clip(shape).background(C.row)
            .combinedClickable(onLongClick = { v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); ui.taskMenu(t) }, onLongClickLabel = "更多") { ui.go(Page.Detail(t.id)) }) {
            Row(Modifier.defaultMinSize(minHeight = 58.dp).padding(start = if (grip != null) 34.dp else 2.dp), verticalAlignment = Alignment.CenterVertically) {
                val on = !t.isOpen || ui.checking.containsKey(t.id)
                Check(on, if (on) "标记为未完成" else "标记为已完成") { ui.toggleDone(t) }
                Column(Modifier.weight(1f).padding(top = 8.dp, bottom = 8.dp)) {
                    Text(t.title, style = T.body.copy(textDecoration = if (on) TextDecoration.LineThrough else null), color = if (on) C.muted else if (t.urgent) C.danger else C.text)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) { Meta(t, lens, view) }
                }
                Star(t.importance) { ui.patch(t.id, "importance" to if (t.importance > 0) 0 else 1) }
            }
            if (grip != null) Box(Modifier.matchParentSize()) {
                // 按在把手上不算按这一行：不然停一下再拖会当成长按，弹出菜单盖在上面。点一下照样打开
                Box(grip.width(42.dp).fillMaxHeight().pointerInput(t.id) {
                    awaitEachGesture {
                        awaitFirstDown().consume()
                        if (withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) { waitForUpOrCancellation() } != null) ui.go(Page.Detail(t.id))
                    }
                }.padding(start = 8.dp), contentAlignment = Alignment.CenterStart) { Ico(Ic.grip, 16.dp, C.faint) }
            }
        }
    }
}

@Composable private fun Meta(t: Task, lens: Lens, view: View?) {
    val d = lens.data
    if (view !is View.ListOf) d.listName(t.listId).takeIf { it.isNotEmpty() }?.let { Bit(it) }
    if (view != View.MyDay && lens.pinnedMyDay(t)) Bit("我的一天", Ic.sun)
    if (t.steps.isNotEmpty()) Bit(stepsLabel(t))
    if (t.due != null) {
        val n = diffDays(lens.today, t.due)
        val c = if (!t.isOpen) C.muted else if (n < 0) C.danger else if (n == 0) accent else C.muted
        val tag = if (d.lunarOn) Lunar.tag(t.due) else null
        val tc = if (tag != null) dayColor(tag.kind) else c
        Bit(buildAnnotatedString {
            append(relDay(t.due, lens.today))
            if (tag != null) withStyle(SpanStyle(color = tc)) { append(" · ${tag.text}") }
        }, Ic.cal, c)
    }
    if (t.remindAt != null && t.isOpen && !t.reminded) Bit(remindLabel(t.remindAt, lens.today), Ic.bell)
    if (t.repeat != null) Bit(t.repeatText.ifEmpty { "重复" }, Ic.repeat)
    if (t.note.isNotBlank()) Bit("备注", Ic.note)
}
