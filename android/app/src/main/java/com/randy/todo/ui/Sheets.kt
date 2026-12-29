package com.randy.todo.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.randy.todo.core.TodoList
import kotlinx.coroutines.launch

/** 关掉弹层再干活：活里又开了新的弹层，就直接换内容，不关 */
val LocalDone = staticCompositionLocalOf<(() -> Unit) -> Unit> { { it() } }

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun SheetHost(ui: Ui) {
    val cur = ui.sheet ?: return
    val st = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    // 上一个还在往下收，又来了新的（推迟到明天：问到排法才弹）：拉回来。不拉的话新的这个看不见，却挡着整个屏幕。
    // 头一次打开不归这管（还没量出高度，hasExpandedState = false）
    LaunchedEffect(cur) { if (st.hasExpandedState && st.targetValue == SheetValue.Hidden) st.show() }
    val scope = rememberCoroutineScope()
    val done: (() -> Unit) -> Unit = { act ->
        val before = ui.sheet
        act()
        if (ui.sheet === before) scope.launch { st.hide(); if (ui.sheet === before) ui.sheet = null }
    }
    // 条目多的（挑几条、建议、自定义重复）会撑满一屏：顶多到状态栏下沿，不然把手和标题钻到状态栏底下，被时间、图标盖住
    val bar = WindowInsets.statusBars
    ModalBottomSheet(onDismissRequest = { ui.sheet = null }, sheetState = st, containerColor = C.raise, contentColor = C.text, sheetMaxWidth = 560.dp,
        contentWindowInsets = { WindowInsets(0) }, scrimColor = Color.Black.copy(alpha = if (C.dark) .55f else .38f),
        dragHandle = { Box(Modifier.padding(top = 10.dp, bottom = 8.dp).size(34.dp, 4.dp).clip(CircleShape).background(C.line)) }) {
        CompositionLocalProvider(LocalUi provides ui, LocalDone provides done) {
            Accent(if (cur.tint != null) C.list(cur.tint) else C.accent) { Column(Modifier.below(bar).padding(horizontal = 10.dp).navigationBarsPadding().padding(bottom = 10.dp)) { with(cur) { body() } } }
        }
    }
}

/** 弹层底边贴着屏幕底，内容拿到的最高就是一直到屏幕顶：扣掉 [bar] 那截，撑满时停在它下沿 */
private fun Modifier.below(bar: WindowInsets) = layout { m, c ->
    val p = m.measure(if (c.hasBoundedHeight) c.copy(maxHeight = (c.maxHeight - bar.getTop(this)).coerceAtLeast(c.minHeight)) else c)
    layout(p.width, p.height) { p.place(0, 0) }
}

@Composable fun MenuSheet(title: String, items: List<Ui.MenuItem?>) {
    val done = LocalDone.current
    SheetTitle(title)
    Column(Modifier.heightIn(max = 620.dp).verticalScroll(rememberScrollState())) {
        for (m in items) {
            if (m == null) Line(Modifier.padding(horizontal = 6.dp, vertical = 5.dp))
            else MenuRow(m.label, m.icon, m.sub, m.hint, m.tick, m.danger, m.emoji) { done(m.onClick) }
        }
    }
}

@Composable fun ColorSheet(list: TodoList) {
    val ui = LocalUi.current
    val done = LocalDone.current
    SheetTitle("主题颜色")
    @OptIn(ExperimentalLayoutApi::class)
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (c in LIST_COLORS) Box(Modifier.size(52.dp).clip(CircleShape).clickable { done { ui.patchList(list.id, "color" to c) } }.semantics { contentDescription = COLOR_NAMES.getValue(c) }, contentAlignment = Alignment.Center) {
            Box(Modifier.size(32.dp).clip(CircleShape).background(C.list(c)), contentAlignment = Alignment.Center) { if (list.color.ifEmpty { "blue" } == c) Ico(Ic.check, 20.dp, Color.White) }
        }
    }
}

class PickRow(val id: String, val title: String, val sub: String, val urgent: Boolean)

