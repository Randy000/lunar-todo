package com.randy.todo

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.randy.todo.core.*
import com.randy.todo.notify.flushNow
import com.randy.todo.ui.*
import kotlinx.coroutines.launch
import java.util.Locale

/** 固定中文，其余（深浅色、字号、横竖屏）照系统 */
private fun ComponentActivity.chinese() = applyOverrideConfiguration(Configuration().apply { setLocale(Locale.SIMPLIFIED_CHINESE) })

class MainActivity : ComponentActivity() {
    private var jump by mutableStateOf<List<String>?>(null)

    override fun attachBaseContext(base: Context) { super.attachBaseContext(base); chinese() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            // 从「最近任务」重新打开时，系统会把上次那个意图原样再给一遍：别又跳去上次通知点开的那条
            val fresh = savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0
            val ui = rememberUi(firstPages(intent.takeIf { fresh }))
            LaunchedEffect(jump) { jump?.let { p -> ui.jump(*p.drop(1).map(Page::of).toTypedArray()); jump = null } }
            Shell(ui) { st -> Pages(ui, st) }
        }
    }

    /** 已经开着，又从通知 / 小组件点进来。进程被杀过的话这时界面还没画出来，先记着 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.hasExtra("task") || intent.hasExtra("page")) jump = firstPages(intent)
    }

    /** 打开就是「我的一天」，返回是首页（网页也这样） */
    private fun firstPages(i: Intent?): List<String> = i?.getStringExtra("task")?.let { listOf("home", "view:myday", "task:$it") }
        ?: i?.getStringExtra("page")?.let { if (it == "home") listOf("home") else listOf("home", it) } ?: listOf("home", "view:myday")

    companion object {
        fun intent(ctx: Context, task: String?, page: String? = null): Intent = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .apply { if (task != null) putExtra("task", task); if (page != null) putExtra("page", page) }
    }
}

/** 只有加任务那一条：从别的 app 分享文字、桌面小组件的「＋」、长按图标进来。加完回到原来的地方 */
class QuickAddActivity : ComponentActivity() {
    override fun attachBaseContext(base: Context) { super.attachBaseContext(base); chinese() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // 有的 app 分享的是带格式的文字（Spanned），用 getStringExtra 拿到的是空
        val shared = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val subject = intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.toString()?.trim().orEmpty()
        val (title, note) = splitShared(subject, shared)
        setContent {
            val ui = rememberUi(listOf("home"))
            Shell(ui, clear = true) { st ->
                if (st.data == null) LaunchedEffect(Unit) {
                    Toast.makeText(this@QuickAddActivity, "先登录待办", Toast.LENGTH_SHORT).show()
                    startActivity(MainActivity.intent(this@QuickAddActivity, null)); finish()
                } else {
                    LaunchedEffect(Unit) { if (ui.adding == null) ui.adding = Adding(if (shared.isEmpty() && subject.isEmpty()) View.MyDay else View.ListOf(st.data.defaultList?.id ?: ""), title, note) }
                    AddOverlay(ui, rememberLens(ui, st), onClose = { finish() }) { where, _ ->
                        Toast.makeText(this@QuickAddActivity, "已添加到「$where」", Toast.LENGTH_SHORT).show()
                        app.scope.launch { app.flushNow() }
                        ui.adding = null
                    }
                }
            }
        }
    }
    @Suppress("DEPRECATION")  // 新接口要 Android 14
    override fun finish() { super.finish(); overridePendingTransition(0, 0) }
}

/** 分享进来的文字：一行的当标题；好几行 / 太长的，标题取页面标题或头一行，全文进备注 */
fun splitShared(subject: String, text: String): Pair<String, String> {
    val one = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    return when {
        text.isEmpty() -> subject.take(255) to ""
        subject.isNotEmpty() && subject != text -> subject.replace(Regex("\\s+"), " ").take(255) to text.take(20000)
        one.size <= 1 && text.length <= 200 -> text to ""
        else -> one.first().take(100) to text.take(20000)
    }
}

@Composable private fun rememberUi(first: List<String>): Ui {
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val app = view.context.app
    fun make(keys: List<String>) = Ui(app, scope, keys.filter { !it.startsWith("+") }) { view.performHapticFeedback(it) }
        .apply { keys.firstOrNull { it.startsWith("+") }?.let { k -> View.of(k.drop(1))?.let { adding = Adding(it) } } }   // 打到一半切出去、被系统杀了：回来接着打
    return rememberSaveable(saver = Saver({ ui: Ui -> ArrayList(ui.stack.map { it.key } + listOfNotNull(ui.adding?.let { "+" + it.view.key })) }, { make(it) })) { make(first) }
}

@Composable private fun rememberLens(ui: Ui, st: AppState): Lens = remember(st.data, st.today) { Lens(st.data!!, st.today, ui.app.alpha) }

