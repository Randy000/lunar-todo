package com.randy.todo.ui

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.randy.todo.core.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import sh.calvin.reorderable.ReorderableColumn

/** 一块正在打的字：攒一下再存；失焦、离开、切到后台立刻存。打字的时候别处同步过来的不盖它，光标离开了再换上 */
@Stable
private class Draft(initial: String) {
    var field by mutableStateOf(TextFieldValue(initial))
    var saved = initial  // 存过的最后一份
    var seen = initial   // 上次看到的、任务上的那份
    var focused by mutableStateOf(false)
    lateinit var commit: (String) -> Unit
    fun flush() { val s = field.text; if (s != saved) { saved = s; commit(s) } }
    fun focus(on: Boolean) { if (focused && !on) flush(); focused = on }

    /** 只有一行的（标题、步骤）：回车 = 打完了，粘进来的换行变空格 */
    fun line(v: TextFieldValue, done: () -> Unit) {
        if ('\n' in v.text && v.text.length == field.text.length + 1) { if (focused) done(); return }
        if (v.text.length <= 255) field = v.copy(text = v.text.replace('\n', ' '))
    }
}

@Composable private fun rememberDraft(id: String, value: String, wait: Long, blankOk: Boolean = false, commit: (String) -> Unit): Draft {
    val d = remember(id) { Draft(value) }
    val save by rememberUpdatedState(commit)
    d.commit = { save(it) }
    // ⚠️ 别挪进 onFocusChanged：失焦以后输入框还会拿旧字回调一次，当场换上的会被盖回去、离开时当成改动发出去
    LaunchedEffect(value, d.focused) {
        if (d.focused) return@LaunchedEffect
        val empty = !blankOk && d.field.text.isBlank()  // 标题、步骤清空了不算数
        if (value == d.seen && !empty) return@LaunchedEffect
        d.seen = value
        if (empty || d.field.text == d.saved) { d.field = TextFieldValue(value); d.saved = value }
    }
    LaunchedEffect(d.field.text) { if (d.field.text != d.saved) { delay(if (d.field.composition != null) wait * 4 else wait); d.flush() } }  // 拼音还没选字：多等会儿，别把「ni hao」存上去
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { d.flush() }
    DisposableEffect(d) { onDispose { d.flush() } }
    return d
}

/** 让光标离开。晚一帧：在输入框的回调里当场收，焦点事件一层套一层，「离开了」会收不到 */
@Composable private fun rememberLeave(): () -> Unit {
    val fm = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    return { scope.launch { withFrameNanos {}; fm.clearFocus() } }
}

@Composable private fun Card(content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Column(Modifier.padding(bottom = 10.dp).fillMaxWidth().shadow(if (C.dark) 0.dp else 1.dp, shape).clip(shape).background(C.row), content = content)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable fun DetailPage(id: String, lens: Lens) {
    val ui = LocalUi.current
    val t = lens.data.tasks[id]
    if (t == null) { LaunchedEffect(Unit) { if (ui.page == Page.Detail(id)) ui.back() }; return }  // 在别处删了
    val list = lens.data.list(t.listId)
    Accent(C.list(list?.color)) {
        Column(Modifier.fillMaxSize().background(C.bg).statusBarsPadding().imePadding()) {
            Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconBtn(Ic.back, "返回", color = accent, onClick = ui::back)
                Txt(lens.data.listName(t.listId), T.strong, accent, Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).tap(ui::back).padding(vertical = 8.dp), maxLines = 1)
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 6.dp)) {
                Card { TitleRow(t); Steps(t) }
                Card { Rows(t, lens) }
                Card { PropRow(Ic.list, lens.data.listName(t.listId), tail = { Ico(Ic.down, 18.dp, C.faint, Modifier.padding(end = 8.dp)) }) { ui.moveMenu(t.listId) { if (it != t.listId) ui.patch(id, "list_id" to it) } } }
                Card { Note(t) }
                Spacer(Modifier.height(12.dp))
            }
            if (WindowInsets.isImeVisible) return@Column
            Line()
            Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.width(44.dp))
                val at = { s: Long -> relDay(dateAt(s, lens.data.zone), lens.today) }
                Txt(if (t.completedAt != null) "完成于 ${at(t.completedAt)}" else "创建于 ${at(t.createdAt)}", T.small, C.muted, Modifier.weight(1f), align = TextAlign.Center)
                IconBtn(Ic.trash, "删除任务") { ui.deleteTask(t) { ui.back() } }
            }
        }
    }
}

