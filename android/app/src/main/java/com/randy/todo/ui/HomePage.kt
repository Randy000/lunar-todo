package com.randy.todo.ui

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.randy.todo.core.*
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

/** 首页 = 网页的侧栏 */
@Composable fun HomePage(lens: Lens, st: AppState) {
    val ui = LocalUi.current
    val v = LocalView.current
    val d = lens.data
    val c = lens.counts
    Column(Modifier.fillMaxSize().background(C.side).statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(38.dp).clip(CircleShape).background(C.accent), contentAlignment = Alignment.Center) { Txt("待", T.strong, Color.White) }
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Txt("待办", T.strong)
                Txt("Chat ID ${d.me.id}", T.small, C.muted, maxLines = 1)
            }
            IconBtn(Ic.gear, "设置", size = 48.dp) { ui.go(Page.Settings) }
        }
        Row(Modifier.padding(horizontal = 14.dp).fillMaxWidth().height(44.dp).clip(RoundedCornerShape(12.dp)).background(C.row).border(1.dp, C.line, RoundedCornerShape(12.dp)).clickable { ui.go(Page.Search) }.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Ico(Ic.search, 20.dp); Spacer(Modifier.width(8.dp)); Txt("搜索", color = C.muted)
        }
        Spacer(Modifier.height(8.dp))
        Banner(st)
        val lists = d.userLists
        val state = rememberLazyListState()
        var order by remember { mutableStateOf<List<String>?>(null) }
        var dragging by remember { mutableStateOf(false) }
        LaunchedEffect(lens) { if (!dragging) order = null }
        val shown = order?.mapNotNull { d.list(it) } ?: lists
        val drop by rememberUpdatedState<() -> Unit> {   // ⚠️ 经过这里拿最新的 lists，见 ListPage 的 drop
            dragging = false
            val ids = dropped(order, lists.map { it.id })
            if (ids == null) order = null else ui.engine.edit(Op.Reorder("lists", ids))
        }
        val reorder = rememberReorderableLazyListState(state) { from, to ->
            val ids = (order ?: lists.map { it.id }).toMutableList()
            val a = ids.indexOf(from.key); val b = ids.indexOf(to.key)
            if (a >= 0 && b >= 0) { ids.add(b, ids.removeAt(a)); order = ids; v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
        }
        Refresh(Modifier.weight(1f)) {
            LazyColumn(Modifier.fillMaxSize(), state, contentPadding = PaddingValues(horizontal = 10.dp)) {
                items(View.SMART, key = { it.key }) { s ->
                    val n = when (s) { View.MyDay -> c.myday; View.Open -> c.open; View.Important -> c.important; else -> c.planned }
                    Nav(lookOf(s, d), n, late = s == View.Open && c.overdue > 0) { ui.go(Page.Tasks(s)) }
                }
                d.defaultList?.let { l -> item(l.id) { Nav(lookOf(View.ListOf(l.id), d), c.lists[l.id] ?: 0) { ui.go(Page.Tasks(View.ListOf(l.id))) } } }
                if (lists.isNotEmpty()) item("sep") { Line(Modifier.padding(horizontal = 8.dp, vertical = 8.dp)) }
                items(shown, key = { it.id }) { l ->
                    ReorderableItem(reorder, l.id) { lifted ->   // 长按拖动排序
                        Nav(lookOf(View.ListOf(l.id), d), c.lists[l.id] ?: 0, lifted = lifted, modifier = Modifier.longPressDraggableHandle(
                            onDragStarted = { dragging = true; v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) },
                            onDragStopped = { drop() })) { ui.go(Page.Tasks(View.ListOf(l.id))) }
                    }
                }
            }
        }
        Row(Modifier.navigationBarsPadding().padding(horizontal = 10.dp, vertical = 6.dp).fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(onClick = ui::newList).padding(horizontal = 12.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
            Ico(Ic.plus, 22.dp, C.accent); Spacer(Modifier.width(14.dp)); Txt("新建清单", color = C.accent)
        }
    }
}

@Composable private fun Nav(look: ViewLook, n: Int, modifier: Modifier = Modifier, late: Boolean = false, lifted: Boolean = false, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Row(Modifier.fillMaxWidth().then(if (lifted) Modifier.shadow(8.dp, shape).background(C.row, shape) else Modifier).clip(shape).clickable(onClick = onClick).then(modifier)
        .defaultMinSize(minHeight = 50.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(24.dp), contentAlignment = Alignment.Center) { if (look.emoji.isNotEmpty()) Txt(look.emoji, T.body, maxLines = 1) else Ico(look.icon, 22.dp, C.list(look.color)) }
        Txt(look.name, modifier = Modifier.weight(1f).padding(start = 14.dp), maxLines = 1)
        if (n > 0) Txt("$n", T.small.copy(fontSize = T.small.fontSize * 1.08f, fontWeight = if (late) FontWeight.SemiBold else FontWeight.Normal), if (late) C.danger else C.muted)
    }
}

@Composable fun SearchPage(lens: Lens) {
    val ui = LocalUi.current
    var q by rememberSaveable { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val fm = LocalFocusManager.current
    Column(Modifier.fillMaxSize().background(C.bg).statusBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 6.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconBtn(Ic.back, "返回", onClick = ui::back)
            BasicTextField(q, { q = it.take(100) }, Modifier.weight(1f).padding(start = 4.dp).focusRequester(focus), textStyle = T.body.copy(color = C.text), singleLine = true, cursorBrush = SolidColor(C.accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions { fm.clearFocus() },
                decorationBox = { inner ->
                    Row(Modifier.height(44.dp).clip(RoundedCornerShape(12.dp)).background(C.row).border(1.dp, C.line, RoundedCornerShape(12.dp)).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Ico(Ic.search, 20.dp); Spacer(Modifier.width(8.dp))
                        Box(Modifier.weight(1f)) { if (q.isEmpty()) Txt("搜索任务、步骤、备注", color = C.faint, maxLines = 1); inner() }
                        if (q.isNotEmpty()) IconBtn(Ic.x, "清空", size = 40.dp, ico = 18.dp) { q = ""; focus.requestFocus() }
                    }
                })
        }
        val r = remember(lens, q) { lens.search(q) }
        val groups = remember(r) { (r.open + r.done).groupBy { it.listId } }
        val state = rememberLazyListState()
        StayOnTop(state, q, always = true)
        LazyColumn(Modifier.fillMaxSize(), state, contentPadding = PaddingValues(start = 10.dp, end = 10.dp, bottom = 24.dp)) {
            if (q.isBlank()) item { Hint("搜索", "任务标题、步骤、备注都会搜。") }
            else if (groups.isEmpty()) item { Hint("没找到「${q.trim()}」", "换个词试试。") }
            for ((lid, ts) in groups) {
                item("h:$lid") { GroupHead(lens.data.listName(lid), "", ts.size, C.text) }
                items(ts, key = { it.id }) { TaskRow(it, lens, null) }
            }
        }
    }
    LaunchedEffect(Unit) { if (q.isEmpty()) focus.requestFocus() }
}

@Composable private fun Hint(b: String, s: String) = Column(Modifier.fillMaxWidth().padding(top = 56.dp), horizontalAlignment = Alignment.CenterHorizontally) {
    Txt(b, T.strong); Txt(s, T.small.copy(fontSize = T.small.fontSize * 1.08f), C.muted, Modifier.padding(top = 6.dp), align = TextAlign.Center)
}
