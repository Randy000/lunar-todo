package com.randy.todo

import com.ibm.icu.text.Collator
import com.ibm.icu.util.ULocale
import com.randy.todo.core.*
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Test
import java.security.MessageDigest

/** app 里照抄网页的那几份逻辑（农历显示、筛选排序分组），跟网页真代码跑出来的逐条比（android/tools/web_expect.mjs） */
class WebParityTest {
    companion object {
        val repo: String = System.getProperty("repo")!!
        val expect: JsonObject by lazy {
            val p = ProcessBuilder(System.getenv("NODE") ?: "node", "$repo/android/tools/web_expect.mjs").redirectError(ProcessBuilder.Redirect.INHERIT).start()
            val text = p.inputStream.readBytes().decodeToString()
            check(p.waitFor() == 0) { "web_expect.mjs 没跑成" }
            J.parseToJsonElement(text).jsonObject
        }
        val alpha: Comparator<String> = Collator.getInstance(ULocale("zh-Hans-CN")).let { c -> Comparator { a, b -> c.compare(a, b) } }
    }

    private fun dayLine(s: String): String {
        val x = Lunar.info(s)
        val t = Lunar.tag(s)
        fun k(d: DayKind) = when (d) { DayKind.FEST -> "fest"; DayKind.TERM -> "term"; DayKind.MONTH -> "month"; DayKind.NONE -> "" }
        return listOf(s, x.ly, x.lm, x.ld, if (x.leap) 1 else 0, x.text, x.fest, x.term, x.label, k(x.kind), x.hol, x.holName, x.gz, x.zodiac,
            t.text, k(t.kind), weekday(s)).joinToString("|")
    }

    private fun yearText(y: Int) = generateSequence("$y-01-01") { addDays(it, 1) }.takeWhile { it.startsWith("$y-") }.joinToString("\n") { dayLine(it) }

    @Test fun everyDay1901to2099() {
        val years = expect["lunar"]!!.jsonObject["years"]!!.jsonObject
        assertEquals(199, years.size)
        val bad = years.filter { (y, h) ->
            MessageDigest.getInstance("SHA-256").digest(yearText(y.toInt()).toByteArray()).joinToString("") { "%02x".format(it) }.take(16) != h.jsonPrimitive.content
        }.keys
        assertEquals("对不上的年份（node android/tools/web_expect.mjs --year 看原文）", emptySet<String>(), bad)
    }

    @Test fun lunarToSolarRoundTrip() {
        for (ly in 1901..2098) for (m in Lunar.months(ly)) for (d in listOf(1, 15, m.days)) {
            val s = Lunar.toSolar(ly, m.m, d, m.leap)
            val x = Lunar.info(s)
            assertEquals(listOf(ly, m.m, d, m.leap), listOf(x.ly, x.lm, x.ld, x.leap))
        }
    }

    @Test fun relativeDays() = expect["lunar"]!!.jsonObject["rel"]!!.jsonArray.forEach { row ->
        val (d, today, rel, full) = row.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(rel, relDay(d, today))
        assertEquals(full, fullDate(d))
    }

    private fun ids(e: JsonElement) = e.jsonArray.map { it.jsonPrimitive.content }
    private fun ids(a: List<Task>) = a.map { it.id }

