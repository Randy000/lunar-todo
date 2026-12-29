package com.randy.todo.core

// 各视图里有哪些任务、怎么排、怎么分组：照抄网页 static/js/state.js（「还没做」的分组又是照 store.py 的 open_groups()）。
// 改一边要改另一边；WebParityTest 拿 state.js 真跑出来的结果（android/tools/web_expect.mjs）逐条比。

sealed interface View {
    val key: String

    data object MyDay : View { override val key = "myday" }
    data object Open : View { override val key = "open" }
    data object Important : View { override val key = "important" }
    data object Planned : View { override val key = "planned" }
    data class ListOf(val id: String) : View { override val key get() = "list:$id" }

    companion object {
        val SMART = listOf(MyDay, Open, Important, Planned)
        fun of(key: String): View? = if (key.startsWith("list:")) ListOf(key.substring(5)) else SMART.firstOrNull { it.key == key }
    }
}

class Sort(val key: String, val desc: Boolean)
class ViewTasks(val open: List<Task>, val done: List<Task>)
class Counts(val myday: Int, val important: Int, val planned: Int, val open: Int, val overdue: Int, val lists: Map<String, Int>)
class OpenGroups(val overdue: List<Task>, val today: List<Task>, val noDate: List<Task>, val upcoming: List<Task>, val later: List<Task>)
class Group(val key: String, val name: String, val tasks: List<Task>)

val SORT_NAMES = mapOf("" to "自定义顺序", "important" to "重要性", "due" to "截止日期", "myday" to "已添加到「我的一天」",
    "alpha" to "按字母", "created" to "创建时间")
/** 标题下面「按…排」里的说法 */
val SORT_LABEL = mapOf("important" to "重要性", "due" to "截止日期", "myday" to "「我的一天」", "alpha" to "字母", "created" to "创建时间")

/** 「我的一天」的时段（网页 state.js 的 PARTS） */
val PARTS = listOf("" to "没安排", "morning" to "上午", "noon" to "中午", "afternoon" to "下午", "evening" to "晚上")

/** 标题栏按钮默认顺序（设置 head_order 能改；网页 views.js 的 HEAD_BTNS） */
val HEAD_BTNS = listOf("complete-many", "postpone-all", "suggest", "sort")

/** 一份数据 + 今天是哪天 + 怎么比字母：所有「看」的逻辑都在这 */
class Lens(val data: Data, val today: String, private val alpha: Comparator<String>) {
    private val zone = data.zone

    fun pinnedMyDay(t: Task) = t.myDay == today
    private fun doneToday(t: Task) = t.completedAt != null && dateAt(t.completedAt, zone) == today
    /** 截止日到了自动在里面：今天到期 / 逾期、还没完成；今天勾掉的留在「已完成」里 */
    fun dueMyDay(t: Task) = t.due != null && t.due <= today && (t.isOpen || doneToday(t))
    fun inMyDay(t: Task) = pinnedMyDay(t) || dueMyDay(t)

    /** 没手动放过的自动归到哪个时段：提醒在今天或更早的按钟点，别的在「没安排」（""） */
    fun autoPart(t: Task): String {
        if (t.remindAt == null || t.remindAt.substring(0, 10) > today) return ""
        val tm = t.remindAt.substring(11)
        return if (tm < "11:00") "morning" else if (tm < "13:00") "noon" else if (tm < "18:00") "afternoon" else "evening"
    }
    private fun partNo(t: Task) = PARTS.indexOfFirst { it.first == (t.dayPart ?: autoPart(t)) }.coerceAtLeast(0)  // none、不认识的 = 没安排
    fun partOf(t: Task) = PARTS[partNo(t)].first
    /** 放到某个时段，day_part 存什么：本来就会自动归到那儿的存 null（跟着提醒走），放回「没安排」存 none */
    fun partValue(t: Task, part: String): String? = if (part == autoPart(t)) null else part.ifEmpty { "none" }
    /** open = tasks(MyDay) 的没完成的：四个时段都在（空的也能拖进去），「没安排」有任务才有 */
    fun dayParts(open: List<Task>): List<Group> =
        PARTS.map { (k, name) -> Group(k, name, open.filter { partOf(it) == k }) }.filter { it.key.isNotEmpty() || it.tasks.isNotEmpty() }

    fun isOverdue(t: Task) = t.isOpen && t.due != null && t.due < today
    fun postponeMovesDue(t: Task) = t.due != null && t.due <= today
    fun canPostpone(t: Task) = t.isOpen && (postponeMovesDue(t) || t.myDay == today)

    private val byPos = compareBy<Task> { it.position }.thenByDescending { it.createdAt }
    private val byMyDay = compareByDescending<Task> { it.mydayPos == null }.thenBy { it.mydayPos ?: 0.0 }
        .thenByDescending { it.createdAt }.thenBy { it.position }
    private val openOrder = compareBy<Task> { it.due ?: "" }.thenBy { it.remindAt == null }.thenBy { it.remindAt ?: "" }
        .thenByDescending { it.importance }.thenBy { it.createdAt }.thenBy { it.id }

    private fun sorter(key: String): Comparator<Task> = when (key) {
        "important" -> compareByDescending<Task> { it.importance }.then(byPos)
        "due" -> compareBy<Task> { it.due == null }.thenBy { it.due ?: "" }.then(byPos)
        "alpha" -> Comparator<Task> { a, b -> alpha.compare(a.title, b.title) }.then(byPos)
        "created" -> compareByDescending { it.createdAt }
        "myday" -> compareByDescending<Task> { pinnedMyDay(it) }.then(byPos)
        else -> byPos
    }

    fun sort(arr: List<Task>, key: String, desc: Boolean): List<Task> = arr.sortedWith(sorter(key)).let { if (desc) it.reversed() else it }