@Composable private fun TitleRow(t: Task) {
    val ui = LocalUi.current
    val leave = rememberLeave()
    val on = !t.isOpen || ui.checking.containsKey(t.id)
    val d = rememberDraft(t.id, t.title, 700) { s -> s.replace(Regex("\\s*\\n\\s*"), " ").trim().let { if (it.isNotEmpty() && it != t.title && ui.has(t.id)) ui.patch(t.id, "title" to it) } }
    Row(Modifier.padding(start = 2.dp, end = 2.dp, top = 6.dp, bottom = 2.dp), verticalAlignment = Alignment.Top) {
        Check(on, if (on) "标记为未完成" else "标记为已完成") { ui.toggleDone(t) }
        BasicTextField(d.field, { v -> d.line(v, leave) }, Modifier.weight(1f).padding(top = 10.dp, bottom = 8.dp).onFocusChanged { d.focus(it.isFocused) }, textStyle = T.head.copy(color = if (on) C.muted else if (t.urgent) C.danger else C.text, textDecoration = if (on) TextDecoration.LineThrough else null), cursorBrush = SolidColor(accent),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions { leave() })
        Star(t.importance) { ui.patch(t.id, "importance" to if (t.importance > 0) 0 else 1) }
    }
}

// ---------- 步骤 ----------

@Composable private fun Steps(t: Task) {
    val ui = LocalUi.current
    val v = LocalView.current
    val leave = rememberLeave()
    val steps = remember(t.steps) { t.sortedSteps() }
    Column(Modifier.padding(start = 4.dp, end = 4.dp, bottom = 6.dp)) {
        ReorderableColumn(steps, onSettle = { from, to ->
            val ids = steps.map { it.id }.toMutableList().apply { add(to, removeAt(from)) }
            ui.engine.edit(Op.Reorder("steps", ids, t.id))
        }, onMove = { v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }) { _, s, lifted ->
            key(s.id) {
                Row(Modifier.fillMaxWidth().then(if (lifted) Modifier.shadow(6.dp, RoundedCornerShape(8.dp)).background(C.row, RoundedCornerShape(8.dp)) else Modifier).defaultMinSize(minHeight = 44.dp), verticalAlignment = Alignment.CenterVertically) {
                    Check(s.done, "完成这一步", ring = 18.dp, touch = 42.dp) { ui.engine.edit(Op.PatchStep(t.id, s.id, obj("done" to !s.done))) }
                    val d = rememberDraft(s.id, s.title, 900) { x -> x.trim().let { if (it.isNotEmpty() && it != s.title && ui.has(t.id, s.id)) ui.engine.edit(Op.PatchStep(t.id, s.id, obj("title" to it))) } }
                    BasicTextField(d.field, { v -> d.line(v, leave) }, Modifier.weight(1f).padding(vertical = 9.dp).onFocusChanged { d.focus(it.isFocused) }, textStyle = T.body.copy(color = if (s.done) C.muted else C.text, textDecoration = if (s.done) TextDecoration.LineThrough else null), cursorBrush = SolidColor(accent),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions { leave() })
                    if (steps.size > 1) Box(Modifier.draggableHandle(onDragStarted = { v.performHapticFeedback(HapticFeedbackConstants.GESTURE_START) }).padding(horizontal = 9.dp, vertical = 13.dp)) { Ico(Ic.grip, 16.dp, C.faint) }
                    IconBtn(Ic.x, "删除这一步", color = C.faint, size = 40.dp, ico = 18.dp) { ui.engine.edit(Op.DeleteStep(t.id, s.id)) }
                }
            }
        }
        var add by remember(t.id) { mutableStateOf("") }
        val go = { val s = add.trim(); if (s.isNotEmpty()) { ui.engine.edit(Op.AddStep(t.id, newId(), s.take(255))); add = "" } else leave() }
        Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = 44.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(42.dp), contentAlignment = Alignment.Center) { Ico(Ic.plus, 20.dp, accent) }
            BasicTextField(add, { add = it }, Modifier.weight(1f).padding(vertical = 9.dp), textStyle = T.body.copy(color = C.text), singleLine = true, cursorBrush = SolidColor(accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions { go() },
                decorationBox = { inner -> Box { if (add.isEmpty()) Txt(if (steps.isEmpty()) "添加步骤" else "下一步", color = accent); inner() } })
            if (add.isNotBlank()) IconBtn(Ic.check, "加上这一步", color = accent, onClick = go)
        }
    }
}

// ---------- 我的一天 / 推迟 / 提醒 / 截止 / 重复 / 重要性 ----------

@Composable private fun PropRow(icon: ImageVector, label: String, sub: String = "", set: Boolean = false, late: Boolean = false, onClear: (() -> Unit)? = null, tail: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    val c = if (late) C.danger else if (set) accent else C.muted
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).defaultMinSize(minHeight = 54.dp).padding(start = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Ico(icon, color = c); Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) { Txt(label, T.body.copy(fontWeight = if (set) FontWeight.Medium else FontWeight.Normal), c); if (sub.isNotEmpty()) Txt(sub, T.small, C.muted, Modifier.padding(top = 1.dp)) }
        tail?.invoke()
        if (set && onClear != null) IconBtn(Ic.x, "清除", color = C.faint, ico = 18.dp, onClick = onClear)
    }
}

