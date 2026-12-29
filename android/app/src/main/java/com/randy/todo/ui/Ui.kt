package com.randy.todo.ui

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.toMutableStateList
import com.randy.todo.App
import com.randy.todo.core.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.IOException

val LocalUi = staticCompositionLocalOf<Ui> { error("没有 Ui") }

/** 一页。key 存得下来：被系统回收再打开还在原来那页 */
sealed class Page(val key: String) {
    data object Home : Page("home")
    data object Search : Page("search")
    data object Settings : Page("settings")
    data object Phone : Page("phone")
    data class Tasks(val view: View) : Page("view:${view.key}")
    data class Detail(val id: String) : Page("task:$id")

    companion object {
        fun of(key: String): Page = when {
            key.startsWith("view:") -> View.of(key.substring(5))?.let(::Tasks) ?: Home
            key.startsWith("task:") -> Detail(key.substring(5))
            else -> listOf(Home, Search, Settings, Phone).firstOrNull { it.key == key } ?: Home
        }
    }
}

/** 从下往上的弹层（菜单、日历、挑几条……），一次一个 */
class Sheet(val tint: String? = null, val body: @Composable ColumnScope.() -> Unit)
/** 中间的对话框 */
sealed interface Ask {
    class Confirm(val title: String, val text: String, val ok: String, val onOk: () -> Unit) : Ask
    class Prompt(val title: String, val value: String, val hint: String, val ok: String, val max: Int, val onOk: (String) -> Unit) : Ask
    class Info(val title: String, val lines: List<Pair<String, String>>, val ok: String, val onOk: () -> Unit) : Ask
}

/** 底部加任务的面板：seed = 打开时先填上的字（别的 app 分享进来的） */
class Adding(val view: View, val title: String = "", val note: String = "")

/** 界面上的状态 + 点了以后干什么。规则、数据都不在这（core/），这里只管问什么、说什么 */
@Stable
class Ui(val app: App, private val scope: CoroutineScope, pages: List<String>, private val buzz: (Int) -> Unit) {
    val engine: Engine = app.engine
    val stack = pages.map(Page::of).toMutableStateList()
    var sheet by mutableStateOf<Sheet?>(null)
    var ask by mutableStateOf<Ask?>(null)
    var adding by mutableStateOf<Adding?>(null)
    val toasts = SnackbarHostState()
    /** 勾上了、还没提交：让人看一眼勾画完再走 */
    val checking = mutableStateMapOf<String, Job>()

    // ---------- 翻页 ----------
    val page get() = stack.last()
    fun go(p: Page) { if (page != p) stack.add(p) }
    fun back() { if (stack.size > 1) stack.removeAt(stack.size - 1) }
    /** 从通知 / 小组件 / 快捷方式进来：底下垫着首页 */
    fun jump(vararg p: Page) { sheet = null; ask = null; adding = null; stack.clear(); stack.add(Page.Home); stack.addAll(p) }

    // ---------- 提示 ----------
    private var toasting: Job? = null
    fun toast(msg: String, action: String? = null, onAction: () -> Unit = {}) {
        toasting?.cancel()
        toasting = scope.launch {
            val r = withTimeoutOrNull(if (action != null) 5000L else 3200L) { toasts.showSnackbar(msg, action, duration = SnackbarDuration.Indefinite) }
            if (r == SnackbarResult.ActionPerformed) onAction()
        }
    }

    val lens: Lens? get() = app.lens()
    private val today get() = engine.state.value.today
    private fun task(id: String) = engine.state.value.data?.tasks?.get(id)
    /** 这条任务（这一步）还在不在。输入框离开画面时会把打到一半的字存一下，刚被删掉的就别存了：服务端会说「找不到」，变成一条「没存上」 */
    fun has(id: String, step: String? = null) = task(id)?.let { t -> step == null || t.steps.any { it.id == step } } == true
    fun patch(id: String, vararg f: Pair<String, Any?>, hint: String = "") = engine.edit(Op.PatchTask(id, obj(*f), hint))
    fun settings(vararg f: Pair<String, Any?>) = engine.edit(Op.Settings(obj(*f)))
    private fun dateTag(d: String) = "${relDay(d, today)}（${Lunar.tag(d).text}）"
    private fun str(e: JsonElement?, k: String) = ((e as? JsonObject)?.get(k) as? JsonPrimitive)?.contentOrNull

