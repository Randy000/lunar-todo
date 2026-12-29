package com.randy.todo.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.randy.todo.core.*
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.time.Month

/** 自定义重复（照网页 repeatui.js）。只拼规则，「接下来是哪几天」问服务端 */
internal data class Custom(
    val tab: String = "solar", val every: Int = 1, val unit: String = "week", val lunit: String = "month", val weekdays: Set<Int>, val day: Int, val month: Int,
    val ldays: Set<Int>, val lmonth: Int, val lday: Int, val leap: Boolean, val term: String,
) {
    fun rule(): JsonObject = when (tab) {
        "workday" -> obj("freq" to "workday")
        "term" -> obj("freq" to "term", "every" to every, "term" to term)
        "lunar" -> if (lunit == "month") obj("freq" to "lunar_month", "every" to every, "ldays" to ldays.sorted())
            else obj("freq" to "lunar_year", "every" to every, "lmonth" to lmonth, "lday" to lday, "leap" to leap)
        else -> when (unit) {
            "day" -> obj("freq" to "day", "every" to every)
            "week" -> obj("freq" to "week", "every" to every, "weekdays" to weekdays.sorted())
            "month" -> obj("freq" to "month", "every" to every, "day" to day)
            else -> obj("freq" to "year", "every" to every, "month" to month, "day" to day)
        }
    }

    /** 手上就看得出不行的，说法照 repeat.py 的 normalize()。⚠️ 别只靠预览拦：没网时拿不到预览，存了出去，联网后服务端不收，整条新任务都没了 */
    fun bad(): String? = when {
        tab == "solar" && unit == "week" && weekdays.isEmpty() -> "星期至少选一个"
        tab == "solar" && unit == "year" && day > Month.of(month).maxLength() -> "$month 月没有 $day 日"
        tab == "lunar" && lunit == "month" && ldays.isEmpty() -> "农历日至少选一个"
        else -> null
    }

    companion object {
        fun of(base: String, r: JsonObject?): Custom {
            val x = Lunar.info(base)
            val d = base.toDate()
            val st = Custom(weekdays = setOf(weekday(base) + 1), day = d.dayOfMonth, month = d.monthValue, ldays = setOf(x.ld), lmonth = x.lm, lday = x.ld, leap = x.leap, term = x.term.ifEmpty { "冬至" })
            if (r == null) return st
            fun i(k: String) = (r[k] as? JsonPrimitive)?.intOrNull
            fun set(k: String) = runCatching { r[k]?.jsonArray?.mapNotNull { it.jsonPrimitive.intOrNull }?.toSet() }.getOrNull()
            val s = st.copy(every = i("every") ?: 1)
            return when (val f = (r["freq"] as? JsonPrimitive)?.contentOrNull) {
                "day", "week", "month", "year" -> s.copy(unit = f, weekdays = set("weekdays") ?: s.weekdays, day = i("day") ?: s.day, month = i("month") ?: s.month)
                "lunar_month" -> s.copy(tab = "lunar", lunit = "month", ldays = set("ldays") ?: s.ldays)
                "lunar_year" -> s.copy(tab = "lunar", lunit = "year", lmonth = i("lmonth") ?: s.lmonth, lday = i("lday") ?: s.lday, leap = (r["leap"] as? JsonPrimitive)?.booleanOrNull ?: false)
                "term" -> s.copy(tab = "term", term = (r["term"] as? JsonPrimitive)?.contentOrNull ?: s.term)
                "workday" -> s.copy(tab = "workday")
                else -> s
            }
        }
    }
}

private sealed interface Preview { class Ok(val p: RepeatPreview) : Preview; class Bad(val why: String) : Preview; data object Offline : Preview }