@Composable private fun Rows(t: Task, lens: Lens) {
    val ui = LocalUi.current
    val today = lens.today
    val pinned = lens.pinnedMyDay(t)
    if (!pinned && lens.dueMyDay(t)) PropRow(Ic.sun, "在「我的一天」里", "截止日到了，自动显示") {}  // 没有可加 / 可移出的
    else PropRow(Ic.sun, if (pinned) "已添加到「我的一天」" else "添加到「我的一天」", set = pinned, onClear = { ui.patch(t.id, "my_day" to false) }) { ui.patch(t.id, "my_day" to !pinned) }
    Line()
    if (lens.isOverdue(t)) { PropRow(Ic.later, "推迟到今天", ui.dayTag("today")) { ui.askPostpone(listOf(t.id), to = "today") }; Line() }
    if (lens.canPostpone(t)) { PropRow(Ic.later, "推迟到明天", ui.dayTag("tomorrow")) { ui.askPostpone(listOf(t.id)) }; Line() }

    val past = t.remindAt != null && (t.reminded || t.remindAt <= minuteAt(System.currentTimeMillis() / 1000, lens.data.zone))
    PropRow(Ic.bell, t.remindAt?.let { "在 ${relDay(it.substring(0, 10), today)} ${it.substring(11)} 提醒" } ?: "提醒我",
        if (t.remindAt == null) "" else if (past) "已过提醒时间" else if (ui.app.reminders.on) "到点在这台手机上提醒" else "这台手机没开到点提醒",
        set = t.remindAt != null, onClear = { ui.patch(t.id, "remind_at" to null) }) { ui.remindMenu(t.remindAt, t.due) { ui.patch(t.id, "remind_at" to it) } }
    Line()

    val late = lens.isOverdue(t)
    PropRow(Ic.cal, t.due?.let { "${relDay(it, today)}截止" } ?: "添加截止日期", t.due?.let { d ->
        val x = Lunar.info(d)
        listOf(if ("周" in relDay(d, today)) "" else wdName(d), if (lens.data.lunarOn) "农历${x.text}" else "", x.fest, x.term).filter { it.isNotEmpty() }.joinToString(" · ")
    } ?: "", set = t.due != null, late = late, onClear = { ui.patch(t.id, "due" to null) }) { ui.dueMenu(t.due) { ui.patch(t.id, "due" to it) } }
    Line()
    PropRow(Ic.repeat, if (t.repeat != null) t.repeatText.ifEmpty { "重复" } else "重复", set = t.repeat != null, onClear = { ui.patch(t.id, "repeat" to null) }) {
        ui.repeatMenu(t.due, t.repeat) { rule, say -> ui.patch(t.id, "repeat" to rule, hint = say) }
    }
    Line()
    // 重要性三档直接点：放在最后一行
    val lv = t.importance
    val c = if (lv >= 2) C.danger else if (lv > 0) accent else C.muted
    Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = 56.dp).padding(start = 14.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Ico(if (lv > 0) Ic.starF else Ic.star, color = c); Spacer(Modifier.width(14.dp))
        Txt("重要性", color = c, modifier = Modifier.weight(1f), maxLines = 1)
        Seg(listOf(0 to "普通", 1 to "重要", 2 to "紧急"), lv, red = 2) { if (it != lv) ui.patch(t.id, "importance" to it) }
    }
    // 「我的一天」的时段，也放最后、直接点：点亮着的那个 = 放回「没安排」
    if (!t.isOpen || !lens.inMyDay(t)) return
    Line()
    val part = lens.partOf(t)
    val pc = if (part.isEmpty()) C.muted else accent
    Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = 56.dp).padding(start = 14.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Ico(Ic.clock, color = pc); Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Txt("时段", color = pc, maxLines = 1)
            if (t.dayPart == null && part.isNotEmpty()) Txt("按提醒", T.small, C.muted, maxLines = 1)
        }
        // 四档挤一行：字放大了按钮本来就宽，边上少留点，360dp 宽 + 1.3 倍字号也不截「时段」
        Seg(PARTS.drop(1), part, pad = if (LocalDensity.current.fontScale > 1.15f) 6.dp else 10.dp) { ui.patch(t.id, "day_part" to lens.partValue(t, if (it == part) "" else it)) }
    }
}

@Composable private fun Note(t: Task) {
    val ui = LocalUi.current
    val d = rememberDraft(t.id, t.note, 800, blankOk = true) { if (it != t.note && ui.has(t.id)) ui.patch(t.id, "note" to it.trimEnd()) }
    BasicTextField(d.field, { if (it.text.length <= 20000) d.field = it }, Modifier.fillMaxWidth().defaultMinSize(minHeight = 120.dp).padding(horizontal = 14.dp, vertical = 12.dp).onFocusChanged { d.focus(it.isFocused) }, textStyle = T.body.copy(color = C.text), cursorBrush = SolidColor(accent),
        decorationBox = { inner -> Box(Modifier.fillMaxWidth()) { if (d.field.text.isEmpty()) Txt("添加备注", color = C.faint); inner() } })
}
