package com.randy.todo.notify

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import com.randy.todo.App
import com.randy.todo.MainActivity
import com.randy.todo.R
import com.randy.todo.core.*
import com.randy.todo.zh

/** 到点提醒。闹钟只排最近几个时刻，响一次就重排；手机重启、改时间、升级 app 以后由 AlarmReceiver 重排 */
class Reminders(private val app: App) {
    private val ctx: Context = app.zh()
    private val alarms = app.getSystemService(AlarmManager::class.java)
    private val nm = NotificationManagerCompat.from(app)
    private val prefs get() = app.prefs

    init {
        app.getSystemService(NotificationManager::class.java).createNotificationChannels(listOf(
            NotificationChannel(REMIND, "到点提醒", NotificationManager.IMPORTANCE_HIGH).apply { description = "任务设的提醒时间到了"; enableVibration(true); lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC },
            NotificationChannel(SYSTEM, "登录过期", NotificationManager.IMPORTANCE_DEFAULT)))
    }

    // ---------- 这台手机上的设置 ----------
    var on: Boolean
        get() = prefs.getBoolean("remind.on", true)
        set(v) {
            prefs.edit { putBoolean("remind.on", v) }
            if (v) log = log.copy(since = now())  // 关着的时候错过的不补响
            sync(app.engine.state.value.data)
        }
    var alarmClock: Boolean
        get() = prefs.getBoolean("remind.clock", false)
        set(v) { prefs.edit { putBoolean("remind.clock", v) }; sync(app.engine.state.value.data) }

    private var log: RingLog
        get() = prefs.getString("remind.log", null)?.let { s -> runCatching { J.decodeFromString<RingLog>(s) }.getOrNull() } ?: RingLog()
        set(v) = keep(v)
    private fun keep(v: RingLog, now: Boolean = false) = prefs.edit(commit = now) { putString("remind.log", J.encodeToString(RingLog.serializer(), v)) }

    private fun now() = System.currentTimeMillis() / 1000
    fun canNotify() = nm.areNotificationsEnabled() && nm.getNotificationChannel(REMIND)?.importance != NotificationManager.IMPORTANCE_NONE
    fun canExact() = alarms.canScheduleExactAlarms()

    // ---------- 排 ----------

    /** 照现在的数据：以后的排上、在别处办完的收掉通知；ring = true 才把该响的响了。
     *  平时不响：还没问过服务端，怕是在别处已经勾掉了。有到点没响的就过几秒再叫 AlarmReceiver 一次，问过再响 —— 问到一半被杀也丢不了 */
    @Synchronized fun sync(d: Data?, ring: Boolean = false) {
        if (d == null) { log = RingLog(); cancelAlarms(); nm.cancelAll(); return }   // 没登录 / 退出登录
        var l = log
        if (l.since == 0L) l = l.copy(since = now())  // 头一次：以前的不补
        val due = if (on) d.ringsDue(l, now()) else emptyList()
        if (ring) for (r in due) {
            l = l.copy(fired = l.fired + (r.task.id to r.time))
            keep(l, now = true)   // 先记到盘上再弹：弹到一半被杀，宁可少一次也别反复响
            show(d, r)
        }
        val kept = l.prune(d, now())
        if (kept != log) log = kept
        tidy(d)
        schedule(d, if (ring || due.isEmpty()) null else now() + AGAIN)
    }

