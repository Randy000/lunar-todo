package com.randy.todo.ui

import android.annotation.SuppressLint
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.randy.todo.BuildConfig
import com.randy.todo.core.*
import com.randy.todo.widget.TodayWidget

val HEAD_LOOK = mapOf("complete-many" to (Ic.checks to "批量完成"), "postpone-all" to (Ic.later to "推迟到明天（挑几条）"), "suggest" to (Ic.bulb to "建议"), "sort" to (Ic.sort to "排序"))

@Composable fun PageFrame(title: String, content: @Composable ColumnScope.() -> Unit) {
    val ui = LocalUi.current
    Column(Modifier.fillMaxSize().background(C.bg).systemBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconBtn(Ic.back, "返回", onClick = ui::back)
            Txt(title, T.title.copy(fontSize = T.title.fontSize * .9f), modifier = Modifier.padding(start = 4.dp))
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp).padding(bottom = 16.dp), content = content)
    }
}

@Composable fun Block(title: String = "", content: @Composable ColumnScope.() -> Unit) {
    if (title.isNotEmpty()) Txt(title, T.small.copy(fontWeight = FontWeight.SemiBold), C.muted, Modifier.padding(start = 6.dp, top = 12.dp, bottom = 6.dp))
    else Spacer(Modifier.padding(top = 10.dp))
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(C.row).padding(vertical = 4.dp), content = content)
}

@Composable private fun Pick(title: String, seg: @Composable () -> Unit) = Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = 56.dp).padding(start = 16.dp, end = 10.dp), verticalAlignment = Alignment.CenterVertically) {
    Txt(title, modifier = Modifier.weight(1f)); seg()
}

@Composable fun SettingsPage(lens: Lens, st: AppState) {
    val ui = LocalUi.current
    val ctx = LocalContext.current
    val d = lens.data
    PageFrame("设置") {
        Block("这台手机") {
            var on by remember { mutableStateOf(ui.app.reminders.on) }
            SwitchRow("到点提醒", "设了提醒时间的任务，到点在这台手机上弹通知", on) { on = it; ui.app.reminders.on = it }
            MenuRow("提醒准不准", Ic.bell, "检查这台手机会不会拦提醒，试响一条") { ui.go(Page.Phone) }
            MenuRow("把「我的一天」放到桌面", Ic.home, "桌面小组件：看得到、勾得掉、能加任务") {
                val m = AppWidgetManager.getInstance(ctx)
                if (m.isRequestPinAppWidgetSupported) m.requestPinAppWidget(ComponentName(ctx, TodayWidget::class.java), null, null)
                else ui.toast("桌面不支持直接放：长按桌面空白处 → 小组件 → 待办")
            }
        }
        Block("跟网页一起改") {
            SwitchRow("显示农历", "任务日期后面带农历", d.lunarOn) { ui.settings("lunar" to it) }
            SwitchRow("显示休 / 班", "日历上标出法定假日和调休上班", d.holidaysOn) { ui.settings("holidays" to it) }
            SwitchRow("完成时「叮」一声", "手机静音时不响", d.soundOn) { ui.settings("sound" to it) }
            Pick("每周从") { Seg(listOf(1 to "周一", 0 to "周日"), d.weekStart) { ui.settings("week_start" to it) } }
            Pick("外观") { Seg(listOf("auto" to "跟系统", "light" to "浅色", "dark" to "深色"), d.theme) { ui.settings("theme" to it) } }
        }
        Block("标题栏图标顺序（从左到右）") {
            val order = lens.headOrder()
            order.forEachIndexed { i, k ->
                val (icon, name) = HEAD_LOOK.getValue(k)
                fun move(n: Int) { ui.settings("head_order" to order.toMutableList().apply { add(i + n, removeAt(i)) }) }
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Ico(icon); Txt(name, modifier = Modifier.weight(1f).padding(start = 14.dp), maxLines = 1)
                    IconBtn(Ic.down, "往前挪", Modifier.rotate(180f), enabled = i > 0, ico = 20.dp) { move(-1) }
                    IconBtn(Ic.down, "往后挪", enabled = i < order.size - 1, ico = 20.dp) { move(1) }
                }
            }
        }
        Block("账号") {
            val synced = if (st.syncedAt == 0L) "还没同步过" else minuteAt(st.syncedAt, d.zone).let { "${relDay(it.substring(0, 10), lens.today)} ${it.substring(11)}" }
            Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                Txt("Chat ID ${d.me.id}")
                Txt("时区 ${d.me.tz} · 上次同步 $synced" + (if (st.pending > 0) " · ${st.pending} 处改动还没发出去" else "") + (st.offline?.let { " · $it" } ?: ""), T.small, C.muted, Modifier.padding(top = 2.dp))
            }
            MenuRow("网页版", Ic.gear, "API 令牌、白名单在网页的设置里") { ctx.open(Intent(Intent.ACTION_VIEW, Uri.parse(BuildConfig.BASE_URL))) }
            MenuRow("退出登录", Ic.x, danger = true) {
                val n = st.pending
                ui.ask = Ask.Confirm("退出登录？", if (n > 0) "还有 $n 处改动没发出去，退出就没了。先连上网、等它发完再退。" else "这台手机上的任务会清掉（服务端的还在），重新登录就回来。", "退出") { ui.engine.logout(); ui.jump() }
            }
        }
        Txt("待办 ${BuildConfig.VERSION_NAME}", T.small, C.faint, Modifier.padding(start = 6.dp, top = 14.dp))
    }
}

