package com.randy.todo

import com.randy.todo.core.*
import com.randy.todo.ui.dropped
import com.randy.todo.ui.droppedMyDay
import com.randy.todo.ui.partKeys
import org.junit.Assert.assertEquals
import org.junit.Test

/** 到点该响哪几条（闹钟和通知在真机 / 模拟器上测） */
class RemindTest {
    private val me = Me(id = "1", tz = "Asia/Shanghai")
    private val list = TodoList(id = "l", name = "任务", isDefault = true)
    private fun at(s: String) = epochOf(s, zoneOf("Asia/Shanghai"))
    private fun t(id: String, remind: String?, reminded: Boolean = false, done: Boolean = false, follow: List<String> = emptyList()) =
        Task(id = id, listId = "l", title = id, remindAt = remind, reminded = reminded, completedAt = if (done) 1 else null, followUp = if (follow.isEmpty()) null else FollowUp(60, follow.size, follow))
    private fun d(vararg t: Task) = Data(me, listOf(list), t.associateBy { it.id }, 0)
    private fun List<Ring>.ids() = map { it.task.id }
    private val since = at("2026-12-15T08:00")

    @Test fun ringsOnceAtTheMinute() {
        val x = d(t("a", "2026-12-15T09:00"))
        val log = RingLog(since)
        assertEquals(emptyList<String>(), x.ringsDue(log, at("2026-12-15T09:00") - 1).ids())
        assertEquals(listOf("a"), x.ringsDue(log, at("2026-12-15T09:00")).ids())
        assertEquals(emptyList<String>(), x.ringsDue(log.copy(fired = mapOf("a" to "2026-12-15T09:00")), at("2026-12-15T09:01")).ids())
    }

    /** 「10 分钟后」：改了时间就再响 */
    @Test fun laterTimeRingsAgain() {
        val log = RingLog(since, mapOf("a" to "2026-12-15T09:00"))
        assertEquals(listOf("a"), d(t("a", "2026-12-15T09:10")).ringsDue(log, at("2026-12-15T09:10")).ids())
    }

    @Test fun skipsDoneOldAndAlreadyPast() {
        val log = RingLog(since)
        val now = at("2026-12-15T12:00")
        assertEquals(emptyList<String>(), d(t("完成了", "2026-12-15T09:00", done = true), t("没提醒", null),
            t("设的时候就过了点", "2026-12-15T09:00", reminded = true), t("登录以前的", "2026-12-15T07:59")).ringsDue(log, now).ids())
        // 关机两天：24 小时以前的不补
        assertEquals(listOf("昨天下午"), d(t("前天", "2026-12-15T09:00"), t("昨天下午", "2026-12-16T15:00")).ringsDue(log, at("2026-12-17T10:00")).ids())
    }

    /** 跟进：攒了几次只响最近的那次 */
    @Test fun followUps() {
        val x = d(t("a", "2026-12-15T09:00", follow = listOf("2026-12-15T10:00", "2026-12-15T11:00")))
        val r = x.ringsDue(RingLog(since), at("2026-12-15T10:30")).single()
        assertEquals("2026-12-15T10:00" to true, r.time to r.follow)
        assertEquals(listOf(at("2026-12-15T11:00")), x.ringTimes(at("2026-12-15T10:30"), 8))
        assertEquals(listOf("2026-12-15T11:00"), x.ringsDue(RingLog(since, mapOf("a" to "2026-12-15T10:00")), at("2026-12-15T11:00")).map { it.time })
    }

    @Test fun schedulesNearestFirst() {
        val x = d(t("a", "2026-12-20T09:00"), t("b", "2026-12-16T09:00"), t("c", "2026-12-16T09:00"), t("d", "2026-12-18T09:00"), t("过了", "2026-12-14T09:00"))
        assertEquals(listOf("2026-12-16T09:00", "2026-12-18T09:00").map(::at), x.ringTimes(since, 2))
    }

    /** 手机时区是伦敦，账号时区是上海：按账号的时区响 */
    @Test fun usesAccountZone() = assertEquals(1797296400L, d(t("a", "2026-12-15T09:00")).ringTimes(0, 1).single())

    /** 响过 → 完成 → 点撤销：别再响一遍。满一天的才忘掉，那时候反正也不补响了 */
    @Test fun undoDoesNotRingAgain() {
        val log = RingLog(since, mapOf("a" to "2026-12-15T09:00", "前天的" to "2026-12-14T09:04"))
        val now = at("2026-12-15T09:05")
        val kept = log.prune(d(t("a", "2026-12-15T09:00", done = true)), now)
        assertEquals(setOf("a"), kept.fired.keys)
        assertEquals(emptyList<String>(), d(t("a", "2026-12-15T09:00")).ringsDue(kept, now).ids())
        for (later in listOf("2026-12-16T08:59", "2026-12-16T09:00", "2026-12-16T09:01").map(::at))
            assertEquals(emptyList<String>(), d(t("a", "2026-12-15T09:00")).let { it.ringsDue(kept.prune(it, later), later).ids() })
    }