    // ---------- 完成 ----------
    fun ding() { if (engine.state.value.data?.soundOn == true) scope.launch(Dispatchers.IO) { Ding.play() } }

    fun toggleDone(t: Task) {
        if (!t.isOpen) { buzz(HapticFeedbackConstants.CLOCK_TICK); patch(t.id, "completed" to false); return }
        checking.remove(t.id)?.let { it.cancel(); return }  // 马上又点了一下：不勾了
        ding()
        buzz(HapticFeedbackConstants.CONFIRM)
        checking[t.id] = app.scope.launch(Dispatchers.Main) {   // 用 app 的协程域：勾完立刻退出去也要存上
            delay(260)
            checking.remove(t.id)
            val out = patch(t.id, "completed" to true)
            val undo = { patch(t.id, "completed" to false); Unit }
            toast("已完成「${t.title.short()}」", "撤销", undo)
            if (t.repeat == null) return@launch
            val r = withTimeoutOrNull(4000) { out.await() }
            val next = ((r as? Outcome.Ok)?.json as? JsonObject)?.get("created")
            if (next != null && next !is JsonNull) str(next, "due")?.let { toast("下一次：${dateTag(it)}", "撤销", undo) }
            else if (r == null) toast("已完成，联网后再排下一次", "撤销", undo)
        }
    }

    /** 批量完成：默认不勾（完成不像推迟，误勾了要一条条找回来），只完成勾上的 */
    fun completeMany(ids: List<String>) = pick("批量完成", ids, { if (it > 0) "完成 $it 条" else "完成" }) { picked ->
        val open = picked.filter { task(it)?.isOpen == true }
        if (open.isEmpty()) return@pick
        ding()
        buzz(HapticFeedbackConstants.CONFIRM)
        val rep = open.count { task(it)?.repeat != null }
        open.forEach { patch(it, "completed" to true) }
        toast("已完成 ${open.size} 条${if (rep > 0) "，$rep 条重复任务会排下一次" else ""}", "撤销") { open.forEach { patch(it, "completed" to false) } }
    }

    private fun pick(title: String, ids: List<String>, ok: (Int) -> String, onOk: (List<String>) -> Unit) {
        val d = engine.state.value.data ?: return
        val rows = ids.mapNotNull { d.tasks[it] }.filter { it.isOpen }
        if (rows.isEmpty()) return
        sheet = Sheet { PickSheet(title, rows.map { t -> PickRow(t.id, t.title, listOf(d.listName(t.listId), t.due?.let { "${relDay(it, today)}到期" } ?: "", t.repeatText).filter { it.isNotEmpty() }.joinToString(" · "), t.urgent) }, ok, onOk) }
    }

    // ---------- 推迟到明天 / 今天（照 actions.js 的 askPostpone） ----------
    private fun dayOf(to: String) = if (to == "today") today else addDays(today, 1)
    private fun dayName(to: String) = if (to == "today") "今天" else "明天"
    fun dayTag(to: String) = dayOf(to).let { "${wdName(it)} · ${Lunar.tag(it).text}" }
    private fun postponable(ids: List<String>, to: String): List<String> = lens?.let { l -> ids.filter { id -> task(id)?.let { if (to == "today") l.isOverdue(it) else l.canPostpone(it) } == true } } ?: emptyList()

    /** 挑几条推迟到明天（默认不勾）：晚上收尾用 */
    fun postponeMany(ids: List<String>) = pick("推迟到明天（${dayTag("tomorrow")}）", postponable(ids, "tomorrow"), { if (it > 0) "推迟 $it 条" else "推迟" }) { askPostpone(it, bulk = true) }

