package com.randy.todo.widget

import android.app.Activity
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View.GONE
import android.view.View.VISIBLE
import android.widget.RemoteViews
import com.randy.todo.App
import com.randy.todo.MainActivity
import com.randy.todo.QuickAddActivity
import com.randy.todo.R
import com.randy.todo.app
import com.randy.todo.core.*
import com.randy.todo.notify.ActionReceiver
import com.randy.todo.ui.Page
import kotlinx.coroutines.launch

/** 桌面小组件「我的一天」：跟 app 里一样的内容和顺序，点圈勾掉、点字打开、＋ 加任务。数据一变 App.watchData 就重画 */
class TodayWidget : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, m: AppWidgetManager, ids: IntArray) {
        val done = goAsync()
        ctx.app.scope.launch { try { ctx.app.engine.awaitReady(); render(ctx.app) } finally { done.finish() } }
    }

    companion object {
        private const val MAX = 40  // 一次最多画这么多行（跨进程传，太大会被系统扔掉）

        fun render(app: App) {
            val m = AppWidgetManager.getInstance(app)
            val ids = m.getAppWidgetIds(ComponentName(app, TodayWidget::class.java))
            if (ids.isNotEmpty()) m.updateAppWidget(ids, views(app))
        }

        private fun open(app: App, page: String, code: Int) =
            PendingIntent.getActivity(app, code, MainActivity.intent(app, null, page), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        private fun views(app: App): RemoteViews {
            val v = RemoteViews(app.packageName, R.layout.widget_today)
            val lens = app.lens()
            v.setOnClickPendingIntent(R.id.head, open(app, Page.Tasks(View.MyDay).key, 910))
            if (lens == null) {
                v.setTextViewText(R.id.date, "待办")
                v.setTextViewText(R.id.empty, "点这里登录")
                v.setViewVisibility(R.id.add, GONE)
                v.setViewVisibility(R.id.list, GONE)
                v.setViewVisibility(R.id.empty, VISIBLE)
                v.setOnClickPendingIntent(R.id.empty, open(app, Page.Home.key, 911))
                return v
            }
            val day = lens.today.toDate()
            val x = Lunar.info(lens.today)
            v.setTextViewText(R.id.date, "${day.monthValue}月${day.dayOfMonth}日 ${wdName(lens.today)}")
            v.setTextViewText(R.id.lunar, listOf(x.text, x.fest, x.term).filter { it.isNotEmpty() }.joinToString(" "))
            v.setViewVisibility(R.id.add, VISIBLE)
            v.setOnClickPendingIntent(R.id.add, PendingIntent.getActivity(app, 912, Intent(app, QuickAddActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK), PendingIntent.FLAG_IMMUTABLE))
            val tasks = lens.tasks(View.MyDay).open
            v.setTextViewText(R.id.empty, "今天没有要做的")
            v.setOnClickPendingIntent(R.id.empty, open(app, Page.Tasks(View.MyDay).key, 910))
            v.setViewVisibility(R.id.empty, if (tasks.isEmpty()) VISIBLE else GONE)
            v.setViewVisibility(R.id.list, if (tasks.isEmpty()) GONE else VISIBLE)
            val items = RemoteViews.RemoteCollectionItems.Builder().setHasStableIds(true).setViewTypeCount(2)
            // 有任务的时段才写标题；全在「没安排」里就不写，跟没分时段一样
            val parts = lens.dayParts(tasks.take(MAX)).filter { it.tasks.isNotEmpty() }
            for (g in parts) {
                if (parts.size > 1 || g.key.isNotEmpty()) items.addItem("h:${g.key}".hashCode().toLong(),
                    RemoteViews(app.packageName, R.layout.widget_part).apply { setTextViewText(R.id.part, g.name) })
                for (t in g.tasks) items.addItem(t.id.hashCode().toLong(), row(app, t, lens))
            }
            v.setRemoteAdapter(R.id.list, items.build())
            // 列表里只能用一个模板意图，勾和打开都先到 WidgetClick（没有画面的 Activity）再分
            v.setPendingIntentTemplate(R.id.list, PendingIntent.getActivity(app, 913, Intent(app, WidgetClick::class.java), PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            return v
        }

        private fun row(app: App, t: Task, lens: Lens): RemoteViews {
            val r = RemoteViews(app.packageName, R.layout.widget_row)
            r.setTextViewText(R.id.title, t.title)
            r.setColor(R.id.title, "setTextColor", if (t.urgent) R.color.danger else R.color.text)
            val late = lens.isOverdue(t)
            val meta = listOfNotNull(t.due?.takeIf { late }?.let { relDay(it, lens.today) }, t.remindAt?.takeIf { !t.reminded }?.let { remindLabel(it, lens.today) },
                t.steps.takeIf { it.isNotEmpty() }?.let { stepsLabel(t) }, lens.data.listName(t.listId)).joinToString(" · ")
            r.setTextViewText(R.id.meta, meta)
            r.setColor(R.id.meta, "setTextColor", if (late) R.color.danger else R.color.muted)
            r.setOnClickFillInIntent(R.id.check, Intent().putExtra("task", t.id).putExtra("done", true))
            r.setOnClickFillInIntent(R.id.row, Intent().putExtra("task", t.id))
            return r
        }
    }
}

/** 小组件列表里点了一下：勾掉，或者打开那条。没有画面（Theme.NoDisplay），onCreate 里就得结束 */
class WidgetClick : Activity() {
    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        val id = intent.getStringExtra("task")
        // 勾掉交给广播去办：这里一 finish，进程就掉到「随时可以杀」那一档，还没存完、没发完；广播办完之前系统不动它
        if (id != null && intent.getBooleanExtra("done", false)) sendBroadcast(Intent(this, ActionReceiver::class.java).setAction(ActionReceiver.DONE)
            .putExtra("task", id).putExtra("ding", true).addFlags(Intent.FLAG_RECEIVER_FOREGROUND))
        else if (id != null) startActivity(MainActivity.intent(this, id))
        finish()
    }
}
