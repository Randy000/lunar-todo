package com.randy.todo.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.randy.todo.core.*
import kotlinx.coroutines.launch
import java.time.LocalDate

private val CELL = 47.dp
private val PANE = CELL * 6 + 26.dp   // 日历那块的高度：切到农历 / 时间不跳
private fun pageOf(d: LocalDate) = (d.year - DATE_MIN.year) * 12 + d.monthValue - 1

/** 选日期（可按农历选）；time 给了就连时间一起选 */
@Composable fun DateSheet(value: String?, time: String?, onSave: (String, String) -> Unit) {
    val ui = LocalUi.current
    val done = LocalDone.current
    val scope = rememberCoroutineScope()
    val st by ui.engine.state.collectAsStateWithLifecycle()
    val today = st.today
    val data = st.data ?: return
    var sel by remember { mutableStateOf(value) }
    var at by remember { mutableStateOf(time ?: "09:00") }
    var pane by remember { mutableStateOf("solar") }
    val pager = rememberPagerState(pageOf((value ?: today).toDate())) { (DATE_MAX.year - DATE_MIN.year + 1) * 12 }
    fun show(d: String) { scope.launch { pager.animateScrollToPage(pageOf(d.toDate())) } }

    val shown = if (pane == "solar") LocalDate.of(DATE_MIN.year + pager.currentPage / 12, pager.currentPage % 12 + 1, 1) else (sel ?: today).toDate().withDayOfMonth(1)
    val a = Lunar.info(shown.iso())
    val b = Lunar.info(shown.plusMonths(1).minusDays(1).iso())
    Row(Modifier.fillMaxWidth().padding(start = 10.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Txt("${shown.year}年${shown.monthValue}月", T.strong.copy(fontSize = 17.sp), maxLines = 1)
            val m1 = lunarMonthName(a.lm, a.leap); val m2 = lunarMonthName(b.lm, b.leap)
            Txt("${a.gz}${a.zodiac}年 · ${if (m1 == m2) m1 else "$m1～$m2"}", T.small.copy(fontSize = 12.sp), C.muted, maxLines = 1)
        }
        Seg(listOf("solar" to "公历", "lunar" to "农历") + if (time != null) listOf("time" to at) else emptyList(), pane) { p ->
            if (p == "lunar" && sel == null) sel = today
            if (p == "solar") sel?.let { scope.launch { pager.scrollToPage(pageOf(it.toDate())) } }
            pane = p
        }
    }
    Box(Modifier.fillMaxWidth().height(PANE), contentAlignment = Alignment.Center) {
        when (pane) {
            "lunar" -> LunarWheels(sel ?: today) { sel = it }
            "time" -> TimeWheels(at) { at = it }
            else -> Column {
                val names = if (data.weekStart == 1) WD.toList() else listOf('日') + WD.take(6).toList()
                Row(Modifier.height(26.dp)) { for (n in names) Box(Modifier.weight(1f).fillMaxSize(), contentAlignment = Alignment.Center) { Txt("$n", T.small.copy(fontSize = 12.sp), if (n == '六' || n == '日') C.fest else C.muted) } }
                HorizontalPager(pager) { p -> Month(p, sel, today, data.weekStart == 1, data.holidaysOn) { sel = it; if (pageOf(it.toDate()) != p) show(it) } }
            }
        }
    }
    Column(Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, top = 8.dp)) {
        val s = sel
        if (s == null) Txt("还没选日期", T.small, C.muted, Modifier.height(40.dp))
        else {
            val x = Lunar.info(s)
            val past = time != null && "${s}T$at" <= minuteAt(System.currentTimeMillis() / 1000, data.zone)
            Txt(fullDate(s) + (if (time != null) " $at" else "") + if (past) "（已经过了）" else "", T.strong.copy(fontSize = 15.sp), if (past) C.danger else C.text)
            Txt(listOf("农历${x.gz}年${x.text}", x.fest, x.term, if (x.hol.isEmpty()) "" else "${x.holName}·${x.hol}").filter { it.isNotEmpty() }.joinToString(" · "), T.small, C.muted)
        }
    }
    Row(Modifier.fillMaxWidth().padding(top = 12.dp, start = 4.dp, end = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Btn("今天") { sel = today; if (pane == "solar") show(today) }
        Spacer(Modifier.weight(1f))
        Btn("取消") { done {} }
        Btn("保存", primary = true, enabled = sel != null) { done { onSave(sel!!, at) } }
    }
}

