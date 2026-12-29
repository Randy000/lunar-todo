package com.randy.todo.core

import java.time.LocalDate
import java.time.temporal.ChronoUnit

// 农历 / 节气 / 节假日：只用来「看」，排重复一律由服务端算。表在 LunarTable.kt（从后端的 lunar_python 生成）。
// 跟网页 cal.js 的 info() 逐日比过（WebParityTest，1901–2099 每一天）。

val LUNAR_MONTH_NAMES = listOf("正", "二", "三", "四", "五", "六", "七", "八", "九", "十", "冬", "腊")
val TERMS = listOf("小寒", "大寒", "立春", "雨水", "惊蛰", "春分", "清明", "谷雨", "立夏", "小满", "芒种", "夏至",
    "小暑", "大暑", "立秋", "处暑", "白露", "秋分", "寒露", "霜降", "立冬", "小雪", "大雪", "冬至")
private const val NUM = "一二三四五六七八九十"

fun lunarDayName(d: Int): String = when {
    d <= 10 -> "初${NUM[d - 1]}"
    d < 20 -> "十${NUM[d - 11]}"
    d == 20 -> "二十"
    d < 30 -> "廿${NUM[d - 21]}"
    else -> "三十"
}

fun lunarMonthName(m: Int, leap: Boolean): String = (if (leap) "闰" else "") + LUNAR_MONTH_NAMES[m - 1] + "月"

data class LunarMonth(val m: Int, val leap: Boolean, val days: Int, val first: LocalDate)

enum class DayKind { NONE, FEST, TERM, MONTH }

class DayInfo(
    val ly: Int, val lm: Int, val ld: Int, val leap: Boolean,
    /** 十月十二 / 闰六月初一 */
    val text: String,
    val fest: String, val term: String,
    /** 日历格子里那一行小字：节日 > 节气 > 初一显示月名 > 农历日 */
    val label: String, val kind: DayKind,
    /** 「休」「班」或空 */
    val hol: String, val holName: String,
    /** 丙午 / 马 */
    val gz: String, val zodiac: String,
)

/** 任务行上日期后面那截农历：节日 / 节气优先，否则「十月十二」 */
class LunarTag(val text: String, val kind: DayKind)

object Lunar {
    private const val MW = 22  // LUNAR_MONTHS 一年的宽度
    private val FEST = mapOf(101 to "春节", 115 to "元宵", 202 to "龙头", 505 to "端午", 707 to "七夕", 815 to "中秋",
        909 to "重阳", 1208 to "腊八")
    private val SOLAR_FEST = mapOf(101 to "元旦", 308 to "妇女节", 501 to "劳动节", 504 to "青年节", 601 to "儿童节",
        701 to "建党节", 801 to "建军节", 910 to "教师节", 1001 to "国庆")
    private const val GAN = "甲乙丙丁戊己庚辛壬癸"
    private const val ZHI = "子丑寅卯辰巳午未申酉戌亥"
    private const val ZODIAC = "鼠牛虎兔龙蛇马羊猴鸡狗猪"

    private val years = arrayOfNulls<List<LunarMonth>>(LUNAR_YEAR1 - LUNAR_YEAR0 + 1)
    private val cache = HashMap<String, DayInfo>()
    private val holidays: Map<String, Pair<Boolean, String>> by lazy {
        val names = HOLIDAY_NAMES.split(",")
        HashMap<String, Pair<Boolean, String>>().apply {
            for (row in HOLIDAYS) {
                val y = row.substring(0, 4)
                for (i in 4 until row.length step 6) {
                    put("$y-${row.substring(i, i + 2)}-${row.substring(i + 2, i + 4)}",
                        (row[i + 5] == '+') to names[row[i + 4].digitToInt(36)])
                }
            }
        }
    }

    /** 农历某年的各月（含闰月），按先后 */
    fun months(ly: Int): List<LunarMonth> {
        val i = ly - LUNAR_YEAR0
        require(i in years.indices) { "农历 $ly 年不在表里" }
        years[i]?.let { return it }
        val s = LUNAR_MONTHS.substring(i * MW, i * MW + MW)
        var d = LocalDate.of(s.substring(0, 4).toInt(), s.substring(4, 6).toInt(), s.substring(6, 8).toInt())
        val leap = s[8].digitToInt(16)
        val out = ArrayList<LunarMonth>(13)
        var k = 9
        for (m in 1..12) for (lp in if (m == leap) listOf(false, true) else listOf(false)) {
            val days = if (s[k++] == '1') 30 else 29
            out += LunarMonth(m, lp, days, d)
            d = d.plusDays(days.toLong())
        }
        years[i] = out
        return out
    }

    fun toSolar(ly: Int, m: Int, d: Int, leap: Boolean): String =
        months(ly).first { it.m == m && it.leap == leap }.first.plusDays(d - 1L).iso()

    private fun termOn(d: LocalDate): String {
        val y = d.year - TERM_YEAR0
        if (y < 0 || d.year > TERM_YEAR1) return ""
        val i = (d.monthValue - 1) * 2
        for (k in i..i + 1) if (SOLAR_TERMS[y * 24 + k].digitToInt(36) == d.dayOfMonth) return TERMS[k]
        return ""
    }

    fun info(s: String): DayInfo = synchronized(cache) { cache.getOrPut(s) { compute(s) } }

    private fun compute(s: String): DayInfo {
        val d = s.toDate()
        // 农历 y 年从公历 y 年 1～2 月开始，所以要么在 d.year 年，要么在上一年
        val ly = if (d.year <= LUNAR_YEAR1 && !d.isBefore(months(d.year)[0].first)) d.year else d.year - 1
        val mo = months(ly).last { !it.first.isAfter(d) }
        val ld = ChronoUnit.DAYS.between(mo.first, d).toInt() + 1
        val mName = lunarMonthName(mo.m, mo.leap)
        val dName = lunarDayName(ld)
        val lunarFest = when {
            !mo.leap && FEST.containsKey(mo.m * 100 + ld) -> FEST.getValue(mo.m * 100 + ld)
            mo.m == 12 && ld == mo.days && months(ly).last() === mo -> "除夕"
            else -> ""
        }
        val fest = lunarFest.ifEmpty { SOLAR_FEST[d.monthValue * 100 + d.dayOfMonth] ?: "" }
        val term = termOn(d)
        val hol = holidays[s]
        return DayInfo(
            ly, mo.m, ld, mo.leap, mName + dName, fest, term,
            label = fest.ifEmpty { term.ifEmpty { if (ld == 1) mName else dName } },
            kind = when {
                fest.isNotEmpty() -> DayKind.FEST
                term.isNotEmpty() -> DayKind.TERM
                ld == 1 -> DayKind.MONTH
                else -> DayKind.NONE
            },
            hol = if (hol == null) "" else if (hol.first) "班" else "休",
            holName = hol?.second ?: "",
            gz = "${GAN[(ly - 4) % 10]}${ZHI[(ly - 4) % 12]}", zodiac = "${ZODIAC[(ly - 4) % 12]}",
        )
    }

    fun tag(s: String): LunarTag {
        val x = info(s)
        return LunarTag(x.fest.ifEmpty { x.term.ifEmpty { x.text } }, if (x.kind == DayKind.MONTH) DayKind.NONE else x.kind)
    }
}
