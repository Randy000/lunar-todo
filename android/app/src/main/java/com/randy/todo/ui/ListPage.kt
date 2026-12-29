package com.randy.todo.ui

import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import com.randy.todo.core.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

class ViewLook(val name: String, val icon: ImageVector, val color: String, val emoji: String = "")

fun lookOf(v: View, d: Data): ViewLook = when (v) {
    View.MyDay -> ViewLook("我的一天", Ic.sun, "blue")
    View.Open -> ViewLook("还没做", Ic.alert, "orange")
    View.Important -> ViewLook("重要", Ic.star, "pink")
    View.Planned -> ViewLook("计划内", Ic.cal, "teal")
    is View.ListOf -> d.list(v.id).let { l -> ViewLook(d.listName(v.id).ifEmpty { "清单" }, if (l?.isDefault == true) Ic.home else Ic.list, l?.color?.ifEmpty { null } ?: "blue", l?.icon ?: "") }
}

@Composable fun ListPage(view: View, lens: Lens, st: AppState) {
    val ui = LocalUi.current
    if (view is View.ListOf && lens.data.list(view.id) == null) {  // 在别处删了。刚新建的清单，画面上的数据会晚一帧：拿最新的再看一眼
        // 正翻去任务详情的时候知道的：先不退，翻回来再看一次（那时页面没重建，写 Unit 就不会再跑）
        LaunchedEffect(ui.page, lens) { if (ui.page == Page.Tasks(view) && ui.engine.state.value.data?.list(view.id) == null) ui.back() }
        return
    }
    val look = lookOf(view, lens.data)
    Accent(C.list(look.color)) {
        Column(Modifier.fillMaxSize().background(C.bg).statusBarsPadding()) {
            Head(view, look, lens)
            Banner(st)
            Refresh(Modifier.weight(1f)) { Rows(view, lens) }
            AddBar { ui.adding = Adding(view) }
        }
    }
}

// ---------- 标题 ----------

