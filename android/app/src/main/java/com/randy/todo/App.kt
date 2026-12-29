package com.randy.todo

import android.app.Application
import android.app.UiModeManager
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.icu.text.Collator
import android.icu.util.ULocale
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import androidx.core.content.edit
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.randy.todo.core.Auth
import com.randy.todo.core.Engine
import com.randy.todo.core.FileDisk
import com.randy.todo.core.HttpApi
import com.randy.todo.core.Lens
import com.randy.todo.notify.Reminders
import com.randy.todo.widget.TodayWidget
import com.randy.todo.work.SyncWorker
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

val Context.app get() = applicationContext as App

/** 界面只有中文：手机系统是英文（印度版氧 OS）也按中文排字、选字形 */
fun Context.zh(): Context = createConfigurationContext(Configuration(resources.configuration).apply { setLocale(Locale.SIMPLIFIED_CHINESE) })

class App : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> Log.e(TAG, "没接住的错", e) })
    private val http = HttpApi(BuildConfig.BASE_URL, "todo-android/${BuildConfig.VERSION_NAME}")
    lateinit var engine: Engine private set
    lateinit var reminders: Reminders private set
    /** 只跟这台手机有关的设置（跟账号走的在服务端：Data.flag / str） */
    lateinit var prefs: SharedPreferences private set
    /** 按字母排：跟网页的 localeCompare('zh-Hans-CN') 一样（拼音序） */
    val alpha: Comparator<String> by lazy { Collator.getInstance(ULocale("zh-Hans-CN")).freeze().let { c -> Comparator { a, b -> c.compare(a, b) } } }

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences("device", MODE_PRIVATE)
        engine = Engine(http, FileDisk(File(filesDir, "todo")), scope, Dispatchers.IO, log = { Log.i(TAG, it) }, version = BuildConfig.VERSION_CODE)
        reminders = Reminders(this)
        engine.start()
        watchData()
        watchNetwork()
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            var ticking: Job? = null
            override fun onStart(owner: LifecycleOwner) {
                engine.active = true
                engine.refresh(fullAge = 30)
                scope.launch { engine.awaitReady(); reminders.sync(engine.state.value.data) }  // 系统把闹钟清了的：打开 app 时排回来；错过的过几秒问过服务端再响
                ticking = scope.launch { while (isActive) { delay(20_000); engine.tick(); engine.refresh(fullAge = 5 * 60) } }
            }
            override fun onStop(owner: LifecycleOwner) {
                engine.active = false
                ticking?.cancel()
                if (engine.state.value.pending > 0) SyncWorker.soon(this@App)
            }
        })
        SyncWorker.periodic(this)
    }

    fun lens(): Lens? = engine.state.value.run { data?.let { Lens(it, today, alpha) } }

    /** 数据一变：闹钟重排、小组件重画、深浅色跟着设置走 */
    private fun watchData() {
        scope.launch {
            engine.state.filter { it.loaded }.map { it.data to it.today }.distinctUntilChanged().collectLatest { (d, _) ->
                d?.let { applyNight(it.theme) }
                delay(250)  // 连着改好几下只做最后一次
                reminders.sync(d)
                TodayWidget.render(this@App)
            }
        }
        scope.launch {
            engine.state.map { it.session.auth }.distinctUntilChanged().collect { if (it != Auth.EXPIRED) reminders.clearLoginExpired() else if (!engine.active) reminders.loginExpired() }
        }
    }

    private fun watchNetwork() = getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
        var last: Network? = null
        override fun onAvailable(network: Network) {
            if (last != null && last != network) http.dropConnections()
            last = network
            engine.onNetwork()
        }
    })

    /** auto / light / dark。系统记着，下次冷启动的启动画面也对 */
    private fun applyNight(theme: String) {
        if (prefs.getString("night", "auto") == theme) return
        prefs.edit { putString("night", theme) }
        getSystemService(UiModeManager::class.java).setApplicationNightMode(
            when (theme) { "light" -> UiModeManager.MODE_NIGHT_NO; "dark" -> UiModeManager.MODE_NIGHT_YES; else -> UiModeManager.MODE_NIGHT_AUTO })
    }

    companion object { const val TAG = "todo" }
}
