package com.randy.todo.core

import kotlinx.serialization.Serializable

// 到点提醒：哪条、几点、响过没有。纯逻辑；排闹钟、弹通知在 notify/。
// 服务端 2026-11-20 起不发提醒，reminded 只有「设的时候就已经过了点」才是 true，响没响过这台手机自己记（RingLog）。

/** 一条任务的一次提醒：提醒本身，或者它后面的某一次跟进 */
data class Ring(val task: Task, val time: String, val at: Long, val follow: Boolean)

/** since：从什么时候开始管（头一次登录 / 打开开关的时刻，以前的不补响）。fired：任务 id → 响过的最晚一次（用户时区时间） */
@Serializable
data class RingLog(val since: Long = 0, val fired: Map<String, String> = emptyMap()) {
    /** 太久以前的不用记（反正也不会再响）。⚠️ 别按「完成了 / 删了」清：响过 → 完成 → 点撤销，会再响一遍 */
    fun prune(d: Data, now: Long) = copy(fired = fired.filterValues { epochOf(it, d.zone) > now - RING_LATE_MAX })
}

/** 晚了超过这么久就不响了（手机关机几天，开机别一股脑全弹）：任务里还看得到「已过提醒时间」 */
const val RING_LATE_MAX = 24 * 3600L

private fun Data.ringsOf(t: Task): List<Ring> {
    val r = t.remindAt ?: return emptyList()
    if (!t.isOpen) return emptyList()
    val fu = t.followUp
    val follow = if (fu == null) emptyList() else if (!t.reminded) fu.at else fu.next?.let { n -> fu.at.filter { it >= n } } ?: emptyList()  // 设的时候提醒就过了点：过了的跟进也不补
    return listOfNotNull(if (t.reminded) null else Ring(t, r, epochOf(r, zone), false)) + follow.map { Ring(t, it, epochOf(it, zone), true) }
}

/** 现在该响的：每条任务最多一次（攒了几次只响最近的那次） */
fun Data.ringsDue(log: RingLog, now: Long): List<Ring> = tasks.values.mapNotNull { t ->
    ringsOf(t).filter { it.at in (maxOf(log.since, now - RING_LATE_MAX) + 1)..now && it.time > (log.fired[t.id] ?: "") }.maxByOrNull { it.at }
}.sortedBy { it.at }

/** 以后要响的时刻（去重、从近到远，只要头 n 个）：响一次重排一次，不用全排上 */
fun Data.ringTimes(now: Long, n: Int): List<Long> = tasks.values.flatMap { ringsOf(it) }.map { it.at }.filter { it > now }.distinct().sorted().take(n)

/** 通知第二行：「今天截止 · 家里 · 每周三」 */
fun Data.ringText(t: Task, today: String): String =
    listOf(t.due?.let { "${relDay(it, today)}截止" } ?: "", listName(t.listId), t.repeatText).filter { it.isNotEmpty() }.joinToString(" · ")
