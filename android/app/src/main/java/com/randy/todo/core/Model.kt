package com.randy.todo.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import java.time.ZoneId

/** 服务端以后多给字段、哪个字段给了 null（这边有默认值的用默认值），老 app 照样认 */
val J = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = false; coerceInputValues = true }

@Serializable
data class Step(val id: String, val title: String, val done: Boolean = false, val position: Double = 0.0)

/** 跟进提醒（智能体设的）：at = 每一次的本地时间；next = 该响的第一次，以前的在设的时候就过了点、不补（null = 都过了 / 完成了） */
@Serializable
data class FollowUp(val every: Int, val times: Int, val at: List<String> = emptyList(), val next: String? = null)

@Serializable
data class Task(
    val id: String,
    @SerialName("list_id") val listId: String,
    val title: String,
    val note: String = "",
    /** 0 普通 / 1 重要（星标）/ 2 紧急（没完成时标题标红） */
    val importance: Int = 0,
    @SerialName("my_day") val myDay: String? = null,
    val due: String? = null,
    @SerialName("remind_at") val remindAt: String? = null,
    val reminded: Boolean = false,
    @SerialName("follow_up") val followUp: FollowUp? = null,
    val repeat: JsonObject? = null,
    @SerialName("repeat_text") val repeatText: String = "",
    @SerialName("completed_at") val completedAt: Long? = null,
    val position: Double = 0.0,
    @SerialName("myday_pos") val mydayPos: Double? = null,
    /** 「我的一天」里手动放的时段（none = 放回「没安排」）；null = 没放过，按提醒归，见 Lens.partOf */
    @SerialName("day_part") val dayPart: String? = null,
    @SerialName("created_at") val createdAt: Long = 0,
    @SerialName("updated_at") val updatedAt: Long = 0,
    val steps: List<Step> = emptyList(),
) {
    val isOpen get() = completedAt == null
    val urgent get() = importance >= 2 && isOpen
}

@Serializable
data class TodoList(
    val id: String,
    val name: String,
    @SerialName("is_default") val isDefault: Boolean = false,
    val color: String = "",
    val icon: String = "",
    val sort: String = "",
    @SerialName("sort_desc") val sortDesc: Boolean = false,
    val position: Double = 0.0,
    @SerialName("created_at") val createdAt: Long = 0,
)

@Serializable
data class Me(val id: String, val tz: String = DEFAULT_TZ, val settings: JsonObject = JsonObject(emptyMap()), val admin: Boolean = false)

/** GET /api/bootstrap 的样子，也是存在手机上的样子 */
@Serializable
data class Snapshot(val me: Me, val lists: List<TodoList>, val tasks: List<Task>, val cursor: Long = 0)

/** 内存里的一份数据。不可变：每次改动换一份新的 */
data class Data(val me: Me, val lists: List<TodoList>, val tasks: Map<String, Task>, val cursor: Long) {
    constructor(s: Snapshot) : this(s.me, s.lists, s.tasks.associateByTo(LinkedHashMap()) { it.id }, s.cursor)

    fun snapshot() = Snapshot(me, lists, tasks.values.toList(), cursor)

    val zone: ZoneId by lazy { zoneOf(me.tz) }
    val defaultList: TodoList? by lazy { lists.firstOrNull { it.isDefault } }
    val userLists: List<TodoList> by lazy {
        lists.filter { !it.isDefault }.sortedWith(compareBy<TodoList> { it.position }.thenBy { it.createdAt })
    }

    fun list(id: String) = lists.firstOrNull { it.id == id }
    /** 默认清单叫「任务」 */
    fun listName(id: String) = list(id)?.let { if (it.isDefault) "任务" else it.name } ?: ""

    fun put(t: Task) = copy(tasks = LinkedHashMap(tasks).apply { put(t.id, t) })
    fun dropTask(id: String) = if (id in tasks) copy(tasks = LinkedHashMap(tasks).apply { remove(id) }) else this
    inline fun edit(id: String, f: (Task) -> Task): Data = tasks[id]?.let { put(f(it)) } ?: this
    fun put(l: TodoList) = copy(lists = if (lists.any { it.id == l.id }) lists.map { if (it.id == l.id) l else it } else lists + l)
    fun dropList(id: String) = copy(lists = lists.filter { it.id != id }, tasks = tasks.filterValues { it.listId != id })

    // ---------- 设置（跟网页共用，存在服务端） ----------
    private fun prim(k: String) = me.settings[k] as? JsonPrimitive
    fun flag(k: String, dflt: Boolean): Boolean = prim(k)?.booleanOrNull ?: dflt
    fun str(k: String, dflt: String): String = prim(k)?.contentOrNull ?: dflt
    fun int(k: String, dflt: Int): Int = prim(k)?.intOrNull ?: dflt
    fun strings(k: String): List<String> =
        runCatching { me.settings[k]?.jsonArray?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } }.getOrNull() ?: emptyList()

    val lunarOn get() = flag("lunar", true)
    val holidaysOn get() = flag("holidays", true)
    val soundOn get() = flag("sound", true)
    /** 1 = 周一开头，0 = 周日 */
    val weekStart get() = int("week_start", 1)
    /** auto / light / dark */
    val theme get() = str("theme", "auto")
}

fun obj(vararg kv: Pair<String, Any?>): JsonObject = JsonObject(kv.associate { (k, v) -> k to toJson(v) })

fun toJson(v: Any?): JsonElement = when (v) {
    null -> kotlinx.serialization.json.JsonNull
    is JsonElement -> v
    is Boolean -> JsonPrimitive(v)
    is Number -> JsonPrimitive(v)
    is String -> JsonPrimitive(v)
    is List<*> -> kotlinx.serialization.json.JsonArray(v.map(::toJson))
    else -> error("不会转 JSON：${v::class}")
}