private fun Ui.headButton(key: String, view: View, l: Lens): Triple<ImageVector, String, () -> Unit>? {
    val open by lazy { l.tasks(view).open }
    return when (key) {
        "complete-many" -> if (open.size >= 2) Triple(Ic.checks, "批量完成") { completeMany(open.map { it.id }) } else null
        "postpone-all" -> if (view == View.MyDay && open.any(l::canPostpone)) Triple(Ic.later, "推迟到明天（挑几条）") { postponeMany(open.map { it.id }) } else null
        "suggest" -> if (view == View.MyDay) Triple(Ic.bulb, "建议") { sheet = Sheet { SuggestSheet() } } else null
        "sort" -> if (view != View.Open) Triple(Ic.sort, "排序") { sortMenu(view) } else null
        else -> null
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun Head(view: View, look: ViewLook, lens: Lens) {
    val ui = LocalUi.current
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 6.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        IconBtn(Ic.back, "返回清单", onClick = ui::back)
        Column(Modifier.weight(1f).padding(start = 4.dp)) {
            Txt((if (look.emoji.isNotEmpty()) look.emoji + " " else "") + look.name, T.title.copy(fontSize = T.title.fontSize * .96f), accent, maxLines = 1)
            if (view == View.MyDay) {
                val x = Lunar.info(lens.today)
                val d = lens.today.toDate()
                FlowRow(Modifier.padding(top = 3.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Txt("${d.monthValue}月${d.dayOfMonth}日 星期${WD[weekday(lens.today)]}", T.small, C.muted)
                    Txt("农历${x.gz}${x.zodiac}年${x.text}", T.small, C.muted)
                    if (x.fest.isNotEmpty()) Txt(x.fest, T.small, C.fest)
                    if (x.term.isNotEmpty()) Txt(x.term, T.small, C.term)
                    if (x.hol.isNotEmpty()) Txt(x.holName + if (x.hol == "休") "放假" else "调休上班", T.small, if (x.hol == "休") C.fest else C.muted)
                }
            }
            val s = lens.viewSort(view)
            if (s.key.isNotEmpty() && !(view == View.Planned && s.key == "due") && !(view == View.Important && s.key == "created"))
                Txt("按${SORT_LABEL[s.key] ?: s.key}${if (s.desc) "（倒序）" else ""}排", T.small, C.muted, Modifier.padding(top = 3.dp))
        }
        for (k in lens.headOrder()) ui.headButton(k, view, lens)?.let { (icon, label, act) -> IconBtn(icon, label, size = 42.dp, onClick = act) }
        if (view is View.ListOf) IconBtn(Ic.more, "清单选项", size = 42.dp) { ui.listMenu(view.id) }
    }
}

// ---------- 没连上 / 没收下 / 登录过期 ----------

@Composable fun Banner(st: AppState) {
    val ui = LocalUi.current
    when {
        st.session.auth == Auth.EXPIRED -> Strip(Ic.alert, "登录过期了，改动先存在手机上。点这里重新登录", C.danger) { ui.sheet = Sheet { LoginSheet() } }
        st.failures.isNotEmpty() -> Strip(Ic.alert, "有 ${st.failures.size} 处改动没存上，点开看看", C.danger) {
            ui.ask = Ask.Info("没存上的改动", st.failures.reversed().map { it.what to it.why }, "知道了") { ui.engine.dismissFailures() }
        }
        st.offline != null && st.pending > 0 -> Strip(Ic.cloudOff, "${st.offline}，${st.pending} 处改动先存在手机上", C.muted) { ui.engine.refresh() }
        else -> Unit
    }
}

@Composable private fun Strip(icon: ImageVector, text: String, color: Color, onClick: () -> Unit) =
    Row(Modifier.padding(start = 10.dp, end = 10.dp, bottom = 8.dp).fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(color.copy(alpha = .1f)).clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Ico(icon, 18.dp, color); Spacer(Modifier.width(8.dp)); Txt(text, T.small, color)
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun Refresh(modifier: Modifier, content: @Composable () -> Unit) {
    val ui = LocalUi.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    PullToRefreshBox(busy, {
        busy = true
        scope.launch {
            val ok = ui.engine.sync(full = true)
            if (!ok) ui.engine.state.value.offline?.let { ui.toast("没刷新成：$it") }
            delay(200)
            busy = false
        }
    }, modifier) { content() }
}

// ---------- 任务 ----------

@Composable private fun Rows(view: View, lens: Lens) {
    val ui = LocalUi.current
    val v = LocalView.current
    val vt = remember(lens, view) { lens.tasks(view) }
    val by = remember(vt) { vt.open.associateBy { it.id } }
    // 没完成的从上到下那一串 key：任务 id，「我的一天」中间夹着时段标题
    val now = remember(vt) { if (view == View.MyDay) partKeys(lens, vt.open) else vt.open.map { it.id } }
    val manual = lens.manual(view)
    val state = rememberLazyListState()
    // 正在拖：照手上的顺序画；松手提交以后，等新数据到了再放开（不然会闪回拖之前的样子）
    var order by remember(view) { mutableStateOf<List<String>?>(null) }
    var dragging by remember { mutableStateOf(false) }
    LaunchedEffect(lens) { if (!dragging) order = null }
    val keys = (order ?: now).filter { isHead(it) || it in by }  // 拖到一半在别处完成 / 删了的：不在这组里了，再画就跟「已完成」里的撞 key，会崩
    StayOnTop(state, lens)
    val reorder = rememberReorderableLazyListState(state) { from, to ->
        val ids = (order ?: now).toMutableList()
        val a = ids.indexOf(from.key); val b = ids.indexOf(to.key)
        if (a >= 0 && b >= 0) { ids.add(b, ids.removeAt(a)); order = ids; v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
    }
    // ⚠️ 手势那边一直拿着头一次碰到这行时的回调：要经过这里拿最新的 vt，不然拖过去再拖回来会当成「没动过」，不存
    val drop by rememberUpdatedState<(String) -> Unit> { id ->
        dragging = false
        val ops = if (view is View.ListOf) listOfNotNull(dropped(order, now)?.let { Op.Reorder("tasks", it, view.id) }) else droppedMyDay(order, id, lens)
        if (ops.isEmpty()) order = null else ops.forEach { ui.engine.edit(it) }
    }
    val key = "done.${view.key}"
    var showDone by remember(view) { mutableStateOf(ui.app.prefs.getBoolean(key, false)) }

    LazyColumn(Modifier.fillMaxSize(), state, contentPadding = PaddingValues(start = 10.dp, end = 10.dp, bottom = 16.dp)) {
        when (view) {
            View.Planned -> for (g in lens.plannedGroups(vt.open)) group(g.key, g.name, g.tasks, lens, view,
                small = when (g.key) { "today" -> Lunar.info(lens.today).text; "tomorrow" -> Lunar.info(g.tasks[0].due!!).text; else -> "" }, late = g.key == "late")
            View.Open -> {
                // 逾期 / 今天 / 无日期 三组常驻（空的写「没有」），7 天内有才显示，更远的只给条数
                val g = lens.openGroups()
                group("overdue", "逾期", g.overdue, lens, view, late = g.overdue.isNotEmpty(), keep = true)
                group("today", "今天", g.today, lens, view, small = Lunar.info(lens.today).text, keep = true)
                group("no_date", "无日期", g.noDate, lens, view, keep = true)
                group("upcoming", "7 天内", g.upcoming, lens, view)
                if (g.later.isNotEmpty()) item("later") {
                    Box(Modifier.clip(RoundedCornerShape(8.dp)).clickable { ui.go(Page.Tasks(View.Planned)) }.padding(horizontal = 4.dp, vertical = 14.dp)) { Txt("更远还有 ${g.later.size} 条，在「计划内」", T.small, C.accent) }
                }
            }
            else -> items(keys, key = { it }) { k ->
                val t = by[k]
                if (t == null) {
                    // 时段标题没有把手、拖不动。包上 ReorderableItem 是让任务能越过它进别的组（拖动库只认包了的）；
                    // 最上面那个不包：任务不能跑到它上面去
                    val n = keys.drop(keys.indexOf(k) + 1).takeWhile { !isHead(it) }.size
                    val head = @Composable { GroupHead(PARTS.first { it.first == k.drop(2) }.second, "", n, if (n == 0) C.muted else C.text, count = if (n == 0) "" else "$n") }
                    if (manual && k != keys[0]) ReorderableItem(reorder, k) { head() } else Box(Modifier.animateItem()) { head() }
                } else if (!manual) TaskRow(t, lens, view, Modifier.animateItem())
                else ReorderableItem(reorder, k) { lifted ->
                    TaskRow(t, lens, view, lifted = lifted, grip = Modifier.draggableHandle(
                        onDragStarted = { dragging = true; v.performHapticFeedback(HapticFeedbackConstants.GESTURE_START) },
                        onDragStopped = { v.performHapticFeedback(HapticFeedbackConstants.GESTURE_END); drop(k) }))
                }
            }
        }
        if (vt.done.isNotEmpty()) {
            item("done") {
                val turn by animateFloatAsState(if (showDone) 90f else 0f, label = "箭头")
                Row(Modifier.animateItem().padding(top = 6.dp).clip(RoundedCornerShape(8.dp)).clickable { showDone = !showDone; ui.app.prefs.edit { putBoolean(key, showDone) } }.padding(horizontal = 6.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                    Ico(Ic.chev, 16.dp, C.text, Modifier.rotate(turn)); Spacer(Modifier.width(6.dp))
                    Txt("已完成", T.small.copy(fontWeight = FontWeight.SemiBold, fontSize = T.small.fontSize * 1.08f)); Spacer(Modifier.width(6.dp)); Txt("${vt.done.size}", T.small, C.muted)
                }
            }
            if (showDone) items(vt.done, key = { it.id }) { TaskRow(it, lens, view, Modifier.animateItem()) }
        }
        if (vt.open.isEmpty() && vt.done.isEmpty() && view != View.Open) item("empty") { Empty(view) }
    }
}

/** 松手以后要存的顺序：拖到一半在别处没了的去掉（带着发，服务端会整个不收）。null = 跟现在的一样，不用存 */
internal fun dropped(order: List<String>?, now: List<String>): List<String>? = order?.filter(now.toSet()::contains)?.takeIf { it != now.filter(it.toSet()::contains) }

/** 「我的一天」从上到下那一串：任务 id 中间夹着时段标题 h:<时段>（任务 id 里没有冒号）。一条没完成的都没有就不画标题 */
internal fun partKeys(lens: Lens, open: List<Task>): List<String> =
    if (open.isEmpty()) emptyList() else lens.dayParts(open).flatMap { g -> listOf("h:${g.key}") + g.tasks.map { it.id } }
private fun isHead(key: String) = key.startsWith("h:")

/** 「我的一天」松手以后要发的改动：keys = 拖成的那一串，id = 拖的那条，它上面最近的标题就是它现在的时段。
 *  换了时段，顺序没变也要一起存：只改时段的话，没排过的几条在那组里会按新建时间重排，松手就跳位置 */
internal fun droppedMyDay(keys: List<String>?, id: String, lens: Lens): List<Op> {
    val open = lens.tasks(View.MyDay).open
    val now = open.map { it.id }
    val t = open.firstOrNull { it.id == id }
    val part = keys?.takeWhile { it != id }?.lastOrNull(::isHead)?.drop(2)
    if (t == null || part == null || part == lens.partOf(t)) return listOfNotNull(dropped(keys?.filterNot(::isHead), now)?.let { Op.Reorder("myday", it) })
    return listOf(Op.PatchTask(id, obj("day_part" to lens.partValue(t, part))), Op.Reorder("myday", keys.filter(now.toSet()::contains)))
}

/** 内容换了（key 变了），本来就停在最上面的还停在最上面。LazyColumn 默认认住原来的第一行：上面新来的（刚加的、撤销回来的）会藏在上沿外面看不见。
 *  always：不管停在哪都回到最上面 */
@Composable fun StayOnTop(state: LazyListState, key: Any?, always: Boolean = false) {
    val last = remember { arrayOf(key) }
    SideEffect {  // 要赶在这一帧量尺寸之前：用 LaunchedEffect 会先闪一下
        if (last[0] == key) return@SideEffect
        last[0] = key
        if (always || state.firstVisibleItemIndex == 0 && state.firstVisibleItemScrollOffset == 0) state.requestScrollToItem(0)
    }
}

private fun LazyListScope.group(key: String, name: String, tasks: List<Task>, lens: Lens, view: View, small: String = "", late: Boolean = false, keep: Boolean = false) {
    if (tasks.isEmpty() && !keep) return
    item("h:$key") {
        val ui = LocalUi.current
        GroupHead(name, small, tasks.size, if (late) C.danger else C.text, Modifier.animateItem()) {
            // 逾期的一键全推到今天
            if (late) Box(Modifier.clip(RoundedCornerShape(8.dp)).clickable { ui.askPostpone(tasks.map { it.id }, to = "today", bulk = true) }.padding(horizontal = 10.dp, vertical = 8.dp)) {
                Txt("推迟到今天", T.small.copy(fontWeight = FontWeight.SemiBold), C.accent)
            }
        }
    }
    if (tasks.isEmpty()) item("e:$key") { Txt("没有", T.small, C.muted, Modifier.padding(start = 4.dp, bottom = 8.dp)) }
    items(tasks, key = { it.id }) { TaskRow(it, lens, view, Modifier.animateItem()) }
}

/** count 空 = 不写条数（「我的一天」的空时段只留组名） */
@Composable fun GroupHead(name: String, small: String, n: Int, color: Color, modifier: Modifier = Modifier, count: String = "$n", extra: @Composable () -> Unit = {}) =
    Row(modifier.fillMaxWidth().defaultMinSize(minHeight = 42.dp).padding(start = 4.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Txt(name, T.small.copy(fontWeight = FontWeight.SemiBold, fontSize = T.small.fontSize * 1.08f), color)
        if (small.isNotEmpty()) Txt(small, T.small, C.muted, Modifier.padding(start = 6.dp))
        if (count.isNotEmpty()) Txt(count, T.small, C.muted, Modifier.padding(start = 6.dp))
        Spacer(Modifier.weight(1f))
        extra()
    }

@Composable private fun Empty(view: View) {
    val (b, s) = when (view) {
        View.MyDay -> "专注于今天" to "点右上角的灯泡看看建议，或者直接在下面添加。"
        View.Important -> "还没有重要任务" to "给任务点上星标，就会出现在这里。"
        View.Planned -> "没有计划内的任务" to "有截止日期的任务会出现在这里。"
        else -> "还没有任务" to "在下面添加第一条。"
    }
    Column(Modifier.fillMaxWidth().padding(top = 72.dp, start = 24.dp, end = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Txt(b, T.strong); Txt(s, T.small.copy(fontSize = T.small.fontSize * 1.08f), C.muted, Modifier.padding(top = 6.dp), align = TextAlign.Center)
    }
}

@Composable private fun AddBar(onClick: () -> Unit) {
    Box(Modifier.fillMaxWidth().background(C.bg).navigationBarsPadding().padding(start = 10.dp, end = 10.dp, top = 6.dp, bottom = 8.dp)) {
        Row(Modifier.fillMaxWidth().height(52.dp).shadow(if (C.dark) 0.dp else 2.dp, RoundedCornerShape(14.dp)).clip(RoundedCornerShape(14.dp)).background(C.row).clickable(onClick = onClick).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Ico(Ic.plus, 22.dp, accent); Spacer(Modifier.width(12.dp)); Txt("添加任务", color = accent)
        }
    }
}
