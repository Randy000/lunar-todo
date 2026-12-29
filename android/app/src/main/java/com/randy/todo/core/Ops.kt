package com.randy.todo.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.SecureRandom
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Base64

// 一次改动 = 一个 Op：① 先照它改本地那份（apply，画面马上变）② 排队发给服务端（request）③ 拿回来的合进底稿（merge）。
// 重复规则、下一次是哪天只有服务端会算（约定见仓库 CLAUDE.md），本地只改得准的那些字段，其余等回包。

@Serializable
sealed interface Op {
    @Serializable @SerialName("task.create")
    data class CreateTask(val id: String, val fields: JsonObject) : Op

    /** fields 就是接口的字段（PATCH /api/tasks/<id>）。hint：改重复时先顶着显示的说法，回包换成服务端的 repeat_text */
    @Serializable @SerialName("task.patch")
    data class PatchTask(val id: String, val fields: JsonObject, val hint: String = "") : Op

    @Serializable @SerialName("task.delete")
    data class DeleteTask(val id: String) : Op

    @Serializable @SerialName("step.add")
    data class AddStep(val task: String, val id: String, val title: String) : Op

    @Serializable @SerialName("step.patch")
    data class PatchStep(val task: String, val id: String, val fields: JsonObject) : Op

    @Serializable @SerialName("step.delete")
    data class DeleteStep(val task: String, val id: String) : Op

    @Serializable @SerialName("list.create")
    data class CreateList(val id: String, val name: String, val color: String = "blue") : Op

    @Serializable @SerialName("list.patch")
    data class PatchList(val id: String, val fields: JsonObject) : Op

    @Serializable @SerialName("list.delete")
    data class DeleteList(val id: String) : Op

    /** kind = lists / tasks / steps / myday；parent：tasks 给清单 id，steps 给任务 id */
    @Serializable @SerialName("reorder")
    data class Reorder(val kind: String, val ids: List<String>, val parent: String? = null) : Op

    @Serializable @SerialName("settings")
    data class Settings(val fields: JsonObject) : Op
}

/** 排队等着发的一次改动。day = 改的那天（用户时区）：过了零点才发出去的「今天 / 明天」要换个说法，见 restate() */
@Serializable
data class Pending(
    val seq: Long, val day: String, val at: Long, val op: Op,
    /** 发出去过、没等到回音：可能服务端已经收下了 */
    val tried: Boolean = false,
    /** 服务端回 500 的次数：老不行就别堵着后面的 */
    val errors: Int = 0,
)

class Req(val method: String, val path: String, val body: JsonObject?)

private val rnd = SecureRandom()
/** 16 位 URL 安全随机 id（服务端认 [A-Za-z0-9_-]{8,40}）。自己定 id：没等到回音重发也不会建出两条 */
fun newId(): String = ByteArray(12).also { rnd.nextBytes(it) }.let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