    @Test fun viewsSortsGroupsCounts() {
        var checked = 0
        expect["views"]!!.jsonArray.forEachIndexed { n, c0 ->
            val c = c0.jsonObject
            val today = c["today"]!!.jsonPrimitive.content
            val data = Data(J.decodeFromJsonElement<Snapshot>(c["data"]!!))
            val lens = Lens(data, today, alpha)
            for ((key, v0) in c["views"]!!.jsonObject) {
                val v = v0.jsonObject
                val view = View.of(key)!!
                val r = lens.tasks(view)
                assertEquals("#$n $key 没完成", ids(v["open"]!!), ids(r.open))
                assertEquals("#$n $key 已完成", ids(v["done"]!!), ids(r.done))
                assertEquals("#$n $key 排序", v["sort"]!!.jsonPrimitive.content to v["desc"]!!.jsonPrimitive.boolean, lens.viewSort(view).let { it.key to it.desc })
                checked++
            }
            for ((q, v) in c["search"]!!.jsonObject) {
                val r = lens.search(q)
                assertEquals("#$n 搜「$q」", listOf(ids(v.jsonArray[0]), ids(v.jsonArray[1])), listOf(ids(r.open), ids(r.done)))
            }
            val k = c["counts"]!!.jsonObject
            fun i(x: String) = k[x]!!.jsonPrimitive.int
            assertEquals("#$n 计数", listOf(i("myday"), i("important"), i("planned"), i("open"), i("overdue")),
                lens.counts.run { listOf(myday, important, planned, open, overdue) })
            assertEquals("#$n 各清单计数", k["lists"]!!.jsonObject.mapValues { it.value.jsonPrimitive.int }, lens.counts.lists)
            assertEquals("#$n 还没做", c["openGroups"]!!.jsonArray.map { ids(it) }, lens.openGroups().run { listOf(overdue, this.today, noDate, upcoming, later).map { ids(it) } })
            assertEquals("#$n 我的一天的时段", c["dayParts"]!!.jsonArray.map { g -> Triple(g.jsonArray[0].jsonPrimitive.content, g.jsonArray[1].jsonPrimitive.content, ids(g.jsonArray[2])) },
                lens.dayParts(lens.tasks(View.MyDay).open).map { Triple(it.key, it.name, ids(it.tasks)) })
            assertEquals("#$n 计划内", c["plannedGroups"]!!.jsonArray.map { g -> Triple(g.jsonArray[0].jsonPrimitive.content, g.jsonArray[1].jsonPrimitive.content, ids(g.jsonArray[2])) },
                lens.plannedGroups(lens.tasks(View.Planned).open).map { Triple(it.key, it.name, ids(it.tasks)) })
            assertEquals("#$n 建议", c["suggestions"]!!.jsonArray.map { g -> g.jsonArray[0].jsonPrimitive.content to ids(g.jsonArray[1]) },
                lens.suggestions().map { it.name to ids(it.tasks) })
            assertEquals("#$n 自建清单", ids(c["userLists"]!!), data.userLists.map { it.id })
            for ((id, p) in c["pred"]!!.jsonObject) {
                val t = data.tasks.getValue(id)
                val flags = listOf(lens.inMyDay(t), lens.pinnedMyDay(t), lens.dueMyDay(t), lens.isOverdue(t), lens.canPostpone(t), lens.postponeMovesDue(t), t.urgent)
                assertEquals("#$n $id", p.jsonArray[0].jsonPrimitive.content, flags.joinToString("") { if (it) "1" else "0" })
                for ((j, to) in listOf("tomorrow", "today").withIndex()) {
                    val x = t.postponed(to, today, 0, data.zone)
                    assertEquals("#$n $id 推迟到 $to", p.jsonArray[j + 1].jsonArray.map { it.jsonPrimitive.contentOrNull }, listOf(x.due, x.myDay, x.remindAt))
                }
                assertEquals("#$n $id 时段、放到各时段存什么", p.jsonArray[3].jsonArray.map { it.jsonPrimitive.contentOrNull }, listOf(lens.partOf(t)) + PARTS.map { lens.partValue(t, it.first) })
            }
        }
        check(checked > 300) { "只比了 $checked 个视图" }
    }

    @Test fun headButtonOrder() {
        fun order(json: String) = Lens(Data(Me("1", settings = J.parseToJsonElement(json).jsonObject), emptyList(), emptyMap(), 0), "2026-12-15", alpha).headOrder()
        assertEquals(HEAD_BTNS, order("{}"))
        assertEquals(listOf("sort", "suggest", "complete-many", "postpone-all"), order("""{"head_order":["sort","nope","suggest"]}"""))
    }
}