/** 一个月 6 行：公历日 + 一行小字（节日 > 节气 > 农历日，初一显示月名），角上休 / 班 */
@Composable private fun Month(page: Int, sel: String?, today: String, monday: Boolean, holidays: Boolean, onPick: (String) -> Unit) {
    val first = LocalDate.of(DATE_MIN.year + page / 12, page % 12 + 1, 1)
    val start = first.minusDays((if (monday) first.dayOfWeek.value - 1 else first.dayOfWeek.value % 7).toLong())
    Column {
        for (r in 0 until 6) Row {
            for (c in 0 until 7) {
                val day = start.plusDays(r * 7L + c)
                Box(Modifier.weight(1f).height(CELL)) { if (day in DATE_MIN..DATE_MAX) Day(day, day.monthValue != first.monthValue, sel, today, holidays, onPick) }
            }
        }
    }
}

@Composable private fun Day(day: LocalDate, out: Boolean, sel: String?, today: String, holidays: Boolean, onPick: (String) -> Unit) {
    val s = day.iso()
    val x = remember(s) { Lunar.info(s) }
    val on = s == sel
    Box(Modifier.fillMaxSize().padding(1.dp).clip(RoundedCornerShape(10.dp)).background(if (on) C.accent else Color.Transparent).clickable { onPick(s) }
        .semantics { contentDescription = "${fullDate(s)} 农历${x.text}"; selected = on }.alpha(if (out && !on) .38f else 1f), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Txt("${day.dayOfMonth}", T.body.copy(fontSize = 16.sp, lineHeight = 19.sp, fontWeight = if (s == today) FontWeight.Bold else FontWeight.Normal), if (on) Color.White else if (s == today) C.accent else C.text)
            Txt(x.label, T.tiny, if (on) Color.White else when (x.kind) { DayKind.FEST -> C.fest; DayKind.TERM -> C.term; DayKind.MONTH -> C.accent; else -> C.muted }, maxLines = 1)
        }
        if (holidays && x.hol.isNotEmpty()) Txt(x.hol, T.tiny.copy(fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold), if (on) Color.White else if (x.hol == "休") C.fest else C.muted, Modifier.align(Alignment.TopEnd).offset((-4).dp, 2.dp))
    }
}

/** 按农历选：年 / 月（含闰月）/ 日。换了年，这一年没有那个闰月就用同名普通月；没有三十就廿九 */
@Composable private fun LunarWheels(sel: String, onPick: (String) -> Unit) {
    val x = Lunar.info(sel)
    val years = remember { (LUNAR_YEAR0..LUNAR_YEAR1).toList() }  // 整张表：只放前后几十年的话，点「今天」跳出这个范围会崩
    val months = Lunar.months(x.ly)
    val mi = months.indexOfFirst { it.m == x.lm && it.leap == x.leap }
    fun set(ly: Int, m: Int, leap: Boolean, d: Int) {
        val ms = Lunar.months(ly)
        val mo = ms.firstOrNull { it.m == m && it.leap == leap } ?: ms.first { it.m == m }
        val s = Lunar.toSolar(ly, mo.m, minOf(d, mo.days), mo.leap)
        if (s.toDate() in DATE_MIN..DATE_MAX) onPick(s)
    }
    Row(Modifier.padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Wheel(years.map { "$it 年" }, years.indexOf(x.ly), Modifier.weight(1.2f)) { set(years[it], x.lm, x.leap, x.ld) }
        Wheel(months.map { lunarMonthName(it.m, it.leap) }, mi, Modifier.weight(1f)) { i -> months.getOrNull(i)?.let { set(x.ly, it.m, it.leap, x.ld) } }
        Wheel((1..months[mi].days).map(::lunarDayName), x.ld - 1, Modifier.weight(1f)) { set(x.ly, x.lm, x.leap, it + 1) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun TimeWheels(at: String, onPick: (String) -> Unit) {
    val h = at.substring(0, 2).toInt()
    val m = at.substring(3, 5).toInt()
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Wheel((0..23).map(::pad2), h, Modifier.width(96.dp)) { onPick("${pad2(it)}:${pad2(m)}") }
            Txt(":", T.head, C.muted, Modifier.padding(horizontal = 14.dp))
            Wheel((0..59).map(::pad2), m, Modifier.width(96.dp)) { onPick("${pad2(h)}:${pad2(it)}") }
        }
        FlowRow(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally)) {
            for (t in listOf("08:00", "09:00", "12:00", "15:00", "18:00", "21:00")) Chip(t, t == at) { onPick(t) }
        }
    }
}