@OptIn(ExperimentalLayoutApi::class)
@Composable fun ColumnScope.RepeatSheet(base: String, current: JsonObject?, onSet: (JsonObject?, String) -> Unit) {
    val ui = LocalUi.current
    val done = LocalDone.current
    var s by remember { mutableStateOf(Custom.of(base, current)) }
    val rule = remember(s) { s.rule() }
    val bad = s.bad()
    var got by remember { mutableStateOf<Pair<JsonObject, Preview>?>(null) }  // 哪条规则问到了什么
    LaunchedEffect(rule) {
        if (bad != null) return@LaunchedEffect
        delay(200)
        got = rule to try { Preview.Ok(ui.engine.previewRepeat(rule, base)) } catch (e: Refused) { Preview.Bad(e.message!!) } catch (e: IOException) { Preview.Offline }
    }
    // null = 这条规则还没问到：手上那份是改之前的，淡着显示，不能当成现在的存下去
    val pv = if (bad != null) Preview.Bad(bad) else got?.takeIf { it.first == rule }?.second
    SheetTitle("自定义重复")
    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 8.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Seg(listOf("solar" to "公历", "lunar" to "农历", "term" to "节气", "workday" to "工作日"), s.tab) { s = s.copy(tab = it) }
        when (s.tab) {
            "solar" -> {
                Every(s.every, { s = s.copy(every = it) }) { Seg(listOf("day" to "天", "week" to "周", "month" to "个月", "year" to "年"), s.unit) { u -> s = s.copy(unit = u) } }
                when (s.unit) {
                    "week" -> Picks((1..7).toList(), { "${WD[it - 1]}" }, { it in s.weekdays }, 7) { s = s.copy(weekdays = s.weekdays.flip(it)) }
                    "month" -> { Picks((1..31).toList(), { "$it" }, { it == s.day }, 7) { s = s.copy(day = it) }; Note("没有这一天的月份用月底。") }
                    "year" -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Wheel((1..12).map { "$it 月" }, s.month - 1, Modifier.weight(1f)) { s = s.copy(month = it + 1) }
                        Wheel((1..31).map { "$it 日" }, s.day - 1, Modifier.weight(1f)) { s = s.copy(day = it + 1) }
                    }
                }
            }
            "lunar" -> {
                Every(s.every, { s = s.copy(every = it) }) { Seg(listOf("month" to "个农历月", "year" to "年（农历）"), s.lunit) { u -> s = s.copy(lunit = u) } }
                if (s.lunit == "month") {
                    Picks((1..30).toList(), ::lunarDayName, { it in s.ldays }, 6) { s = s.copy(ldays = s.ldays.flip(it)) }
                    Note("闰月也算一个月；小月没有三十，就用廿九。")
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Wheel(LUNAR_MONTH_NAMES.map { it + "月" }, s.lmonth - 1, Modifier.weight(1f)) { s = s.copy(lmonth = it + 1) }
                        Wheel((1..30).map(::lunarDayName), s.lday - 1, Modifier.weight(1f)) { s = s.copy(lday = it + 1) }
                    }
                    Chip("按闰月", s.leap, icon = if (s.leap) Ic.check else null) { s = s.copy(leap = !s.leap) }
                    Note("按闰月：那年有这个闰月就用闰月，没有就用同名的普通月。小月没有三十，就用廿九。")
                }
            }
            "term" -> { Every(s.every, { s = s.copy(every = it) }) { Txt("年的", color = C.muted) }; Picks(TERMS, { it }, { it == s.term }, 6) { s = s.copy(term = it) } }
            else -> Note("按国家公布的法定节假日和调休排：放假跳过、调休的周末照样上班。还没公布的年份按周一到周五。")
        }
    }
    Column(Modifier.padding(start = 6.dp, end = 6.dp, top = 12.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(C.bg).heightIn(min = 64.dp).padding(horizontal = 14.dp, vertical = 10.dp).alpha(if (pv == null) .4f else 1f)) {
        val st by ui.engine.state.collectAsStateWithLifecycle()
        when (val p = pv ?: got?.second) {
            null -> Txt("…", T.small, C.muted)
            Preview.Offline -> Txt("没连上网，看不了接下来是哪几天。可以先存，联网后服务端再排。", T.small, C.muted)
            is Preview.Bad -> Txt(p.why, T.small, C.danger)
            is Preview.Ok -> { Txt(p.p.text, T.strong.copy(fontSize = T.small.fontSize * 1.12f)); Txt("接下来：" + p.p.dates.joinToString("、") { "${relDay(it, st.today)}（${Lunar.tag(it).text}）" }, T.small, C.muted, Modifier.padding(top = 3.dp)) }
        }
    }
    Row(Modifier.fillMaxWidth().padding(top = 12.dp, start = 4.dp, end = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Spacer(Modifier.weight(1f))
        Btn("取消") { done {} }
        Btn("保存", primary = true, enabled = pv !is Preview.Bad) { done { onSet(rule, (pv as? Preview.Ok)?.p?.text ?: "") } }
    }
}

private fun Set<Int>.flip(v: Int) = if (v in this) this - v else this + v

@Composable private fun Note(s: String) = Txt(s, T.small, C.muted)

@Composable private fun Every(n: Int, onChange: (Int) -> Unit, unit: @Composable () -> Unit) = Row(verticalAlignment = Alignment.CenterVertically) {
    Txt("每")
    IconBtn(Ic.minus, "少一点", enabled = n > 1) { onChange(n - 1) }
    Txt("$n", T.strong, modifier = Modifier.width(26.dp), align = TextAlign.Center)
    IconBtn(Ic.plus, "多一点", enabled = n < 99) { onChange(n + 1) }
    Spacer(Modifier.width(4.dp))
    unit()
}

/** 一排排小格子：单选 / 多选 */
@Composable private fun <V> Picks(all: List<V>, name: (V) -> String, on: (V) -> Boolean, cols: Int, onPick: (V) -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
    for (line in all.chunked(cols)) Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        for (v in line) {
            val yes = on(v)
            Box(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(if (yes) C.accent else C.bg).clickable { onPick(v) }.semantics { selected = yes }.defaultMinSize(minHeight = 40.dp), contentAlignment = Alignment.Center) {
                Txt(name(v), T.small.copy(fontSize = T.small.fontSize * 1.06f), if (yes) Color.White else C.text, maxLines = 1)
            }
        }
        repeat(cols - line.size) { Spacer(Modifier.weight(1f)) }
    }
}