    /** 智能清单的排序存在用户设置里（sort.myday …），自建清单的存在清单上。key "" = 自定义顺序（能拖） */
    fun viewSort(v: View): Sort = when (v) {
        is View.Open -> Sort("", false)
        is View.ListOf -> data.list(v.id).let { Sort(it?.sort ?: "", it?.sortDesc ?: false) }
        else -> Sort(
            data.str("sort.${v.key}", when (v) { is View.Planned -> "due"; is View.MyDay -> ""; else -> "created" }),
            data.flag("desc.${v.key}", false))
    }

    /** 能拖着排：自建清单、「我的一天」，而且是自定义顺序 */
    fun manual(v: View) = (v is View.ListOf || v is View.MyDay) && viewSort(v).key.isEmpty()

    fun sortKeys(v: View): List<String> = when (v) {
        is View.ListOf -> listOf("", "important", "due", "myday", "alpha", "created")
        is View.MyDay -> listOf("", "important", "due", "alpha", "created")
        is View.Planned -> listOf("due", "important", "alpha", "created")
        else -> listOf("created", "important", "due", "alpha")
    }

    fun tasks(v: View): ViewTasks {
        val all = data.tasks.values
        val mine: List<Task> = when (v) {
            is View.MyDay -> all.filter(::inMyDay)
            is View.Important -> all.filter { it.importance > 0 && it.isOpen }
            is View.Planned -> all.filter { it.due != null && it.isOpen }
            is View.Open -> return ViewTasks(all.filter { it.isOpen }.sortedWith(openOrder), emptyList())
            is View.ListOf -> all.filter { it.listId == v.id }
        }
        val s = viewSort(v)
        val open = mine.filter { it.isOpen }.let { if (s.key.isEmpty() && v is View.MyDay) it.sortedWith(byMyDay) else sort(it, s.key, s.desc) }
        return ViewTasks(
            if (v is View.MyDay) open.sortedBy(::partNo) else open,  // 先按时段，组内还是上面排好的
            mine.filter { !it.isOpen }.sortedByDescending { it.completedAt })
    }

    fun search(q: String): ViewTasks {
        val k = q.trim().lowercase()
        if (k.isEmpty()) return ViewTasks(emptyList(), emptyList())
        val hit = data.tasks.values.filter { t ->
            t.title.lowercase().contains(k) || t.note.lowercase().contains(k) || t.steps.any { it.title.lowercase().contains(k) }
        }
        return ViewTasks(sort(hit.filter { it.isOpen }, "created", false), hit.filter { !it.isOpen }.sortedByDescending { it.completedAt })
    }

    fun openGroups(): OpenGroups {
        val g = data.tasks.values.filter { it.isOpen }.sortedWith(openOrder).groupBy { t ->
            if (t.due == null) 2 else diffDays(today, t.due).let { n -> if (n < 0) 0 else if (n == 0) 1 else if (n <= 7) 3 else 4 }
        }
        fun at(i: Int) = g[i] ?: emptyList()
        return OpenGroups(at(0), at(1), at(2), at(3), at(4))
    }

    fun plannedGroups(open: List<Task>): List<Group> {
        val names = listOf("late" to "已过期", "today" to "今天", "tomorrow" to "明天", "week" to "7 天内", "later" to "以后")
        val by = open.groupBy { t ->
            val n = diffDays(today, t.due!!)
            if (n < 0) "late" else if (n == 0) "today" else if (n == 1) "tomorrow" else if (n <= 7) "week" else "later"
        }
        return names.mapNotNull { (k, name) -> by[k]?.let { Group(k, name, it) } }
    }

    /** open = 逾期 + 今天到期（首页「还没做」的数），overdue = 其中逾期的（有就标红） */
    val counts: Counts by lazy {
        var myday = 0; var important = 0; var planned = 0; var open = 0; var overdue = 0
        val lists = HashMap<String, Int>()
        for (t in data.tasks.values) {
            if (!t.isOpen) continue
            if (inMyDay(t)) myday++
            if (t.importance > 0) important++
            if (t.due != null) {
                planned++
                if (t.due <= today) open++
                if (t.due < today) overdue++
            }
            lists[t.listId] = (lists[t.listId] ?: 0) + 1
        }
        Counts(myday, important, planned, open, overdue, lists)
    }

    /** 「我的一天」的建议：以前加进去没做完的、三天内到期的 */
    fun suggestions(): List<Group> {
        val cand = data.tasks.values.filter { it.isOpen && !inMyDay(it) }
        return listOf(
            Group("before", "以前加进「我的一天」、还没做完的", cand.filter { it.myDay != null && it.myDay < today }),
            Group("soon", "三天内到期", cand.filter { it.due != null && it.due > today && diffDays(today, it.due) <= 3 }),
        ).filter { it.tasks.isNotEmpty() }
    }

    fun headOrder(): List<String> {
        val saved = data.strings("head_order").filter { it in HEAD_BTNS }.distinct()
        return saved + HEAD_BTNS.filter { it !in saved }
    }
}

/** 提醒行上的短说法：今天的只写钟点 */
fun remindLabel(remindAt: String, today: String): String {
    val d = remindAt.substring(0, 10)
    val tm = remindAt.substring(11, 16)
    return if (d == today) tm else "${relDay(d, today)} $tm"
}

fun stepsLabel(t: Task): String = "${t.steps.count { it.done }} / ${t.steps.size}"

/** 步骤按位置排 */
fun Task.sortedSteps(): List<Step> = steps.sortedBy { it.position }
fun Task.nextStepPosition(): Double = (steps.maxOfOrNull { it.position } ?: 0.0) + 1
