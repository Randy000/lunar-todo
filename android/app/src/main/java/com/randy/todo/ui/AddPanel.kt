package com.randy.todo.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.randy.todo.core.*
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject

/** 加任务：一行字 + 一排小标签。在哪个视图里加，就带上那个视图的条件（跟网页一样）；加完不收，接着加下一条 */
@OptIn(ExperimentalLayoutApi::class)
@Composable fun AddPanel(seed: Adding, lens: Lens, onAdded: (listName: String, hidden: Boolean) -> Unit) {
    val ui = LocalUi.current
    val d = lens.data
    val view = seed.view
    var text by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(seed.title, TextRange(seed.title.length))) }
    var note by rememberSaveable { mutableStateOf(seed.note) }
    var listId by rememberSaveable { mutableStateOf((view as? View.ListOf)?.id ?: d.defaultList?.id ?: "") }
    var myDay by rememberSaveable { mutableStateOf(view == View.MyDay) }
    var due by rememberSaveable { mutableStateOf(if (view == View.Planned || view == View.Open) lens.today else null) }
    var level by rememberSaveable { mutableStateOf(if (view == View.Important) 1 else 0) }
    var remind by rememberSaveable { mutableStateOf<String?>(null) }
    var rule by rememberSaveable { mutableStateOf<String?>(null) }  // JSON：能跟着存下来
    var ruleSay by rememberSaveable { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val keys = LocalSoftwareKeyboardController.current
    LaunchedEffect(lens) { if (ui.engine.state.value.data?.list(listId) == null) listId = d.defaultList?.id ?: "" }  // 打到一半，选着的清单在别处删了：换成默认清单，让人看得见

    fun add() {
        val title = text.text.replace(Regex("\\s+"), " ").trim().take(255)
        if (title.isEmpty()) return
        val f = listOfNotNull("title" to title, if (listId != d.defaultList?.id) "list_id" to listId else null, if (note.isNotBlank()) "note" to note.trimEnd() else null,
            if (myDay) "my_day" to true else null, due?.let { "due" to it }, if (level > 0) "importance" to level else null, remind?.let { "remind_at" to it },
            rule?.let { "repeat" to J.parseToJsonElement(it) })
        ui.engine.edit(Op.CreateTask(newId(), obj(*f.toTypedArray())))
        val dueIn = due?.let { it <= lens.today } ?: (rule != null)  // 只选了重复、没选日期的：头一次是哪天要服务端算，不说
        val seen = when (view) { View.MyDay -> myDay || dueIn; View.Important -> level > 0; View.Planned -> due != null || rule != null; View.Open -> true; is View.ListOf -> listId == view.id }
        text = TextFieldValue(""); note = ""
        myDay = view == View.MyDay; due = if (view == View.Planned || view == View.Open) lens.today else null
        level = if (view == View.Important) 1 else 0; remind = null; rule = null; ruleSay = ""
        onAdded(d.listName(listId), !seen)
    }

    Accent(C.list(lookOf(if (listId.isEmpty()) view else View.ListOf(listId), d).color)) {
        Column(Modifier.fillMaxWidth().shadow(16.dp, RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)).clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)).background(C.raise)
            .tap {}.windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)).padding(top = 10.dp, bottom = 10.dp)) {
            Row(Modifier.padding(start = 18.dp, end = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicTextField(text, { v -> if (v.text.length == text.text.length + 1 && v.text.count { it == '\n' } == 1) add() else text = v.copy(text = v.text.replace('\n', ' ')) },  // 有的键盘回车不走「发送」，直接打进来一个换行
                     Modifier.weight(1f).padding(vertical = 10.dp).focusRequester(focus),
                    textStyle = T.body.copy(color = C.text, fontSize = T.body.fontSize * 1.06f), maxLines = 4, cursorBrush = SolidColor(accent),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send), keyboardActions = KeyboardActions { add() },
                    decorationBox = { inner -> Box { if (text.text.isEmpty()) Txt("添加任务", T.body.copy(fontSize = T.body.fontSize * 1.06f), C.faint); inner() } })
                val ok = text.text.isNotBlank()
                Box(Modifier.padding(start = 8.dp).size(42.dp).clip(CircleShape).background(if (ok) accent else C.line)) { IconBtn(Ic.send, "添加", color = if (ok) Color.White else C.faint, enabled = ok, size = 42.dp) { add() } }
            }
            if (note.isNotBlank()) Txt(note, T.small, C.muted, Modifier.padding(start = 18.dp, end = 18.dp, bottom = 8.dp), maxLines = 3)
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val today = lens.today
                Chip("我的一天", myDay, icon = Ic.sun) { myDay = !myDay }
                Chip(due?.let { relDay(it, today) } ?: "截止日期", due != null, icon = Ic.cal, onClear = { due = null; rule = null; ruleSay = "" }) { ui.dueMenu(due) { due = it; if (it == null) { rule = null; ruleSay = "" } } }
                Chip(remind?.let { remindLabel(it, today) } ?: "提醒我", remind != null, icon = Ic.bell, onClear = { remind = null }) { ui.remindMenu(remind, due) { remind = it } }
                Chip(if (rule != null) ruleSay.ifEmpty { "重复" } else "重复", rule != null, icon = Ic.repeat, onClear = { rule = null; ruleSay = "" }) {
                    ui.repeatMenu(due, rule?.let { J.parseToJsonElement(it) as JsonObject }) { r, say -> rule = r?.toString(); ruleSay = say }
                }
                Chip(listOf("重要性", "重要", "紧急")[level], level > 0, icon = if (level > 0) Ic.starF else Ic.star, color = if (level >= 2) C.danger else accent) { level = (level + 1) % 3 }
                Chip(d.listName(listId).ifEmpty { "任务" }, true, icon = if (listId == d.defaultList?.id) Ic.home else Ic.list) { ui.moveMenu(listId) { listId = it } }
            }
        }
    }
    // 键盘收起来了、还一个字没打：当作不加了（打了字的留着）
    val typing = WindowInsets.isImeVisible
    var typed by remember { mutableStateOf(false) }
    LaunchedEffect(typing) { if (typing) typed = true else if (typed && ui.sheet == null && text.text.isBlank() && ui.adding === seed) ui.adding = null }
    // 一打开就弹键盘；选日期之类的弹层关掉以后再弹回来
    LaunchedEffect(ui.sheet == null) { if (ui.sheet == null) { delay(60); focus.requestFocus(); keys?.show() } }
}
