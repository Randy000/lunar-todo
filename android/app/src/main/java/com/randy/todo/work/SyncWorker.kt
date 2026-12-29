package com.randy.todo.work

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.randy.todo.app
import com.randy.todo.core.Auth
import com.randy.todo.widget.TodayWidget
import java.util.concurrent.TimeUnit

/** 后台同步：每 15 分钟（系统允许的最短间隔）问一次有没有新的（periodic）；手上有没发出去的改动，一有网就发（soon）。
 *  periodic 不设「要有网」：系统认的是「验证过的网」，国内常验证不过（连得上 Google 才算），设了就永远不跑；真没网，问一句马上就回来了 */
class SyncWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    override suspend fun doWork(): Result {
        val app = applicationContext.app
        app.engine.awaitReady()
        if (app.engine.state.value.session.auth != Auth.OK) return Result.success()
        val ok = app.engine.poll()
        app.engine.tick()
        app.reminders.sync(app.engine.state.value.data, ring = true)  // 刚问过服务端，到点没响的可以响。顺带把闹钟重排一遍：万一系统把它们清了
        TodayWidget.render(app)
        app.engine.save()
        return if (ok || app.engine.state.value.pending == 0 || SOON !in tags) Result.success() else Result.retry()
    }

    companion object {
        private const val SOON = "soon"
        private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** KEEP：手机上已经排着的不动。以后改这里的参数，名字也得换，不然装了新版还按旧的跑 */
        fun periodic(ctx: Context) = WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("sync", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES).build())

        fun soon(ctx: Context) = WorkManager.getInstance(ctx).enqueueUniqueWork("sync-soon", ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<SyncWorker>().addTag(SOON).setConstraints(online).setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build())
    }
}