private fun JsonObject.s(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.b(k: String): Boolean? = (this[k] as? JsonPrimitive)?.booleanOrNull
private fun JsonObject.i(k: String): Int? = (this[k] as? JsonPrimitive)?.intOrNull

val Op.taskId: String?
    get() = when (this) {
        is Op.CreateTask -> id
        is Op.PatchTask -> id
        is Op.DeleteTask -> id
        is Op.AddStep -> task
        is Op.PatchStep -> task
        is Op.DeleteStep -> task
        is Op.Reorder -> if (kind == "steps") parent else null
        else -> null
    }

fun Op.request(): Req = when (this) {
    is Op.CreateTask -> Req("POST", "/api/tasks", JsonObject(mapOf("id" to JsonPrimitive(id)) + fields))
    is Op.PatchTask -> Req("PATCH", "/api/tasks/$id", fields)
    is Op.DeleteTask -> Req("DELETE", "/api/tasks/$id", null)
    is Op.AddStep -> Req("POST", "/api/tasks/$task/steps", obj("id" to id, "title" to title))
    is Op.PatchStep -> Req("PATCH", "/api/steps/$id", fields)
    is Op.DeleteStep -> Req("DELETE", "/api/steps/$id", null)
    is Op.CreateList -> Req("POST", "/api/lists", obj("id" to id, "name" to name, "color" to color))
    is Op.PatchList -> Req("PATCH", "/api/lists/$id", fields)
    is Op.DeleteList -> Req("DELETE", "/api/lists/$id", null)
    is Op.Reorder -> Req("POST", "/api/reorder",
        if (parent == null) obj("kind" to kind, "ids" to ids) else obj("kind" to kind, "ids" to ids, "parent" to parent))
    is Op.Settings -> Req("PATCH", "/api/settings", fields)
}

// ---------------------------------------------------------------------------
// ① 改本地
// ---------------------------------------------------------------------------

/** 可以重复叠：拉回来的底稿里已经有这次改动（服务端收下了、回音丢了）时，再叠一遍结果一样 */
fun Data.apply(p: Pending): Data = when (val op = p.op) {
    is Op.CreateTask -> if (op.id in tasks) this else {
        val lid = op.fields.s("list_id")?.takeIf { list(it) != null } ?: defaultList?.id ?: ""
        put(patched(Task(id = op.id, listId = lid, title = "", position = topPosition(lid), createdAt = p.at, updatedAt = p.at),
            JsonObject(op.fields - "list_id"), p, ""))
    }
    is Op.PatchTask -> tasks[op.id]?.let { put(patched(it, op.fields, p, op.hint)) } ?: this
    is Op.DeleteTask -> dropTask(op.id)
    is Op.AddStep -> edit(op.task) { t ->
        if (t.steps.any { it.id == op.id }) t else t.copy(steps = t.steps + Step(op.id, op.title, false, t.nextStepPosition()))
    }
    is Op.PatchStep -> edit(op.task) { t -> t.copy(steps = t.steps.map { s ->
        if (s.id != op.id) s else s.copy(title = op.fields.s("title") ?: s.title, done = op.fields.b("done") ?: s.done)
    }) }
    is Op.DeleteStep -> edit(op.task) { t -> t.copy(steps = t.steps.filter { it.id != op.id }) }
    is Op.CreateList -> if (list(op.id) != null) this else put(TodoList(op.id, op.name, color = op.color,
        position = (lists.maxOfOrNull { it.position } ?: 0.0) + 1, createdAt = p.at))
    is Op.PatchList -> list(op.id)?.let { l ->
        put(l.copy(name = op.fields.s("name") ?: l.name, color = op.fields.s("color") ?: l.color, icon = op.fields.s("icon") ?: l.icon,
            sort = op.fields.s("sort") ?: l.sort, sortDesc = op.fields.b("sort_desc") ?: l.sortDesc))
    } ?: this
    is Op.DeleteList -> dropList(op.id)
    is Op.Reorder -> reordered(op)
    is Op.Settings -> copy(me = me.copy(settings = JsonObject(me.settings + op.fields)))
}

private fun Data.reordered(op: Op.Reorder): Data {
    val pos = op.ids.withIndex().associate { (i, id) -> id to i + 1.0 }
    return when (op.kind) {
        "tasks" -> copy(tasks = tasks.mapValues { (id, t) -> pos[id]?.let { t.copy(position = it) } ?: t })
        "myday" -> copy(tasks = tasks.mapValues { (id, t) -> pos[id]?.let { t.copy(mydayPos = it) } ?: t })
        "lists" -> copy(lists = lists.map { l -> pos[l.id]?.let { l.copy(position = it) } ?: l })
        "steps" -> op.parent?.let { tid -> edit(tid) { t -> t.copy(steps = t.steps.map { s -> pos[s.id]?.let { s.copy(position = it) } ?: s }) } } ?: this
        else -> this
    }
}

private fun Data.patched(t0: Task, f: JsonObject, p: Pending, hint: String): Task {
    var t = t0
    f.s("title")?.let { t = t.copy(title = it) }
    f.s("note")?.let { t = t.copy(note = it) }
    f.i("importance")?.let { t = t.copy(importance = it) }
    f.b("my_day")?.let { t = t.copy(myDay = if (it) p.day else null) }
    if ("day_part" in f) t = t.copy(dayPart = f.s("day_part"))
    f.s("list_id")?.let { if (it != t.listId) t = t.copy(listId = it, position = topPosition(it)) }
    if ("due" in f) {
        val due = f.s("due")
        // 没有截止日期就没法重复（服务端也这样）
        t = if (due == null) t.copy(due = null, repeat = null, repeatText = "") else t.copy(due = due)
    }
    if ("remind_at" in f) t = t.withRemind(f.s("remind_at"), p.at, zone)
    if ("repeat" in f) {
        val rule = f["repeat"] as? JsonObject
        t = if (rule == null) t.copy(repeat = null, repeatText = "") else t.copy(repeat = rule, repeatText = hint.ifEmpty { "重复" })
    }
    f.b("completed")?.let { done ->
        t = t.copy(completedAt = if (done) t.completedAt ?: p.at else null)
        if (!done && t.remindAt != null && epochOf(t.remindAt!!, zone) > p.at) t = t.copy(reminded = false)  // 还没到点的重新挂上
        t = t.armed(p.at, zone)
    }
    if ("postpone" in f) t = t.postponed(f.s("postpone_to") ?: "tomorrow", p.day, p.at, zone)
    return t
}

/** 新任务放清单最上面（跟 store.py 的 _top_position 一样） */
private fun Data.topPosition(listId: String): Double = (tasks.values.filter { it.listId == listId }.minOfOrNull { it.position } ?: 1.0) - 1

private fun Task.withRemind(at: String?, now: Long, zone: ZoneId): Task {
    if (at == null) return copy(remindAt = null, reminded = false, followUp = null)
    return copy(remindAt = at, reminded = epochOf(at, zone) <= now,  // 设成过去的时间不补发
        followUp = followUp?.let { fu -> fu.copy(at = (1..fu.times).map { k -> fmt(at.toLocalDateTime().plusMinutes(fu.every * k.toLong())) }) }).armed(now, zone)
}

/** 跟进从哪一次算起：照 store.py 的 arm_follow / _follow_dict */
private fun Task.armed(now: Long, zone: ZoneId): Task =
    copy(followUp = followUp?.let { fu -> fu.copy(next = if (!isOpen) null else if (!reminded) fu.at.firstOrNull() else fu.at.firstOrNull { epochOf(it, zone) > now }) })

/** 「推迟到明天 / 今天」：照抄 store.py 的 _postpone()（服务端是准）。规则重算（shift）等回包 */
fun Task.postponed(to: String, day: String, now: Long, zone: ZoneId): Task {
    if (to == "today") {
        val t = copy(due = day, myDay = null)
        return if (remindAt != null && remindAt.substring(0, 10) < day) t.withRemind(day + remindAt.substring(10), now, zone) else t
    }
    val t1 = addDays(day, 1)
    val t = if (due != null && due <= day) copy(due = t1, myDay = null) else copy(myDay = t1)
    return if (remindAt != null && remindAt.substring(0, 10) <= day) t.withRemind(t1 + remindAt.substring(10), now, zone) else t
}

// ---------------------------------------------------------------------------
// ② 发之前：隔了夜的「今天 / 明天」换个说法
// ---------------------------------------------------------------------------

/**
 * 接口里 my_day / postpone 是按「服务端收到那天」算的。晚上离线点的、过了零点才发出去，照发就差一天：
 *  - 加进「我的一天」：那一天已经过了，不用发
 *  - 推迟到明天：那个「明天」就是今天（或更早）→ 改发 postpone_to = today（推的是截止日期）/ my_day = true（推的是「我的一天」，提醒得自己带上）
 * 回 null = 整个不用发了。base 是服务端那份（还没叠这次改动）
 */
fun restate(p: Pending, today: String, base: Data): Op? {
    if (p.day >= today) return p.op
    when (val op = p.op) {
        is Op.CreateTask -> return if (op.fields.b("my_day") == true) op.copy(fields = JsonObject(op.fields - "my_day")) else op
        is Op.PatchTask -> {
            if (op.fields.b("my_day") == true) {
                val rest = JsonObject(op.fields - "my_day")
                return if (rest.isEmpty()) null else op.copy(fields = rest)
            }
            if ("postpone" in op.fields && op.fields.s("postpone_to") != "today") {
                val t = base.tasks[op.id] ?: return op
                if (t.due != null && t.due <= p.day) return op.copy(fields = JsonObject(op.fields + ("postpone_to" to JsonPrimitive("today"))))
                if (addDays(p.day, 1) != today) return null
                val r = t.remindAt?.takeIf { it.substring(0, 10) <= p.day }  // 跟 postponed() 一样：提醒在那天或更早的，也挪过来
                return op.copy(fields = if (r == null) obj("my_day" to true) else obj("my_day" to true, "remind_at" to today + r.substring(10)))
            }
            return op
        }
        else -> return op
    }
}

// ---------------------------------------------------------------------------
// ③ 回包合进底稿
// ---------------------------------------------------------------------------

fun Data.merge(op: Op, r: JsonElement): Data = when (op) {
    is Op.CreateTask -> put(J.decodeFromJsonElement<Task>(r))
    is Op.PatchTask -> {
        val o = r.jsonObject
        var d = put(J.decodeFromJsonElement<Task>(o.getValue("task")))
        o["created"]?.takeIf { it !is JsonNull }?.let { d = d.put(J.decodeFromJsonElement<Task>(it)) }
        o.s("removed")?.let { d = d.dropTask(it) }  // 取消完成：服务端收回了原样的下一次
        d
    }
    is Op.DeleteTask -> dropTask(op.id)
    is Op.AddStep, is Op.PatchStep -> {
        val s = J.decodeFromJsonElement<Step>(r)
        edit(op.taskId!!) { t -> t.copy(steps = if (t.steps.any { it.id == s.id }) t.steps.map { if (it.id == s.id) s else it } else t.steps + s) }
    }
    is Op.DeleteStep -> edit(op.task) { t -> t.copy(steps = t.steps.filter { it.id != op.id }) }
    is Op.CreateList, is Op.PatchList -> put(J.decodeFromJsonElement<TodoList>(r))
    is Op.DeleteList -> dropList(op.id)
    is Op.Reorder -> {
        // 「我的一天」连看不见的、排过的任务一起重编，以服务端回的编号为准
        val pos = (r.jsonObject["myday_pos"] as? JsonObject)
        if (pos == null) reordered(op)
        else copy(tasks = tasks.mapValues { (id, t) -> pos[id]?.jsonPrimitive?.doubleOrNull?.let { t.copy(mydayPos = it) } ?: t })
    }
    is Op.Settings -> copy(me = me.copy(settings = r.jsonObject))
}

/** 没存上的时候给人看的：「改『买菜』」 */
fun Op.describe(d: Data?): String {
    fun name(id: String) = d?.tasks?.get(id)?.title?.let { "「$it」" } ?: "一条任务"
    return when (this) {
        is Op.CreateTask -> "新建「${fields.s("title")}」"
        is Op.PatchTask -> when {
            fields.b("completed") == true -> "完成${name(id)}"
            fields.b("completed") == false -> "取消完成${name(id)}"
            "postpone" in fields -> "推迟${name(id)}"
            else -> "改${name(id)}"
        }
        is Op.DeleteTask -> "删除一条任务"
        is Op.AddStep -> "给${name(task)}加步骤「$title」"
        is Op.PatchStep, is Op.DeleteStep -> "改${name(taskId!!)}的步骤"
        is Op.CreateList -> "新建清单「$name」"
        is Op.PatchList, is Op.DeleteList -> "改清单"
        is Op.Reorder -> "调整顺序"
        is Op.Settings -> "改设置"
    }
}

/** 只攒着打字的：同一条任务接着改标题 / 备注，前一次还没发出去就并成一次 */
fun coalesce(prev: Pending?, next: Op): Op? {
    val a = prev?.op as? Op.PatchTask ?: return null
    val b = next as? Op.PatchTask ?: return null
    if (prev.tried || a.id != b.id || a.fields.keys != b.fields.keys) return null
    return if (b.fields.keys.all { it == "title" || it == "note" }) b else null
}

/** 重复提醒用：这个钟点往后推 n 分钟（到整分） */
fun plusMinutes(nowSec: Long, n: Int, zone: ZoneId): String = fmt(localAt(nowSec + n * 60L, zone).toLocalDateTime())
fun atTime(date: String, h: Int, m: Int): String = fmt(LocalDateTime.of(date.toDate(), java.time.LocalTime.of(h, m)))