    /** 设的时候提醒就过了点：过了的跟进也不补，从服务端给的 next 那次响起 */
    @Test fun pastFollowUpsStayQuiet() {
        val slots = listOf("2026-12-15T09:30", "2026-12-15T10:00", "2026-12-15T10:30")
        fun x(next: String?) = d(t("a", "2026-12-15T09:00", reminded = true).copy(followUp = FollowUp(30, 3, slots, next)))
        assertEquals(emptyList<String>(), x(slots[2]).ringsDue(RingLog(since), at("2026-12-15T10:15")).ids())
        assertEquals(listOf(slots[2]), x(slots[2]).ringsDue(RingLog(since), at("2026-12-15T10:30")).map { it.time })
        assertEquals(listOf(at(slots[2])), x(slots[2]).ringTimes(since, 8))
        assertEquals("都过了", emptyList<Long>(), x(null).ringTimes(since, 8))
    }

    /** 拖动排序松手：拖到一半在别处没了的不带着发；跟现在一样的不发 */
    @Test fun droppedOrder() {
        val now = listOf("a", "b", "c")
        assertEquals(null, dropped(null, now))
        assertEquals(null, dropped(now, now))
        assertEquals(listOf("b", "a", "c"), dropped(listOf("b", "a", "c"), now))
        assertEquals(listOf("c", "a"), dropped(listOf("c", "没了", "a"), listOf("a", "c")))
        assertEquals("只是少了一条，没挪", null, dropped(listOf("a", "没了", "c"), listOf("a", "c")))
        assertEquals("多了一条新的，没挪", null, dropped(now, listOf("新来的") + now))
        assertEquals(null, dropped(listOf("没了"), emptyList()))
    }

    /** 「我的一天」松手：上面最近的标题 = 进了哪个时段；换了时段，顺序没变也一起存 */
    @Test fun droppedIntoPart() {
        fun x(id: String, at: String? = null, part: String? = null, pos: Double) =
            Task(id, "list", id, myDay = "2026-12-15", remindAt = at, dayPart = part, mydayPos = pos)
        val tasks = listOf(x("a", pos = 1.0), x("b", pos = 2.0), x("c", "2026-12-15T15:00", pos = 3.0), x("d", part = "evening", pos = 4.0))
        val lens = Lens(Data(Me("1"), emptyList(), tasks.associateBy { it.id }, 0), "2026-12-15", compareBy { it })
        val keys = partKeys(lens, lens.tasks(View.MyDay).open)
        assertEquals(listOf("h:", "a", "b", "h:morning", "h:noon", "h:afternoon", "c", "h:evening", "d"), keys)
        assertEquals(emptyList<String>(), partKeys(lens, emptyList()))
        fun part(id: String, v: String?) = Op.PatchTask(id, obj("day_part" to v))
        fun order(vararg ids: String) = Op.Reorder("myday", ids.toList())
        fun drop(id: String, vararg k: String) = droppedMyDay(k.toList(), id, lens)

        assertEquals("没动过", emptyList<Op>(), droppedMyDay(null, "a", lens))
        assertEquals("拖一圈放回去", emptyList<Op>(), droppedMyDay(keys, "a", lens))
        assertEquals("同一组里换顺序", listOf(order("b", "a", "c", "d")), drop("a", "h:", "b", "a", "h:morning", "h:noon", "h:afternoon", "c", "h:evening", "d"))
        assertEquals("进空组，顺序没变也存", listOf(part("b", "noon"), order("a", "b", "c", "d")), drop("b", "h:", "a", "h:morning", "h:noon", "b", "h:afternoon", "c", "h:evening", "d"))
        assertEquals("拖到最后", listOf(part("a", "evening"), order("b", "c", "d", "a")), drop("a", "h:", "b", "h:morning", "h:noon", "h:afternoon", "c", "h:evening", "d", "a"))
        assertEquals("有提醒的放回没安排", listOf(part("c", "none"), order("a", "c", "b", "d")), drop("c", "h:", "a", "c", "b", "h:morning", "h:noon", "h:afternoon", "h:evening", "d"))
        assertEquals("没提醒的放回没安排 = 不手动放", listOf(part("d", null), order("d", "a", "b", "c")), drop("d", "h:", "d", "a", "b", "h:morning", "h:noon", "h:afternoon", "c", "h:evening"))
        assertEquals("拖的路上别处勾掉了别的一条", listOf(part("a", "morning"), order("b", "a", "c", "d")), drop("a", "h:", "没了", "b", "h:morning", "a", "h:noon", "h:afternoon", "c", "h:evening", "d"))
        assertEquals("拖的这条没了", emptyList<Op>(), drop("没了", "h:", "a", "b", "h:morning", "没了", "h:noon", "h:afternoon", "c", "h:evening", "d"))
    }

    @Test fun sharedText() {
        assertEquals("买牛奶" to "", splitShared("", "买牛奶"))
        assertEquals("网页标题" to "https://example.com/a", splitShared("网页标题", "https://example.com/a"))
        assertEquals("第一行" to "第一行\n第二行", splitShared("", "第一行\n第二行"))
        assertEquals("只有标题" to "", splitShared("只有标题", ""))
        splitShared("", "长".repeat(900)).let { (a, b) -> assertEquals(100 to 900, a.length to b.length) }
    }
}