/** 挑几条（批量完成、推迟到明天）：默认都不勾 */
@Composable fun ColumnScope.PickSheet(title: String, rows: List<PickRow>, ok: (Int) -> String, onOk: (List<String>) -> Unit) {
    val done = LocalDone.current
    val on = remember { mutableStateMapOf<String, Boolean>() }
    val n = rows.count { on[it.id] == true }
    SheetTitle(title)
    LazyColumn(Modifier.weight(1f, fill = false)) {
        items(rows, key = { it.id }) { r ->
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { on[r.id] = on[r.id] != true }.defaultMinSize(minHeight = 54.dp).padding(end = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Check(on[r.id] == true, r.title) { on[r.id] = on[r.id] != true }
                Column(Modifier.weight(1f).padding(vertical = 7.dp)) {
                    Txt(r.title, color = if (r.urgent) C.danger else C.text)
                    if (r.sub.isNotEmpty()) Txt(r.sub, T.small, C.muted, Modifier.padding(top = 1.dp))
                }
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(top = 10.dp, start = 2.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        val all = n == rows.size
        Box(Modifier.clip(RoundedCornerShape(10.dp)).clickable { rows.forEach { on[it.id] = !all } }.padding(horizontal = 12.dp, vertical = 12.dp)) { Txt(if (all) "全不选" else "全选", T.strong.copy(fontSize = T.small.fontSize * 1.16f), C.accent) }
        Spacer(Modifier.weight(1f))
        Btn(ok(n), primary = true, enabled = n > 0) { done { onOk(rows.map { it.id }.filter { on[it] == true }) } }
    }
}

@Composable fun AskHost(ui: Ui) {
    val shape = RoundedCornerShape(20.dp)
    when (val a = ui.ask) {
        null -> Unit
        is Ask.Confirm -> AlertDialog(onDismissRequest = { ui.ask = null }, shape = shape, containerColor = C.raise,
            title = { Txt(a.title, T.head) }, text = { Txt(a.text, color = C.muted) },
            confirmButton = { Btn(a.ok, danger = true) { ui.ask = null; a.onOk() } }, dismissButton = { Btn("取消") { ui.ask = null } })
        is Ask.Info -> AlertDialog(onDismissRequest = { ui.ask = null }, shape = shape, containerColor = C.raise, title = { Txt(a.title, T.head) },
            text = { LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) { items(a.lines) { (x, y) -> Column { Txt(x); Txt(y, T.small, C.muted) } } } },
            confirmButton = { Btn(a.ok, primary = true) { ui.ask = null; a.onOk() } })
        is Ask.Prompt -> {
            var v by remember(a) { mutableStateOf(TextFieldValue(a.value, TextRange(0, a.value.length))) }
            val focus = remember { FocusRequester() }
            val go = { val s = v.text.replace(Regex("\\s+"), " ").trim(); if (s.isNotEmpty()) { ui.ask = null; a.onOk(s) } }
            AlertDialog(onDismissRequest = { ui.ask = null }, shape = shape, containerColor = C.raise, title = { Txt(a.title, T.head) },
                text = { Field(v, { if (it.text.length <= a.max) v = it }, a.hint, Modifier.focusRequester(focus), ImeAction.Done, go) },
                confirmButton = { Btn(a.ok, primary = true, enabled = v.text.isNotBlank(), onClick = go) }, dismissButton = { Btn("取消") { ui.ask = null } })
            LaunchedEffect(a) { focus.requestFocus() }
        }
    }
}

/** 带框的单行输入 */
@Composable fun Field(value: TextFieldValue, onChange: (TextFieldValue) -> Unit, hint: String, modifier: Modifier = Modifier, action: ImeAction = ImeAction.Done, onAction: () -> Unit = {},
                      options: KeyboardOptions = KeyboardOptions.Default) {
    BasicTextField(value, onChange, modifier.fillMaxWidth(), textStyle = T.body.copy(color = C.text), singleLine = true, cursorBrush = SolidColor(C.accent),
        keyboardOptions = options.copy(imeAction = action), keyboardActions = KeyboardActions { onAction() },
        decorationBox = { inner ->
            Box(Modifier.clip(RoundedCornerShape(12.dp)).background(C.bg).border(1.dp, C.line, RoundedCornerShape(12.dp)).defaultMinSize(minHeight = 48.dp).padding(horizontal = 14.dp), contentAlignment = Alignment.CenterStart) {
                if (value.text.isEmpty()) Txt(hint, color = C.faint, maxLines = 1)
                inner()
            }
        })
}

@Composable fun ToastHost(ui: Ui, modifier: Modifier = Modifier) = SnackbarHost(ui.toasts, modifier) { d ->
    val bg = if (C.dark) Color(0xFF343A44) else Color(0xFF1F2328)
    Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp).shadow(6.dp, RoundedCornerShape(14.dp)).background(bg).defaultMinSize(minHeight = 48.dp).padding(start = 16.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Txt(d.visuals.message, T.small.copy(fontSize = T.small.fontSize * 1.1f), Color.White, Modifier.weight(1f, fill = false).padding(vertical = 10.dp))
        d.visuals.actionLabel?.let { Box(Modifier.padding(start = 6.dp).clip(RoundedCornerShape(10.dp)).clickable { d.performAction() }.padding(horizontal = 14.dp, vertical = 11.dp)) { Txt(it, T.strong.copy(fontSize = T.small.fontSize * 1.1f, fontWeight = FontWeight.Bold), Color(0xFF8AB4FF)) } }
            ?: Spacer(Modifier.width(10.dp))
    }
}
