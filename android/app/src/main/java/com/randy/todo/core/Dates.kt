package com.randy.todo.core

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

// 日期一律是 "YYYY-MM-DD" 字符串、提醒是 "YYYY-MM-DDTHH:MM"，按「用户时区」（me.tz）解释，跟接口、网页一样；不用手机时区。

const val WD = "一二三四五六日"
const val DEFAULT_TZ = "Asia/Shanghai"
val DATE_MIN: LocalDate = LocalDate.of(1901, 1, 1)
val DATE_MAX: LocalDate = LocalDate.of(2099, 12, 31)

fun ymd(y: Int, m: Int, d: Int): String {
    val c = CharArray(10)
    c[0] = '0' + y / 1000; c[1] = '0' + y / 100 % 10; c[2] = '0' + y / 10 % 10; c[3] = '0' + y % 10
    c[4] = '-'; c[5] = '0' + m / 10; c[6] = '0' + m % 10
    c[7] = '-'; c[8] = '0' + d / 10; c[9] = '0' + d % 10
    return String(c)
}

fun LocalDate.iso(): String = ymd(year, monthValue, dayOfMonth)
fun String.toDate(): LocalDate = LocalDate.of(substring(0, 4).toInt(), substring(5, 7).toInt(), substring(8, 10).toInt())

fun addDays(s: String, n: Int): String = s.toDate().plusDays(n.toLong()).iso()

/** b - a，天数 */
fun diffDays(a: String, b: String): Int = ChronoUnit.DAYS.between(a.toDate(), b.toDate()).toInt()

/** 0 = 周一 */
fun weekday(s: String): Int = s.toDate().dayOfWeek.value - 1
fun wdName(s: String): String = "周" + WD[weekday(s)]

/** 下周一（今天就是周一也算下一个） */
fun nextMonday(s: String): String = addDays(s, 7 - weekday(s))

fun zoneOf(tz: String?): ZoneId = runCatching { ZoneId.of(tz ?: DEFAULT_TZ) }.getOrDefault(ZoneId.of(DEFAULT_TZ))

fun localAt(epochSec: Long, zone: ZoneId): ZonedDateTime = Instant.ofEpochSecond(epochSec).atZone(zone)
fun dateAt(epochSec: Long, zone: ZoneId): String = localAt(epochSec, zone).toLocalDate().iso()

/** 到分钟的本地时间 "YYYY-MM-DDTHH:MM" */
fun minuteAt(epochSec: Long, zone: ZoneId): String = fmt(localAt(epochSec, zone).toLocalDateTime())
fun fmt(t: LocalDateTime): String = "${t.toLocalDate().iso()}T${pad2(t.hour)}:${pad2(t.minute)}"
fun pad2(n: Int): String = if (n < 10) "0$n" else "$n"

fun String.toLocalDateTime(): LocalDateTime =
    LocalDateTime.of(substring(0, 10).toDate(), java.time.LocalTime.of(substring(11, 13).toInt(), substring(14, 16).toInt()))

/** 用户时区的墙上时间 → UTC 秒 */
fun epochOf(local: String, zone: ZoneId): Long = local.toLocalDateTime().atZone(zone).toEpochSecond()

/** 「今天」「明天」「昨天」「11月20日 周五」「2027年2月6日」—— 跟网页 cal.js 的 relDay 一样 */
fun relDay(s: String, today: String): String {
    when (diffDays(today, s)) { 0 -> return "今天"; 1 -> return "明天"; -1 -> return "昨天" }
    val d = s.toDate()
    if (d.year != today.toDate().year) return "${d.year}年${d.monthValue}月${d.dayOfMonth}日"
    return "${d.monthValue}月${d.dayOfMonth}日 ${wdName(s)}"
}

fun fullDate(s: String): String { val d = s.toDate(); return "${d.year}年${d.monthValue}月${d.dayOfMonth}日 ${wdName(s)}" }
