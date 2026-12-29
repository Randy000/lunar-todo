package com.randy.todo.ui

import com.randy.todo.core.*
import com.randy.todo.ui.Ui.MenuItem
import kotlinx.serialization.json.JsonObject

// 各种菜单有哪几项。选项和说法照网页：main.js（排序 / 清单 / 长按任务）、detail.js（提醒 / 截止）、repeatui.js（重复）

/** 长按任务行：常用的几样不用先打开详情 */
fun Ui.taskMenu(t: Task) {
    val l = lens ?: return
    val pinned = l.pinnedMyDay(t)
    menu(t.title, listOfNotNull(
        if (l.isOverdue(t)) MenuItem("推迟到今天", Ic.later) { askPostpone(listOf(t.id), to = "today") } else null,
        if (l.canPostpone(t)) MenuItem("推迟到明天", Ic.later) { askPostpone(listOf(t.id)) } else null,
        if (t.isOpen) MenuItem(if (pinned) "从「我的一天」移除" else "添加到「我的一天」", Ic.sun) { patch(t.id, "my_day" to !pinned) } else null,
        if (t.isOpen && l.inMyDay(t)) MenuItem("安排时段", Ic.clock, hint = PARTS.first { it.first == l.partOf(t) }.second) { partMenu(t) } else null,
        MenuItem(if (t.importance > 0) "取消重要" else "标为重要", Ic.star) { patch(t.id, "importance" to if (t.importance > 0) 0 else 1) },
        // 取消紧急 = 退回「重要」（星标还亮着，要普通再点一下星标）
        MenuItem(if (t.importance >= 2) "取消紧急" else "标为紧急（标题标红）", Ic.alert) { patch(t.id, "importance" to if (t.importance >= 2) 1 else 2) },
        MenuItem(if (t.isOpen) "标记为已完成" else "标记为未完成", Ic.check) { toggleDone(t) },
    ) + null + MenuItem("删除任务", Ic.trash, danger = true) { deleteTask(t) })
}

/** 放到「我的一天」的哪个时段（拖过去也一样） */
fun Ui.partMenu(t: Task) {
    val l = lens ?: return
    val cur = l.partOf(t)
    val items = PARTS.map { (k, name) -> MenuItem(name, tick = k == cur) { if (k != cur) patch(t.id, "day_part" to l.partValue(t, k)) } }
    menu("安排时段：${t.title}", items.drop(1) + null + items[0])
}

fun Ui.sortMenu(view: View) {
    val l = lens ?: return
    val s = l.viewSort(view)
    fun set(k: String, desc: Boolean) {
        if (view is View.ListOf) patchList(view.id, "sort" to k, "sort_desc" to desc) else settings("sort.${view.key}" to k, "desc.${view.key}" to desc)
    }
    menu("排序", l.sortKeys(view).map { k -> MenuItem(SORT_NAMES.getValue(k), tick = k == s.key) { set(k, false) } } +
        if (s.key.isEmpty()) emptyList() else listOf(null, MenuItem(if (s.desc) "改成正序" else "改成倒序", Ic.sort) { set(s.key, !s.desc) }))
}

fun Ui.listMenu(id: String) {
    val l = engine.state.value.data?.list(id) ?: return
    val color = MenuItem("主题颜色", Ic.gear) { sheet = Sheet { ColorSheet(l) } }
    if (l.isDefault) return menu("任务", listOf(color))
    menu(l.name, listOfNotNull(
        MenuItem("重命名", Ic.note) { ask = Ask.Prompt("重命名清单", l.name, "清单名", "改好", 50) { patchList(id, "name" to it) } },
        color,
        MenuItem(if (l.icon.isEmpty()) "设个图标" else "换个图标", Ic.list, hint = l.icon) { ask = Ask.Prompt("清单图标（一个表情，比如 🛒）", l.icon, "🛒", "好", 8) { patchList(id, "icon" to it) } },
        if (l.icon.isEmpty()) null else MenuItem("去掉图标", Ic.x) { patchList(id, "icon" to "") },
    ) + null + MenuItem("删除清单", Ic.trash, danger = true) { deleteList(l) })
}

fun Ui.moveMenu(current: String, onPick: (String) -> Unit) {
    val d = engine.state.value.data ?: return
    menu("放到哪个清单", (listOfNotNull(d.defaultList) + d.userLists).map { l ->
        MenuItem(d.listName(l.id), if (l.isDefault) Ic.home else Ic.list, tick = l.id == current, emoji = l.icon) { onPick(l.id) }
    })
}

