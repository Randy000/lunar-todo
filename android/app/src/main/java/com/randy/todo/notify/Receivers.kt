package com.randy.todo.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import com.randy.todo.App
import com.randy.todo.app
import com.randy.todo.core.*
import com.randy.todo.ui.Ding
import com.randy.todo.widget.TodayWidget
import com.randy.todo.work.SyncWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 广播里干活：系统给 10 秒左右，干完说一声 */
private fun BroadcastReceiver.work(ctx: Context, block: suspend App.() -> Unit) {
    val done = goAsync()
    val app = ctx.app
    app.scope.launch { try { withTimeoutOrNull(9000) { app.engine.awaitReady(); app.block() } } finally { done.finish() } }
}

/** 闹钟到点；手机重启、改了时间 / 时区、app 升级：闹钟会丢，重排 */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        if (i.action == TEST) return ctx.app.reminders.ringTest(i.getLongExtra("at", 0))
        work(ctx) {
            reminders.sync(engine.state.value.data)  // 留个后手：下面问到一半被杀，过几秒会再来一次
            withTimeoutOrNull(3000) { engine.poll() }   // 先问一句：在网页上已经勾掉的就别响了。3 秒没回音就照手上的响
            engine.tick()
            reminders.sync(engine.state.value.data, ring = true)
            TodayWidget.render(this)
            engine.save()
        }
    }

    companion object { const val RING = "com.randy.todo.RING"; const val MIDNIGHT = "com.randy.todo.MIDNIGHT"; const val TEST = "com.randy.todo.TEST" }
}

/** 通知上的三个按钮；小组件上勾掉的也走这（WidgetClick） */
class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        val id = i.getStringExtra("task") ?: return
        val what = i.action ?: return
        ctx.app.reminders.dismiss(id)
        work(ctx) {
            val d = engine.state.value.data
            if (d?.tasks?.get(id)?.isOpen == true) {
                if (what == DONE) {
                    if (d.soundOn && i.getBooleanExtra("ding", false)) scope.launch(Dispatchers.IO) { Ding.play() }
                    engine.edit(Op.PatchTask(id, obj("completed" to true)))
                } else {
                    val at = plusMinutes(System.currentTimeMillis() / 1000, if (what == LATER_10) 10 else 60, d.zone)
                    engine.edit(Op.PatchTask(id, obj("remind_at" to at)))
                    withContext(Dispatchers.Main) { Toast.makeText(ctx, "${at.substring(11)} 再提醒", Toast.LENGTH_SHORT).show() }
                }
                flushNow()
            }
        }
    }

    companion object { const val DONE = "com.randy.todo.DONE"; const val LATER_10 = "com.randy.todo.LATER_10"; const val LATER_60 = "com.randy.todo.LATER_60" }
}

/** 界面外面改了东西（通知按钮、小组件）：先落盘，闹钟和小组件跟上，再趁还活着发出去；没发成就交给 WorkManager */
suspend fun App.flushNow() {
    engine.save()
    reminders.sync(engine.state.value.data)
    TodayWidget.render(this)
    withTimeoutOrNull(6000) { engine.sync() }
    engine.save()
    if (engine.state.value.pending > 0) SyncWorker.soon(this)
}