    private fun alarm(i: Int) = PendingIntent.getBroadcast(app, i, Intent(app, AlarmReceiver::class.java).setAction(AlarmReceiver.RING), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    private fun cancelAlarms() = (0 until SLOTS).forEach { alarms.cancel(alarm(it)) }

    private fun schedule(d: Data, again: Long?) {
        val times = if (on) listOfNotNull(again) + d.ringTimes(now(), SLOTS) else emptyList()
        for (i in 0 until SLOTS) {
            val pi = alarm(i)
            val at = times.getOrNull(i)?.times(1000)
            if (at == null) alarms.cancel(pi) else set(at, pi)
        }
        // 过了零点：小组件上的「我的一天」要换一天。不急着唤醒手机，亮屏就行
        val midnight = epochOf("${addDays(dateAt(now(), d.zone), 1)}T00:00", d.zone) * 1000 + 2000
        alarms.set(AlarmManager.RTC, midnight, PendingIntent.getBroadcast(app, 900, Intent(app, AlarmReceiver::class.java).setAction(AlarmReceiver.MIDNIGHT), PendingIntent.FLAG_IMMUTABLE))
    }

    private fun set(at: Long, pi: PendingIntent) = when {
        !canExact() -> alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        alarmClock -> alarms.setAlarmClock(AlarmManager.AlarmClockInfo(at, openApp(null)), pi)
        else -> alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
    }

    // ---------- 弹 ----------

    private fun openApp(task: String?) = PendingIntent.getActivity(app, task?.hashCode() ?: 0, MainActivity.intent(app, task), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    private fun act(task: String, what: String) = PendingIntent.getBroadcast(app, "$task$what".hashCode(), Intent(app, ActionReceiver::class.java).setAction(what).putExtra("task", task), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun base(channel: String) = NotificationCompat.Builder(ctx, channel).setSmallIcon(R.drawable.ic_stat).setColor(0xFF2563EB.toInt()).setAutoCancel(true)

    private fun show(d: Data, r: Ring) {
        val t = r.task
        val late = now() - r.at
        prefs.edit { putString("remind.last", "${r.time} $late") }
        val text = d.ringText(t, dateAt(now(), d.zone))
        post(t.id, base(REMIND).setContentTitle((if (t.urgent) "紧急：" else "") + t.title).setContentText(text).setWhen(r.at * 1000).setShowWhen(true)
            .setStyle(NotificationCompat.BigTextStyle().bigText(listOf(text, t.note.trim().take(300)).filter { it.isNotEmpty() }.joinToString("\n")))
            .setCategory(NotificationCompat.CATEGORY_REMINDER).setPriority(NotificationCompat.PRIORITY_HIGH).setDefaults(NotificationCompat.DEFAULT_ALL)
            .setSubText(if (r.follow) "跟进" else null)
            .setContentIntent(openApp(t.id))
            .addAction(0, "完成", act(t.id, ActionReceiver.DONE))
            .addAction(0, "10 分钟后", act(t.id, ActionReceiver.LATER_10))
            .addAction(0, "1 小时后", act(t.id, ActionReceiver.LATER_60)))
    }

    private fun post(tag: String, b: NotificationCompat.Builder) {
        try { nm.notify(tag, 1, b.build()) } catch (e: SecurityException) { Log.w(App.TAG, "没有通知权限") }
    }

    fun dismiss(task: String) = nm.cancel(task, 1)

    /** 在网页 / 别处完成了、删了、改到以后了：通知自己收掉 */
    private fun tidy(d: Data) {
        val now = now()
        for (n in nm.activeNotifications) {
            val id = n.tag ?: continue
            if (id == TEST || id == LOGIN) continue
            val t = d.tasks[id]
            if (t == null || !t.isOpen || t.remindAt == null || (epochOf(t.remindAt, d.zone) > now)) nm.cancel(id, n.id)
        }
    }

    // ---------- 试响、登录过期 ----------

    /** 试响一条：sec = 0 马上，否则走真闹钟（跟正式的一样排法） */
    fun test(sec: Int) {
        if (sec == 0) return ringTest(0)
        val at = System.currentTimeMillis() + sec * 1000L
        set(at, PendingIntent.getBroadcast(app, 901, Intent(app, AlarmReceiver::class.java).setAction(AlarmReceiver.TEST).putExtra("at", at), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
    }
    fun ringTest(at: Long) {
        val late = if (at == 0L) 0 else (System.currentTimeMillis() - at) / 1000
        post(TEST, base(REMIND).setContentTitle("试响").setContentText(if (at == 0L) "提醒就长这样" else if (late < 5) "准点到的" else "晚了 $late 秒")
            .setPriority(NotificationCompat.PRIORITY_HIGH).setDefaults(NotificationCompat.DEFAULT_ALL).setContentIntent(openApp(null)))
    }

    /** 最近一次提醒准不准：「最近一次提醒：12月15日 周二 09:00，准点」 */
    fun lastDelay(): String? {
        val (time, late) = prefs.getString("remind.last", null)?.split(" ")?.takeIf { it.size == 2 } ?: return null
        val s = late.toLongOrNull() ?: return null
        return "最近一次提醒：${relDay(time.substring(0, 10), app.engine.state.value.today)} ${time.substring(11)}，" + if (s < 60) "准点响的" else "晚了 ${s / 60} 分钟"
    }

    fun loginExpired() = post(LOGIN, base(SYSTEM).setContentTitle("登录过期了").setContentText("新加的任务和提醒同步不过来，点开重新登录").setContentIntent(openApp(null)))
    fun clearLoginExpired() = nm.cancel(LOGIN, 1)

    companion object {
        private const val REMIND = "remind"
        private const val SYSTEM = "system"
        private const val TEST = "#test"
        private const val LOGIN = "#login"
        private const val SLOTS = 8
        private const val AGAIN = 10  // 秒。比 AlarmReceiver 正常走完（问服务端最多 3 秒）长，正常情况下会被它重排掉
    }
}