/** 提醒。current / due：现在设着的，用来定日历先停在哪天 */
fun Ui.remindMenu(current: String?, due: String?, onSet: (String?) -> Unit) {
    val l = lens ?: return
    val d = l.today
    val hour = minuteAt(System.currentTimeMillis() / 1000, l.data.zone).substring(11, 13).toInt()
    val later = if (hour + 3 <= 22) "${pad2(hour + 3)}:00" else null
    val t1 = addDays(d, 1)
    val mon = nextMonday(d)
    menu("提醒", listOfNotNull(
        later?.let { MenuItem("今天晚些时候", Ic.bell, hint = it) { onSet("${d}T$it") } },
        MenuItem("明天", Ic.bell, hint = "${wdName(t1)} 09:00") { onSet("${t1}T09:00") },
        MenuItem("下周", Ic.bell, hint = "周一 09:00") { onSet("${mon}T09:00") },
        if (due != null && due > t1 && due != mon) MenuItem("截止那天", Ic.bell, hint = "${relDay(due, d)} 09:00") { onSet("${due}T09:00") } else null,
    ) + null + MenuItem("选择日期和时间", Ic.cal) {
        sheet = Sheet { DateSheet(current?.substring(0, 10) ?: due ?: d, current?.substring(11, 16) ?: "09:00") { day, tm -> onSet("${day}T$tm") } }
    } + if (current != null) listOf(MenuItem("去掉提醒", Ic.x, danger = true) { onSet(null) }) else emptyList())
}

fun Ui.dueMenu(current: String?, onSet: (String?) -> Unit) {
    val d = engine.state.value.today
    fun hint(x: String) = "${wdName(x)} · ${Lunar.tag(x).text}"
    val t1 = addDays(d, 1)
    menu("截止日期", listOf(
        MenuItem("今天", Ic.cal, hint = hint(d)) { onSet(d) },
        MenuItem("明天", Ic.cal, hint = hint(t1)) { onSet(t1) },
        MenuItem("下周", Ic.cal, hint = hint(nextMonday(d))) { onSet(nextMonday(d)) },
        null,
        MenuItem("选择日期（可按农历选）", Ic.cal) { sheet = Sheet { DateSheet(current, null) { day, _ -> onSet(day) } } },
    ) + if (current != null) listOf(MenuItem("去掉截止日期", Ic.x, danger = true) { onSet(null) }) else emptyList())
}

/** 重复：只拼规则交给服务端；第二个参数是先顶着显示的说法（回包换成服务端的 repeat_text） */
fun Ui.repeatMenu(due: String?, current: JsonObject?, onSet: (JsonObject?, String) -> Unit) {
    val base = due ?: engine.state.value.today
    val x = Lunar.info(base)
    val d = base.toDate()
    val (m, day, wd) = Triple(d.monthValue, d.dayOfMonth, weekday(base) + 1)
    fun item(label: String, hint: String, lunar: Boolean, say: String, vararg rule: Pair<String, Any?>) =
        MenuItem(label, if (lunar) Ic.moon else Ic.repeat, hint = hint) { onSet(obj(*rule), say) }
    menu("重复", listOfNotNull(
        item("每天", "", false, "每天", "freq" to "day"),
        item("工作日", "按法定节假日调休", false, "工作日", "freq" to "workday"),
        item("每周", "周${WD[wd - 1]}", false, "每周${WD[wd - 1]}", "freq" to "week", "weekdays" to listOf(wd), "auto" to true),
        item("每月", "$day 日", false, "每月 $day 日", "freq" to "month", "day" to day, "auto" to true),
        item("每年", "${m}月${day}日", false, "每年${m}月${day}日", "freq" to "year", "month" to m, "day" to day, "auto" to true),
    ) + null + listOfNotNull(
        item("每月（农历）", lunarDayName(x.ld), true, "每月农历${lunarDayName(x.ld)}", "freq" to "lunar_month", "ldays" to listOf(x.ld), "auto" to true),
        item("每年（农历）", x.text, true, "每年农历${x.text}", "freq" to "lunar_year", "lmonth" to x.lm, "lday" to x.ld, "leap" to x.leap, "auto" to true),
        item("农历初一、十五", "", true, "每月农历初一、十五", "freq" to "lunar_month", "ldays" to listOf(1, 15)),
        if (x.term.isNotEmpty()) item("每年（节气）", x.term, true, "每年${x.term}", "freq" to "term", "term" to x.term, "auto" to true) else null,
    ) + null + MenuItem("自定义…", Ic.gear) { sheet = Sheet { RepeatSheet(base, current, onSet) } } +
        if (current != null) listOf(MenuItem("不重复", Ic.x, danger = true) { onSet(null, "") }) else emptyList())
}