    /** 先问再推：要挪截止日期的重复任务，两种排法（重复日期不变 / 按推迟的日期重算）排出来不一样才问。排成什么样只在服务端算 */
    fun askPostpone(all: List<String>, to: String = "tomorrow", bulk: Boolean = false) {
        val ids = postponable(all, to)
        val l = lens ?: return
        if (ids.isEmpty()) return
        val rep = ids.filter { id -> task(id)!!.let { it.repeat != null && (to == "today" || l.postponeMovesDue(it)) } }
        if (rep.isEmpty()) return postpone(ids, "keep", to)
        scope.launch {
            val ps = try { withTimeoutOrNull(6000) { engine.previewPostpone(rep, to) } } catch (e: IOException) { null } catch (e: Refused) { toast(e.message!!); return@launch }
            if (ps == null) return@launch postpone(ids, "keep", to, "；没连上网，重复日期照旧")  // 问不了服务端怎么重算
            val diff = rep.filter { ps[it]?.shift != null && task(it) != null }
            if (diff.isEmpty()) return@launch postpone(ids, "keep", to)
            fun next(v: PostponeView) = v.next.firstOrNull()?.let { "下次 ${relDay(it, today)}" } ?: "以后没有了"
            val keep: String; val shift: String
            if (diff.size == 1) {
                val p = ps.getValue(diff[0])
                val who = if (bulk) "${task(diff[0])!!.title}：" else ""
                keep = "$who${p.keep!!.text}，${next(p.keep)}"
                shift = who + (if (p.shift!!.text != p.keep.text) "改成${p.shift.text}，" else "") + next(p.shift)
            } else {
                val who = diff.take(2).joinToString("、") { task(it)!!.title.short() } + if (diff.size > 2) " 等 ${diff.size} 条" else ""
                keep = "$who：以后照旧"; shift = "$who：以后从${dayName(to)}起算"
            }
            val head = if (bulk) (if (to == "today") "逾期的 ${ids.size} 条" else "${ids.size} 条") else ""
            menu("${head}推迟到${dayName(to)}（${dayTag(to)}）", listOf(
                MenuItem("重复日期不变", Ic.later, sub = keep) { postpone(ids, "keep", to) },
                MenuItem("按推迟的日期重算", Ic.repeat, sub = shift) { postpone(ids, "shift", to) }))
        }
    }

    private fun postpone(all: List<String>, mode: String, to: String, note: String = "") {
        val ids = postponable(all, to)
        if (ids.isEmpty()) return
        buzz(HapticFeedbackConstants.CLOCK_TICK)
        val outs = ids.map { if (to == "today") patch(it, "postpone" to mode, "postpone_to" to "today") else patch(it, "postpone" to mode) }
        val msg = "${if (ids.size > 1) "${ids.size} 条" else ""}已推迟到${dayName(to)}（${dayTag(to)}）$note"
        toast(msg)
        if (ids.size == 1 && mode == "shift") scope.launch {
            val r = withTimeoutOrNull(4000) { outs[0].await() } as? Outcome.Ok ?: return@launch
            str((r.json as? JsonObject)?.get("task"), "repeat_text")?.takeIf { it.isNotEmpty() }?.let { toast("$msg，以后$it") }
        }
    }

    // ---------- 删除 ----------
    fun deleteTask(t: Task, then: () -> Unit = {}) {
        ask = Ask.Confirm("删除「${t.title.short(40)}」？", "删掉就找不回来了。", "删除") {
            then()
            engine.edit(Op.DeleteTask(t.id))
        }
    }

    fun deleteList(l: TodoList) {
        val n = engine.state.value.data?.tasks?.values?.count { it.listId == l.id } ?: 0
        ask = Ask.Confirm("删除清单「${l.name}」？", if (n > 0) "里面的 $n 条任务会一起删掉，找不回来。" else "里面没有任务。", "删除") {
            stack.removeAll { it == Page.Tasks(View.ListOf(l.id)) || it is Page.Detail }
            if (stack.isEmpty()) stack.add(Page.Home)
            engine.edit(Op.DeleteList(l.id))
        }
    }

    // ---------- 清单 ----------
    fun newList() {
        ask = Ask.Prompt("新建清单", "", "清单名，比如：买菜、工作", "建好", 50) { name ->
            val id = newId()
            engine.edit(Op.CreateList(id, name))
            go(Page.Tasks(View.ListOf(id)))
        }
    }
    fun patchList(id: String, vararg f: Pair<String, Any?>) = engine.edit(Op.PatchList(id, obj(*f)))

    // ---------- 弹层 ----------
    class MenuItem(val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector? = null, val sub: String = "", val hint: String = "",
                   val tick: Boolean = false, val danger: Boolean = false, val emoji: String = "", val onClick: () -> Unit)

    /** null = 一条分隔线 */
    fun menu(title: String, items: List<MenuItem?>) { sheet = Sheet { MenuSheet(title, items) } }
}

fun String.short(n: Int = 16) = if (length <= n) this else take(n) + "…"