fun Context.open(i: Intent): Boolean = try { startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true } catch (e: Exception) { false }

/** 提醒准不准：氧 OS / ColorOS / MIUI 会拦后台，一样样查、带着去开 */
@SuppressLint("BatteryLife")
@Composable fun PhonePage() {
    val ui = LocalUi.current
    val ctx = LocalContext.current
    val r = ui.app.reminders
    var look by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { look++ }   // 从系统设置回来重新看一遍
    val pkg = Uri.fromParts("package", ctx.packageName, null)
    val (notify, exact, free) = remember(look) { Triple(r.canNotify(), r.canExact(), ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)) }
    PageFrame("提醒准不准") {
        Block("要开的") {
            State(notify, "允许通知", if (notify) "开着" else "关着，提醒弹不出来。点这里去开") { ctx.open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)) }
            State(exact, "准点闹钟", if (exact) "开着" else "关着，提醒会晚几分钟到十几分钟。点这里去开") { ctx.open(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkg)) }
            State(free, "不受电池优化限制", if (free) "已经放行" else "点这里放行：不然后台同步会被推迟") { ctx.open(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg)) }
            State(null, "允许自动启动、后台活动", "这两个系统不让 app 自己查。氧 OS：点这里 → 电池用量（Battery usage）→ 打开「允许后台活动」和「允许自动启动」（Allow background activity / Allow auto launch）") { ctx.open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)) }
        }
        Block("试一下") {
            MenuRow("现在响一条", Ic.bell, "看看通知长什么样、有没有声音") { r.test(0); ui.toast("发出去了") }
            MenuRow("1 分钟后响一条", Ic.bell, "点完把 app 从最近任务里划掉、锁屏，等着看准不准") { r.test(60); ui.toast("1 分钟后响，现在可以划掉 app、锁屏了") }
            remember(look) { r.lastDelay() }?.let { Txt(it, T.small, C.muted, Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 10.dp)) }
        }
        Block("还是不准？") {
            var loud by remember { mutableStateOf(r.alarmClock) }
            SwitchRow("按闹钟的级别定时", "系统不会推迟闹钟。代价是有提醒排着的时候，状态栏会多一个闹钟图标", loud) { loud = it; r.alarmClock = it }
        }
        Txt("在别处（网页、智能体）加的提醒，app 开着时当场同步，在后台大约每 15 分钟同步一次：临时加的、十几分钟内就要响的，手机上可能赶不上。", T.small, C.muted, Modifier.padding(horizontal = 6.dp, vertical = 14.dp))
    }
}

@Composable private fun State(ok: Boolean?, title: String, sub: String, onClick: () -> Unit) =
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
        Ico(if (ok == true) Ic.check else Ic.alert, color = if (ok == true) C.term else if (ok == false) C.danger else C.muted); Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) { Txt(title); Txt(sub, T.small, if (ok == false) C.danger else C.muted, Modifier.padding(top = 2.dp)) }
        Ico(Ic.chev, 18.dp, C.faint)
    }