/** 主题 + 弹层 + 提示条；clear = 背景透明（分享进来的那个小窗） */
@Composable private fun ComponentActivity.Shell(ui: Ui, clear: Boolean = false, content: @Composable BoxScope.(AppState) -> Unit) {
    val st by ui.engine.state.collectAsStateWithLifecycle()
    TodoTheme {
        val dark = C.dark
        LaunchedEffect(dark) { (if (dark) SystemBarStyle.dark(0) else SystemBarStyle.light(0, 0)).let { enableEdgeToEdge(it, it) } }  // auto 会在导航栏上垫一层白
        CompositionLocalProvider(LocalUi provides ui) {
            // 光标在输入框里时，Compose 会拿第一下「返回」去取消焦点，得按两下才退得出去：直接当返回
            val back = Modifier.onPreviewKeyEvent { e -> if (e.key != Key.Back) false else { if (e.type == KeyEventType.KeyUp) onBackPressedDispatcher.onBackPressed(); true } }
            Box(back.fillMaxSize().then(if (clear) Modifier else Modifier.background(C.bg))) {
                if (st.loaded) content(st)
                ToastHost(ui, Modifier.align(Alignment.BottomCenter).imePadding().navigationBarsPadding().padding(bottom = if (ui.adding != null) 130.dp else 64.dp).widthIn(max = 560.dp))
            }
            SheetHost(ui)
            AskHost(ui)
        }
    }
}

/** 横屏：两边让开导航键和挖孔 */
@Composable private fun Modifier.sides() = windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))

@Composable private fun BoxScope.Pages(ui: Ui, st: AppState) {
    if (st.session.auth == Auth.OUT || st.session.auth == Auth.EXPIRED && st.data == null) return LoginPage()
    if (st.data == null) return Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(color = C.accent)
            Txt(st.offline?.let { "$it，等会儿自动再试" } ?: "正在拿你的任务…", T.small, C.muted, Modifier.padding(top = 16.dp))
        }
    }
    val lens = rememberLens(ui, st)
    val holder = rememberSaveableStateHolder()
    val keys = ui.stack.map { it.key }
    var seen by remember { mutableStateOf(keys) }
    LaunchedEffect(keys) { (seen - keys.toSet()).forEach(holder::removeState); seen = keys }  // 退出去的页不留状态：再进搜索是空的
    BackHandler(ui.stack.size > 1) { ui.back() }
    AnimatedContent(ui.page to ui.stack.size, Modifier.fillMaxSize(), contentKey = { it.first.key }, label = "页", transitionSpec = {
        val t = tween<Float>(200)
        val s = tween<androidx.compose.ui.unit.IntOffset>(260, easing = FastOutSlowInEasing)
        if (targetState.second >= initialState.second) (slideInHorizontally(s) { it / 5 } + fadeIn(t)) togetherWith fadeOut(t)
        else fadeIn(t) togetherWith (slideOutHorizontally(s) { it / 5 } + fadeOut(t))
    }) { (p, _) ->
        holder.SaveableStateProvider(p.key) {
            Box(Modifier.fillMaxSize().background(if (p == Page.Home) C.side else C.bg).sides(), contentAlignment = Alignment.TopCenter) {
                Box(Modifier.widthIn(max = 720.dp)) {
                    when (p) {
                        Page.Home -> HomePage(lens, st)
                        Page.Search -> SearchPage(lens)
                        Page.Settings -> SettingsPage(lens, st)
                        Page.Phone -> PhonePage()
                        is Page.Tasks -> ListPage(p.view, lens, st)
                        is Page.Detail -> DetailPage(p.id, lens)
                    }
                }
            }
        }
    }
    AddOverlay(ui, lens, onClose = {}) { where, hidden -> if (hidden) ui.toast("已添加到「$where」") }
}

/** 加任务面板 + 后面那层灰 */
@Composable private fun BoxScope.AddOverlay(ui: Ui, lens: Lens, onClose: () -> Unit, onAdded: (String, Boolean) -> Unit) {
    val cur = ui.adding
    var last by remember { mutableStateOf(cur) }
    if (cur != null) last = cur
    BackHandler(cur != null) { ui.adding = null }
    AnimatedVisibility(cur != null, enter = fadeIn(tween(160)), exit = fadeOut(tween(160))) { Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = if (C.dark) .5f else .3f)).tap { ui.adding = null }) }
    AnimatedVisibility(cur != null, Modifier.align(Alignment.BottomCenter).sides().widthIn(max = 720.dp), enter = slideInVertically(tween(220)) { it } + fadeIn(tween(120)), exit = slideOutVertically(tween(180)) { it } + fadeOut(tween(180))) {
        last?.let { AddPanel(it, lens, onAdded) }
    }
    var opened by remember { mutableStateOf(false) }
    LaunchedEffect(cur) { if (cur != null) opened = true else if (opened) { kotlinx.coroutines.delay(190); onClose() } }
}
